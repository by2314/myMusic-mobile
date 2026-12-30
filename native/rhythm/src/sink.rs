//! Real-time rhythm tap: downmix decoded PCM into a 2048-sample ring on the audio thread.
//! Kotlin calls this once per decoded buffer instead of mixing and shifting a ring sample by sample.

use jni::objects::{JByteArray, JByteBuffer, JClass, JFloatArray, JIntArray};
use jni::sys::{jint, jlong};
use jni::JNIEnv;
use crate::pipeline::buffer_pos_limit;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;

const FFT_SIZE: usize = 2048;
const FFT_MASK: usize = FFT_SIZE - 1;
const PCM_16BIT: i32 = 2;
const PCM_FLOAT: i32 = 4;
const PCM_24BIT: i32 = 21;
const PCM_32BIT: i32 = 22;

pub struct SinkDsp {
    ring: [f32; FFT_SIZE],
    write: usize,
    size: usize,
    hop: usize,
    samples_until_hop: usize,
    generation: i32,
    /// Emitted windows for the latest push, laid out back-to-back.
    window_scratch: Vec<f32>,
    /// Input bytes copied only for non-direct (heap) ByteBuffers.
    input_scratch: Vec<i8>,
}

impl SinkDsp {
    pub fn new() -> Self {
        Self {
            ring: [0.0; FFT_SIZE],
            write: 0,
            size: 0,
            hop: 1,
            samples_until_hop: 1,
            generation: i32::MIN,
            window_scratch: Vec::new(),
            input_scratch: Vec::new(),
        }
    }

    /// Push one decoded buffer. Returns the number of analysis windows emitted and writes their
    /// end offsets (cumulative input frames) into `offsets_out`.
    pub fn push(
        &mut self,
        bytes: &[u8],
        encoding: i32,
        channels: usize,
        hop: usize,
        generation: i32,
        max_windows: usize,
        offsets_out: &mut [i32],
    ) -> usize {
        let sample_bytes = match encoding {
            PCM_16BIT => 2usize,
            PCM_24BIT => 3usize,
            PCM_32BIT | PCM_FLOAT => 4usize,
            _ => return 0,
        };
        if channels == 0 {
            return 0;
        }
        let hop = hop.max(1);
        if generation != self.generation || hop != self.hop {
            self.ring.fill(0.0);
            self.write = 0;
            self.size = 0;
            self.hop = hop;
            self.samples_until_hop = hop;
            self.generation = generation;
        }
        let frame_bytes = sample_bytes * channels;
        let frames = bytes.len() / frame_bytes;
        if frames == 0 {
            return 0;
        }
        let max_windows = max_windows.min(offsets_out.len());
        self.window_scratch.clear();
        if max_windows > 0 {
            self.window_scratch.reserve(max_windows * FFT_SIZE);
        }
        let inv_channels = 1.0f32 / channels as f32;
        let scale16 = inv_channels / 32768.0f32;
        let mut emitted = 0usize;
        for frame in 0..frames {
            let base = frame * frame_bytes;
            let mixed = if encoding == PCM_16BIT {
                let mut sum = 0.0f32;
                for ch in 0..channels {
                    let at = base + ch * 2;
                    let sample = i16::from_le_bytes([bytes[at], bytes[at + 1]]);
                    sum += sample as f32;
                }
                sum * scale16
            } else if encoding == PCM_24BIT {
                let mut sum = 0.0f32;
                for ch in 0..channels {
                    let at = base + ch * 3;
                    let value = (bytes[at] as i32)
                        | ((bytes[at + 1] as i32) << 8)
                        | ((bytes[at + 2] as i8 as i32) << 16);
                    sum += value as f32 / 8388608.0;
                }
                sum * inv_channels
            } else if encoding == PCM_32BIT {
                let mut sum = 0.0f32;
                for ch in 0..channels {
                    let at = base + ch * 4;
                    let sample = i32::from_le_bytes([
                        bytes[at],
                        bytes[at + 1],
                        bytes[at + 2],
                        bytes[at + 3],
                    ]);
                    sum += (sample as f64 / 2147483648.0) as f32;
                }
                sum * inv_channels
            } else {
                let mut sum = 0.0f32;
                for ch in 0..channels {
                    let at = base + ch * 4;
                    let sample = f32::from_le_bytes([
                        bytes[at],
                        bytes[at + 1],
                        bytes[at + 2],
                        bytes[at + 3],
                    ])
                    .clamp(-1.0, 1.0);
                    sum += sample;
                }
                sum * inv_channels
            };
            self.ring[self.write] = mixed;
            self.write = (self.write + 1) & FFT_MASK;
            if self.size < FFT_SIZE {
                self.size += 1;
            }
            if self.size < FFT_SIZE {
                continue;
            }
            self.samples_until_hop -= 1;
            if self.samples_until_hop > 0 {
                continue;
            }
            self.samples_until_hop = hop;
            if emitted < max_windows {
                let start = emitted * FFT_SIZE;
                self.window_scratch.resize(start + FFT_SIZE, 0.0);
                for i in 0..FFT_SIZE {
                    self.window_scratch[start + i] = self.ring[(self.write + i) & FFT_MASK];
                }
                offsets_out[emitted] = (frame + 1) as i32;
                emitted += 1;
            }
        }
        self.window_scratch.truncate(emitted * FFT_SIZE);
        emitted
    }

    pub fn window_scratch(&self) -> &[f32] {
        &self.window_scratch
    }
}

#[no_mangle]
pub extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_sinkCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| Box::into_raw(Box::new(SinkDsp::new())) as jlong)).unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_sinkDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            drop(Box::from_raw(handle as *mut SinkDsp));
        }
    }));
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_sinkPush(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    input: JByteBuffer,
    encoding: jint,
    channels: jint,
    hop: jint,
    generation: jint,
    windows_out: JFloatArray,
    offsets_out: JIntArray,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<jint> {
        let dsp = (handle as *mut SinkDsp).as_mut()?;
        let (pos, limit) = buffer_pos_limit(&mut env, &input)?;
        if pos < 0 || limit < pos {
            return None;
        }
        let size = (limit - pos) as usize;
        if size == 0 {
            return Some(0);
        }
        let direct = env.get_direct_buffer_address(&input).ok().map(|p| {
            (p, env.get_direct_buffer_capacity(&input).unwrap_or(0))
        });
        let mut scratch = std::mem::take(&mut dsp.input_scratch);
        let bytes: &[u8] = match direct {
            Some((ptr, cap)) => {
                if pos as usize + size > cap {
                    return None;
                }
                slice::from_raw_parts(ptr.add(pos as usize), size)
            }
            None => {
                if scratch.len() < size {
                    scratch.resize(size, 0);
                }
                let arr_obj = env.call_method(&input, "array", "()[B", &[]).ok()?.l().ok()?;
                let arr = JByteArray::from(arr_obj);
                let off = env.call_method(&input, "arrayOffset", "()I", &[]).ok()?.i().ok()?;
                if off < 0 {
                    return None;
                }
                env.get_byte_array_region(&arr, off + pos, &mut scratch[..size]).ok()?;
                slice::from_raw_parts(scratch.as_ptr() as *const u8, size)
            }
        };
        let window_floats = env.get_array_length(&windows_out).unwrap_or(0).max(0) as usize;
        let offset_len = env.get_array_length(&offsets_out).unwrap_or(0).max(0) as usize;
        let max_windows = (window_floats / FFT_SIZE).min(offset_len);
        let mut offsets = vec![0i32; max_windows];
        let emitted = dsp.push(
            bytes,
            encoding as i32,
            channels.max(0) as usize,
            hop.max(1) as usize,
            generation as i32,
            max_windows,
            &mut offsets,
        );
        dsp.input_scratch = scratch;
        if emitted > 0 {
            env.set_float_array_region(
                &windows_out,
                0,
                &dsp.window_scratch()[..emitted * FFT_SIZE],
            )
            .ok()?;
            env.set_int_array_region(&offsets_out, 0, &offsets[..emitted]).ok()?;
        }
        Some(emitted as jint)
    }))
    .unwrap_or(None)
    .unwrap_or(0);
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pcm16_stereo(frames: usize) -> Vec<u8> {
        let mut bytes = Vec::with_capacity(frames * 4);
        for i in 0..frames {
            let l = (i as i16).wrapping_mul(97);
            let r = (i as i16).wrapping_mul(-31);
            bytes.extend_from_slice(&l.to_ne_bytes());
            bytes.extend_from_slice(&r.to_ne_bytes());
        }
        bytes
    }

    #[test]
    fn pcm16_mix_fills_window_with_oldest_sample_first() {
        let hop = 4usize;
        let frames = FFT_SIZE + 2 * hop;
        let bytes = pcm16_stereo(frames);
        let mut dsp = SinkDsp::new();
        let mut offsets = [0i32; 4];
        let emitted = dsp.push(&bytes, PCM_16BIT, 2, hop, 0, 4, &mut offsets);
        assert_eq!(emitted, 2);
        // First hop needs a full ring plus hop-1 more samples; the second is hop samples later.
        assert_eq!(offsets[0], (FFT_SIZE + hop - 1) as i32);
        assert_eq!(offsets[1], (FFT_SIZE + 2 * hop - 1) as i32);
        let window = &dsp.window_scratch()[..FFT_SIZE];
        let trigger = (offsets[0] as usize) - 1;
        let expected = |frame: usize| {
            let l = (frame as i16).wrapping_mul(97) as f32;
            let r = (frame as i16).wrapping_mul(-31) as f32;
            (l + r) * (1.0f32 / 2.0f32) / 32768.0f32
        };
        // Window starts at the oldest sample still in the ring and ends at the trigger sample,
        // matching Kotlin's rotated ring copy (oldest = ringWrite).
        assert!((window[FFT_SIZE - 1] - expected(trigger)).abs() < 1e-6);
        assert!((window[0] - expected(trigger + 1 - FFT_SIZE)).abs() < 1e-6);
    }

    #[test]
    fn split_pushes_match_single_push() {
        let hop = 160usize;
        let frames = FFT_SIZE + 3 * hop + 37;
        let samples: Vec<f32> = (0..frames).map(|i| (i as f32 * 0.013).sin()).collect();
        let all_bytes: Vec<u8> = samples.iter().flat_map(|v| v.to_ne_bytes()).collect();
        let mut single = SinkDsp::new();
        let mut offsets = [0i32; 16];
        let n = single.push(&all_bytes, PCM_FLOAT, 1, hop, 7, 16, &mut offsets);
        let single_windows = single.window_scratch()[..n * FFT_SIZE].to_vec();
        let single_offsets: Vec<usize> = offsets[..n].iter().map(|&v| v as usize).collect();

        let mut split = SinkDsp::new();
        let mut windows = Vec::new();
        let mut collected_offsets = Vec::new();
        let mut consumed = 0usize;
        for chunk in samples.chunks(317) {
            let bytes: Vec<u8> = chunk.iter().flat_map(|v| v.to_ne_bytes()).collect();
            let mut out_offsets = [0i32; 16];
            let emitted = split.push(&bytes, PCM_FLOAT, 1, hop, 7, 16, &mut out_offsets);
            for k in 0..emitted {
                windows.extend_from_slice(&split.window_scratch()[k * FFT_SIZE..(k + 1) * FFT_SIZE]);
                collected_offsets.push(consumed + out_offsets[k] as usize);
            }
            consumed += chunk.len();
        }
        assert_eq!(single_offsets, collected_offsets);
        assert_eq!(single_windows, windows);
    }

    #[test]
    fn pcm24_mix_uses_24bit_scale_and_fills_window() {
        let hop = 4usize;
        let frames = FFT_SIZE + 2 * hop;
        let mut bytes = Vec::with_capacity(frames * 3);
        for _ in 0..frames {
            // 0.5 in signed 24-bit little-endian
            bytes.extend_from_slice(&[0x00, 0x00, 0x40]);
        }
        let mut dsp = SinkDsp::new();
        let mut offsets = [0i32; 4];
        let emitted = dsp.push(&bytes, PCM_24BIT, 1, hop, 0, 4, &mut offsets);
        assert_eq!(emitted, 2);
        let window = &dsp.window_scratch()[..FFT_SIZE];
        assert!((window[0] - 0.5).abs() < 1e-6);
        assert!((window[FFT_SIZE - 1] - 0.5).abs() < 1e-6);
    }

    #[test]
    fn float_voice_generation_resets_ring() {
        let mut dsp = SinkDsp::new();
        let mut offsets = [0i32; 4];
        let mono = vec![0.0f32.to_ne_bytes(); 16].concat();
        assert_eq!(dsp.push(&mono, PCM_FLOAT, 1, 4, 1, 4, &mut offsets), 0);
        let hop = 4usize;
        let frames = FFT_SIZE + 2 * hop;
        let mut bytes = Vec::with_capacity(frames * 4);
        for i in 0..frames {
            bytes.extend_from_slice(&(i as f32 * 0.001).to_ne_bytes());
        }
        let emitted = dsp.push(&bytes, PCM_FLOAT, 1, hop, 2, 4, &mut offsets);
        assert_eq!(emitted, 2);
        assert_eq!(offsets[0], (FFT_SIZE + hop - 1) as i32);
    }
}
