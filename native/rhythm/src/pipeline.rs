//! Fused audio pipeline: volume/AGC gain + crossfade biquad/echo in one JNI call.
//!
//! Mirrors `VolumeGainAudioProcessor` followed by `CrossfadeAudioProcessor` bit-for-bit
//! for both PCM16 and PCM float buffers, including the intermediate PCM16 rounding step.

use jni::objects::{JByteArray, JByteBuffer, JClass, JValue};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::f64::consts::PI;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;

use crate::gain::{kotlin_round, GainDsp};

#[cfg(test)]
const PCM_16BIT: i32 = 2;
const PCM_FLOAT: i32 = 4;
const PCM_24BIT: i32 = 21;
const PCM_32BIT: i32 = 22;

fn read_extended_sample(input: &[u8], offset: usize, encoding: i32) -> f32 {
    if encoding == PCM_24BIT {
        let b0 = input[offset] as i32;
        let b1 = input[offset + 1] as i32;
        let b2 = input[offset + 2] as i8 as i32;
        (((b2 << 16) | (b1 << 8) | b0) as f64 / 8388608.0) as f32
    } else {
        let value = i32::from_le_bytes([
            input[offset], input[offset + 1], input[offset + 2], input[offset + 3],
        ]);
        (value as f64 / 2147483648.0) as f32
    }
}

fn write_extended_sample(output: &mut [u8], offset: usize, encoding: i32, value: f32) {
    let v = (value.clamp(-1.0, 1.0) as f64).max(-1.0);
    if encoding == PCM_24BIT {
        let out = (v * 8388608.0).round() as i64;
        let out = out.clamp(-8388608, 8388607) as i32;
        let bytes = [
            (out & 0xff) as u8,
            ((out >> 8) & 0xff) as u8,
            ((out >> 16) & 0xff) as u8,
        ];
        output[offset..offset + 3].copy_from_slice(&bytes);
    } else {
        let out = (v * 2147483648.0).round() as i64;
        let out = out.clamp(i32::MIN as i64, i32::MAX as i64) as i32;
        output[offset..offset + 4].copy_from_slice(&out.to_le_bytes());
    }
}
const ECHO_FEEDBACK: f32 = 0.35;
const ECHO_MS: f32 = 300.0;
const BIQUAD_Q: f64 = 0.70710678;
const MAX_CHANNELS: usize = 8;

struct Biquad {
    z1: [f32; MAX_CHANNELS],
    z2: [f32; MAX_CHANNELS],
    enabled: bool,
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
}

impl Biquad {
    fn new() -> Self {
        Self {
            z1: [0.0; MAX_CHANNELS],
            z2: [0.0; MAX_CHANNELS],
            enabled: false,
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
        }
    }

    fn reset(&mut self) {
        *self = Self::new();
    }

    fn configure(&mut self, cutoff_hz: f32, high_pass: bool, sample_rate: i32) {
        self.enabled = cutoff_hz > 0.0;
        if !self.enabled {
            return;
        }
        let w0 = 2.0 * PI * cutoff_hz as f64 / sample_rate as f64;
        let cos_w = w0.cos();
        let sin_w = w0.sin();
        let alpha = sin_w / (2.0 * BIQUAD_Q);
        let (b0, b1, b2) = if high_pass {
            let c = (1.0 + cos_w) / 2.0;
            (c, -(1.0 + cos_w), c)
        } else {
            let c = (1.0 - cos_w) / 2.0;
            (c, 1.0 - cos_w, c)
        };
        let a0 = 1.0 + alpha;
        self.b0 = (b0 / a0) as f32;
        self.b1 = (b1 / a0) as f32;
        self.b2 = (b2 / a0) as f32;
        self.a1 = (-2.0 * cos_w / a0) as f32;
        self.a2 = ((1.0 - alpha) / a0) as f32;
        self.z1 = [0.0; MAX_CHANNELS];
        self.z2 = [0.0; MAX_CHANNELS];
    }

    fn process(&mut self, input: f32, channel: usize) -> f32 {
        if !self.enabled {
            return input;
        }
        let index = channel.min(MAX_CHANNELS - 1);
        let out = self.b0 * input + self.z1[index];
        self.z1[index] = self.b1 * input - self.a1 * out + self.z2[index];
        self.z2[index] = self.b2 * input - self.a2 * out;
        out
    }
}

pub struct PipelineDsp {
    gain: GainDsp,
    sample_rate: i32,
    channels: usize,
    low_pass: Biquad,
    high_pass: Biquad,
    low_hz: f32,
    high_hz: f32,
    echo_buffers: Vec<Vec<f32>>,
    echo_pos: usize,
    echo_size: usize,
    input_scratch: Vec<i8>,
    output_scratch: Vec<i8>,
}

impl PipelineDsp {
    pub fn new(sample_rate: i32, channels: i32, target_gain: f32) -> Self {
        let sample_rate = sample_rate.max(1);
        let channels = channels.clamp(1, MAX_CHANNELS as i32) as usize;
        let mut dsp = Self {
            gain: GainDsp::new(sample_rate, target_gain),
            sample_rate,
            channels,
            low_pass: Biquad::new(),
            high_pass: Biquad::new(),
            low_hz: 0.0,
            high_hz: 0.0,
            echo_buffers: Vec::new(),
            echo_pos: 0,
            echo_size: 0,
            input_scratch: Vec::new(),
            output_scratch: Vec::new(),
        };
        dsp.configure(sample_rate, channels as i32, target_gain);
        dsp
    }

    pub fn configure(&mut self, sample_rate: i32, channels: i32, target_gain: f32) {
        self.sample_rate = sample_rate.max(1);
        self.channels = channels.clamp(1, MAX_CHANNELS as i32) as usize;
        self.gain.configure(self.sample_rate, target_gain);
        self.echo_size = (((self.sample_rate as f32) * ECHO_MS / 1000.0) as usize).max(1);
        self.echo_buffers = vec![vec![0.0f32; self.echo_size]; self.channels];
        self.echo_pos = 0;
        self.reset_crossfade();
    }

    pub fn reset_gain(&mut self, target_gain: f32) {
        self.gain.reset(target_gain);
    }

    pub fn reset(&mut self, target_gain: f32) {
        self.gain.reset(target_gain);
        self.reset_crossfade();
    }

    fn reset_crossfade(&mut self) {
        self.low_pass.reset();
        self.high_pass.reset();
        self.low_hz = 0.0;
        self.high_hz = 0.0;
        for buffer in &mut self.echo_buffers {
            buffer.fill(0.0);
        }
        self.echo_pos = 0;
    }

    fn update_biquads(&mut self, low_target: f32, high_target: f32) {
        if (low_target - self.low_hz).abs() > 1.0 || (low_target == 0.0) != (self.low_hz == 0.0) {
            self.low_hz = low_target;
            self.low_pass.reset();
            self.low_pass.configure(low_target, false, self.sample_rate);
        }
        if (high_target - self.high_hz).abs() > 1.0 || (high_target == 0.0) != (self.high_hz == 0.0) {
            self.high_hz = high_target;
            self.high_pass.reset();
            self.high_pass.configure(high_target, true, self.sample_rate);
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn process(
        &mut self,
        input: &[u8],
        output: &mut [u8],
        target_gain: f32,
        fallback: bool,
        player_volume: f32,
        encoding: i32,
        low_pass_hz: f32,
        high_pass_hz: f32,
        echo_mix: f32,
    ) {
        let max_hz = self.sample_rate as f32 * 0.45;
        let low_target = low_pass_hz.clamp(0.0, max_hz);
        let high_target = high_pass_hz.clamp(0.0, max_hz);
        let echo = echo_mix.clamp(0.0, 1.0);
        self.update_biquads(low_target, high_target);
        let crossfade_active = low_target != 0.0
            || high_target != 0.0
            || echo > 0.0
            || self.low_hz != 0.0
            || self.high_hz != 0.0;

        let len = input.len().min(output.len());
        let bytes_per_sample = match encoding {
            PCM_FLOAT | PCM_32BIT => 4,
            PCM_24BIT => 3,
            _ => 2,
        };
        let frame_bytes = self.channels * bytes_per_sample;
        let frames = len / frame_bytes;
        let sample_count = frames * self.channels;

        if !crossfade_active {
            if encoding == PCM_24BIT || encoding == PCM_32BIT {
                for index in 0..sample_count {
                    let offset = index * bytes_per_sample;
                    let sample = read_extended_sample(input, offset, encoding);
                    let value = if fallback {
                        let gain = self.gain.fallback_gain(sample, player_volume);
                        (sample * gain).clamp(-1.0, 1.0)
                    } else {
                        let gain = self.gain.static_gain_next(target_gain);
                        (sample * gain).clamp(-1.0, 1.0)
                    };
                    write_extended_sample(output, offset, encoding, value);
                }
                return;
            }
            // 交叉淡化直通时直接写增益结果，避免多余的中间量化（与原两级处理器一致）。
            for index in 0..sample_count {
                let offset = index * bytes_per_sample;
                if encoding == PCM_FLOAT {
                    let sample = f32::from_le_bytes([
                        input[offset], input[offset + 1], input[offset + 2], input[offset + 3],
                    ]);
                    let value = if fallback {
                        let gain = self.gain.fallback_gain(sample, player_volume);
                        (sample * gain).clamp(-1.0, 1.0)
                    } else {
                        let gain = self.gain.static_gain_next(target_gain);
                        (sample * gain).clamp(-1.0, 1.0)
                    };
                    output[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
                } else {
                    let sample = i16::from_le_bytes([input[offset], input[offset + 1]]) as i32;
                    let value = if fallback {
                        let normalized = sample as f32 / 32768.0;
                        let gain = self.gain.fallback_gain(normalized, player_volume);
                        kotlin_round((normalized * gain).clamp(-1.0, 1.0) * 32767.0)
                    } else {
                        let gain = self.gain.static_gain_next(target_gain);
                        kotlin_round(sample as f32 * gain)
                    }
                    .clamp(-32768, 32767) as i16;
                    output[offset..offset + 2].copy_from_slice(&value.to_le_bytes());
                }
            }
            return;
        }

        // 交叉淡化激活：按原两级处理器逐样本推进（增益输出 -> 高通 -> 低通 -> 回声）。
        let mut echo_pos = self.echo_pos;
        for frame in 0..frames {
            for channel in 0..self.channels {
                let sample_index = frame * self.channels + channel;
                let offset = sample_index * bytes_per_sample;
                let mut value = if encoding == PCM_FLOAT {
                    let sample = f32::from_le_bytes([
                        input[offset], input[offset + 1], input[offset + 2], input[offset + 3],
                    ]);
                    if fallback {
                        let gain = self.gain.fallback_gain(sample, player_volume);
                        (sample * gain).clamp(-1.0, 1.0)
                    } else {
                        let gain = self.gain.static_gain_next(target_gain);
                        (sample * gain).clamp(-1.0, 1.0)
                    }
                } else if encoding == PCM_24BIT || encoding == PCM_32BIT {
                    let sample = read_extended_sample(input, offset, encoding);
                    if fallback {
                        let gain = self.gain.fallback_gain(sample, player_volume);
                        (sample * gain).clamp(-1.0, 1.0)
                    } else {
                        let gain = self.gain.static_gain_next(target_gain);
                        (sample * gain).clamp(-1.0, 1.0)
                    }
                } else {
                    let sample = i16::from_le_bytes([input[offset], input[offset + 1]]) as i32;
                    let gain_value = if fallback {
                        let normalized = sample as f32 / 32768.0;
                        let gain = self.gain.fallback_gain(normalized, player_volume);
                        kotlin_round((normalized * gain).clamp(-1.0, 1.0) * 32767.0)
                    } else {
                        let gain = self.gain.static_gain_next(target_gain);
                        kotlin_round(sample as f32 * gain)
                    }
                    .clamp(-32768, 32767) as i16;
                    gain_value as f32 / 32768.0
                };
                value = self.high_pass.process(value, channel);
                value = self.low_pass.process(value, channel);
                if !self.echo_buffers.is_empty() && !self.echo_buffers[channel].is_empty() {
                    let delayed = self.echo_buffers[channel][echo_pos];
                    self.echo_buffers[channel][echo_pos] = value + delayed * ECHO_FEEDBACK;
                    if echo > 0.0 {
                        value += delayed * echo;
                    }
                }
                if encoding == PCM_FLOAT {
                    output[offset..offset + 4].copy_from_slice(&value.clamp(-1.0, 1.0).to_le_bytes());
                } else if encoding == PCM_24BIT || encoding == PCM_32BIT {
                    write_extended_sample(output, offset, encoding, value);
                } else {
                    let out = (value.clamp(-1.0, 1.0) * 32767.0) as i32;
                    let out = out.clamp(-32768, 32767) as i16;
                    output[offset..offset + 2].copy_from_slice(&out.to_le_bytes());
                }
            }
            if !self.echo_buffers.is_empty() && self.echo_size > 0 {
                echo_pos = (echo_pos + 1) % self.echo_size;
            }
        }
        self.echo_pos = echo_pos;
    }
}

pub(crate) unsafe fn buffer_pos_limit(env: &mut JNIEnv, buf: &JByteBuffer) -> Option<(i32, i32)> {
    let pos = env.call_method(buf, "position", "()I", &[]).ok()?.i().ok()?;
    let limit = env.call_method(buf, "limit", "()I", &[]).ok()?.i().ok()?;
    Some((pos, limit))
}

unsafe fn set_buffer_position(env: &mut JNIEnv, buf: &JByteBuffer, pos: i32) -> bool {
    env.call_method(buf, "position", "(I)Ljava/nio/Buffer;", &[JValue::Int(pos)])
        .is_ok()
}

#[allow(clippy::too_many_arguments)]
unsafe fn process_buffers(
    env: &mut JNIEnv,
    dsp: &mut PipelineDsp,
    input: &JByteBuffer,
    output: &JByteBuffer,
    target_gain: f32,
    fallback: bool,
    player_volume: f32,
    encoding: i32,
    low_pass_hz: f32,
    high_pass_hz: f32,
    echo_mix: f32,
) -> Option<()> {
    let (in_pos, in_limit) = buffer_pos_limit(env, input)?;
    let (out_pos, _out_limit) = buffer_pos_limit(env, output)?;
    if in_pos < 0 || in_limit < in_pos || out_pos < 0 {
        return None;
    }
    let size = (in_limit - in_pos) as usize;
    if size == 0 {
        return Some(());
    }
    let in_direct = env.get_direct_buffer_address(input).ok().map(|p| {
        (p, env.get_direct_buffer_capacity(input).unwrap_or(0))
    });
    let out_direct = env.get_direct_buffer_address(output).ok().map(|p| {
        (p, env.get_direct_buffer_capacity(output).unwrap_or(0))
    });
    if let Some((_p, cap)) = in_direct {
        if in_pos as usize + size > cap { return None; }
    }
    if let Some((_p, cap)) = out_direct {
        if out_pos as usize + size > cap { return None; }
    }

    let mut in_buf = std::mem::take(&mut dsp.input_scratch);
    let mut out_buf = std::mem::take(&mut dsp.output_scratch);
    if in_direct.is_none() && in_buf.len() < size { in_buf.resize(size, 0); }
    if out_direct.is_none() && out_buf.len() < size { out_buf.resize(size, 0); }

    let result = (|| -> Option<()> {
        if in_direct.is_none() {
            let arr_obj = env.call_method(input, "array", "()[B", &[]).ok()?.l().ok()?;
            let arr = JByteArray::from(arr_obj);
            let off = env.call_method(input, "arrayOffset", "()I", &[]).ok()?.i().ok()?;
            if off < 0 { return None; }
            env.get_byte_array_region(&arr, off + in_pos, &mut in_buf[..size]).ok()?;
        }
        let in_slice: &[u8] = match in_direct {
            Some((p, _)) => slice::from_raw_parts(p.add(in_pos as usize), size),
            None => slice::from_raw_parts(in_buf.as_ptr() as *const u8, size),
        };
        let out_slice: &mut [u8] = match out_direct {
            Some((p, _)) => slice::from_raw_parts_mut(p.add(out_pos as usize), size),
            None => slice::from_raw_parts_mut(out_buf.as_mut_ptr() as *mut u8, size),
        };
        dsp.process(
            in_slice,
            out_slice,
            target_gain,
            fallback,
            player_volume,
            encoding,
            low_pass_hz,
            high_pass_hz,
            echo_mix,
        );
        if out_direct.is_none() {
            let arr_obj = env.call_method(output, "array", "()[B", &[]).ok()?.l().ok()?;
            let arr = JByteArray::from(arr_obj);
            let off = env.call_method(output, "arrayOffset", "()I", &[]).ok()?.i().ok()?;
            if off < 0 { return None; }
            env.set_byte_array_region(&arr, off + out_pos, &out_buf[..size]).ok()?;
        }
        Some(())
    })();
    dsp.input_scratch = in_buf;
    dsp.output_scratch = out_buf;
    result?;

    set_buffer_position(env, input, in_limit);
    set_buffer_position(env, output, out_pos + size as i32);
    Some(())
}

#[no_mangle]
pub extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_pipelineCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
    channels: jint,
    target_gain: jfloat,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        Box::into_raw(Box::new(PipelineDsp::new(sample_rate, channels, target_gain))) as jlong
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_pipelineDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            drop(Box::from_raw(handle as *mut PipelineDsp));
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_pipelineConfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    channels: jint,
    target_gain: jfloat,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(dsp) = (handle as *mut PipelineDsp).as_mut() {
            dsp.configure(sample_rate, channels, target_gain);
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_pipelineResetGain(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    target_gain: jfloat,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(dsp) = (handle as *mut PipelineDsp).as_mut() {
            dsp.reset_gain(target_gain);
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_pipelineReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    target_gain: jfloat,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(dsp) = (handle as *mut PipelineDsp).as_mut() {
            dsp.reset(target_gain);
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_pipelineProcess(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteBuffer,
    output: JByteBuffer,
    target_gain: jfloat,
    fallback: jboolean,
    player_volume: jfloat,
    encoding: jint,
    low_pass_hz: jfloat,
    high_pass_hz: jfloat,
    echo_mix: jfloat,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let dsp = match (handle as *mut PipelineDsp).as_mut() {
            Some(d) => d,
            None => return false,
        };
        if AsRef::<jni::objects::JObject>::as_ref(&input).is_null()
            || AsRef::<jni::objects::JObject>::as_ref(&output).is_null()
        {
            return false;
        }
        process_buffers(
            &mut env,
            dsp,
            &input,
            &output,
            target_gain,
            fallback != 0,
            player_volume,
            encoding,
            low_pass_hz,
            high_pass_hz,
            echo_mix,
        )
        .is_some()
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn f32_bytes(values: &[f32]) -> Vec<u8> {
        values.iter().flat_map(|v| v.to_le_bytes()).collect()
    }

    #[test]
    fn bypass_is_bit_exact_for_pcm16_and_float() {
        let mut dsp = PipelineDsp::new(48_000, 2, 1.0);
        let input: Vec<u8> = [1i16, -1, 32767, -32768, 1234, -5678]
            .into_iter()
            .flat_map(|v| v.to_le_bytes())
            .collect();
        let mut out = vec![0u8; input.len()];
        dsp.process(&input, &mut out, 1.0, false, 1.0, PCM_16BIT, 0.0, 0.0, 0.0);
        assert_eq!(out, input);

        let input = f32_bytes(&[0.1, -0.2, 1.0, -1.0]);
        let mut out = vec![0u8; input.len()];
        dsp.process(&input, &mut out, 1.0, false, 1.0, PCM_FLOAT, 0.0, 0.0, 0.0);
        assert_eq!(out, input);
    }

    #[test]
    fn pcm24_bypass_is_bit_exact_and_pcm32_is_bounded() {
        let mut dsp = PipelineDsp::new(48_000, 2, 1.0);
        let samples = [1i32, -1, 8_388_607, -8_388_608, 123_456, -654_321];
        let input: Vec<u8> = samples
            .iter()
            .flat_map(|v| [(v & 0xff) as u8, ((v >> 8) & 0xff) as u8, ((v >> 16) & 0xff) as u8])
            .collect();
        let mut out = vec![0u8; input.len()];
        dsp.process(&input, &mut out, 1.0, false, 1.0, PCM_24BIT, 0.0, 0.0, 0.0);
        assert_eq!(out, input);

        let samples32 = [0i32, i32::MAX, i32::MIN, 123_456_789, -987_654_321];
        let input32: Vec<u8> = samples32.iter().flat_map(|v| v.to_le_bytes()).collect();
        let mut out32 = vec![0u8; input32.len()];
        dsp.process(&input32, &mut out32, 0.5, false, 1.0, PCM_32BIT, 0.0, 0.0, 0.0);
        assert_eq!(out32.len(), input32.len());
        assert!(out32.iter().any(|b| *b != 0));
    }

    #[test]
    fn gain_and_crossfade_are_finite_and_bounded() {
        let mut dsp = PipelineDsp::new(48_000, 2, 0.5);
        let input = f32_bytes(&[0.5, -0.5, 0.25, -0.25, 1.0, -1.0]);
        let mut out = vec![0u8; input.len()];
        dsp.process(&input, &mut out, 0.5, false, 1.0, PCM_FLOAT, 1200.0, 0.0, 0.3);
        let floats: Vec<f32> = out
            .chunks_exact(4)
            .map(|c| f32::from_le_bytes(c.try_into().unwrap()))
            .collect();
        assert!(floats.iter().all(|v| v.is_finite() && v.abs() <= 1.0));
        assert!(floats.iter().any(|v| *v != 0.0));
    }

    #[test]
    fn fallback_gain_is_bounded_for_pcm16() {
        let mut dsp = PipelineDsp::new(48_000, 1, 1.0);
        let input: Vec<u8> = [32767i16; 2048]
            .into_iter()
            .flat_map(|v| v.to_le_bytes())
            .collect();
        let mut out = vec![0u8; input.len()];
        dsp.process(&input, &mut out, 1.0, true, 1.0, PCM_16BIT, 0.0, 0.0, 0.0);
        for chunk in out.chunks_exact(2) {
            let v = i16::from_le_bytes([chunk[0], chunk[1]]);
            assert!(v.abs() <= 32112);
        }
    }
}
