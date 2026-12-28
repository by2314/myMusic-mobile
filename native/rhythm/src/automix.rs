use super::beat::BeatTracker;
use super::RhythmEngine;
use jni::objects::{JByteArray, JByteBuffer, JClass, JDoubleArray, JFloatArray, JLongArray, JObject};
use jni::sys::{jint, jlong};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;

const FFT_SIZE: usize = 2048;
const ACTIVE_RMS: f32 = 0.006;
const MAX_SECTIONS: usize = 64;
const STRENGTH_CAP: usize = 64;
const PCM_8BIT: i32 = 3;
const PCM_FLOAT: i32 = 4;

const MAJOR_PROFILE: [f64; 12] = [
    6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88,
];
const MINOR_PROFILE: [f64; 12] = [
    6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17,
];

pub struct AutomixSession {
    rate: i32,
    channel_count: usize,
    hop: usize,
    ring: [f32; FFT_SIZE],
    ring_pos: usize,
    ring_count: usize,
    since_hop: usize,
    sample_index: i64,
    loudness_squares: f64,
    sample_total: i64,
    engine: RhythmEngine,
    tracker: BeatTracker,
    last_rms: f32,
    window_scratch: [f32; FFT_SIZE],
    frame_out: [f32; 60],
    chroma_base: [f64; 12],
    chroma_total: [f64; 12],
    levels: Vec<f32>,
    first_active_ms: i64,
    last_active_ms: i64,
    byte_scratch: Vec<i8>,
}

impl AutomixSession {
    pub fn new(sample_rate: i32, channels: i32) -> Self {
        let rate = sample_rate.max(1);
        Self {
            rate,
            channel_count: channels.max(1) as usize,
            hop: (rate / 30).max(1) as usize,
            ring: [0.0; FFT_SIZE],
            ring_pos: 0,
            ring_count: 0,
            since_hop: 0,
            sample_index: 0,
            loudness_squares: 0.0,
            sample_total: 0,
            engine: RhythmEngine::new(),
            tracker: BeatTracker::new(30.0),
            last_rms: 0.0,
            window_scratch: [0.0; FFT_SIZE],
            frame_out: [0.0; 60],
            chroma_base: [0.0; 12],
            chroma_total: [0.0; 12],
            levels: Vec::with_capacity(4096),
            first_active_ms: -1,
            last_active_ms: 0,
            byte_scratch: Vec::new(),
        }
    }

    pub fn configure(&mut self, sample_rate: i32, channels: i32) {
        if sample_rate == self.rate && channels == self.channel_count as i32 {
            return;
        }
        self.sync_chroma();
        self.chroma_base = self.chroma_total;
        self.rate = sample_rate.max(1);
        self.channel_count = channels.max(1) as usize;
        self.hop = (self.rate / 30).max(1) as usize;
        self.engine = RhythmEngine::new();
        self.tracker = BeatTracker::new(30.0);
        self.ring_pos = 0;
        self.ring_count = 0;
        self.since_hop = 0;
    }

    fn sync_chroma(&mut self) {
        for i in 0..12 {
            self.chroma_total[i] = self.chroma_base[i] + self.engine.chroma[i];
        }
    }

    /// 解码一帧（或一批字节），返回消费的字节数（总是完整 frame 的整数倍）。
    pub fn push_bytes(&mut self, bytes: &[u8], encoding: i32) -> usize {
        let channels = self.channel_count.max(1);
        let frame_bytes = match encoding {
            PCM_FLOAT => 4 * channels,
            PCM_8BIT => channels,
            _ => 2 * channels,
        };
        if frame_bytes == 0 {
            return 0;
        }
        let frames = bytes.len() / frame_bytes;
        for frame in bytes[..frames * frame_bytes].chunks_exact(frame_bytes) {
            let mixed = match encoding {
                PCM_FLOAT => {
                    let mut sum = 0.0f32;
                    for ch in frame.chunks_exact(4) {
                        sum += f32::from_le_bytes([ch[0], ch[1], ch[2], ch[3]]);
                    }
                    sum
                }
                PCM_8BIT => {
                    let mut sum = 0.0f32;
                    for &b in frame {
                        sum += ((b as i32) - 128) as f32 / 128.0;
                    }
                    sum
                }
                _ => {
                    let mut sum = 0.0f32;
                    for ch in frame.chunks_exact(2) {
                        sum += i16::from_le_bytes([ch[0], ch[1]]) as f32 / 32768.0;
                    }
                    sum
                }
            };
            self.push_sample(mixed / channels as f32);
        }
        frames * frame_bytes
    }

    fn push_sample(&mut self, sample: f32) {
        let value = sample.clamp(-1.0, 1.0);
        let v64 = value as f64;
        self.loudness_squares += v64 * v64;
        self.sample_total += 1;
        self.sample_index += 1;
        self.ring[self.ring_pos] = value;
        self.ring_pos = (self.ring_pos + 1) % FFT_SIZE;
        if self.ring_count < FFT_SIZE {
            self.ring_count += 1;
        }
        self.since_hop += 1;
        if self.ring_count < FFT_SIZE || self.since_hop < self.hop {
            return;
        }
        self.since_hop -= self.hop;
        self.analyse_window();
    }

    fn analyse_window(&mut self) {
        for i in 0..FFT_SIZE {
            self.window_scratch[i] = self.ring[(self.ring_pos + i) % FFT_SIZE];
        }
        let mut squares = 0.0f32;
        for &s in &self.window_scratch {
            squares += s * s;
        }
        self.last_rms = (squares / FFT_SIZE as f32).sqrt();
        let end_s = self.sample_index as f64 / self.rate as f64;
        self.engine.analyze(
            &self.window_scratch,
            self.rate,
            1000.0 / 30.0,
            &mut self.frame_out,
        );
        self.tracker.push(end_s, self.frame_out[8], self.frame_out[9]);
        self.levels.push(self.frame_out[6]);
        if self.last_rms >= ACTIVE_RMS {
            let end_ms = (end_s * 1000.0) as i64;
            if self.first_active_ms < 0 {
                self.first_active_ms = (end_ms - (FFT_SIZE * 1000 / self.rate as usize) as i64).max(0);
            }
            self.last_active_ms = end_ms;
        }
    }

    pub fn duration_ms(&self) -> i64 {
        self.sample_total * 1000 / self.rate as i64
    }

    /// 把结果写进调用方提供的预分配数组；返回段落数（>=0）。
    /// meta: [durationMs, loudnessDb, keyIndex, minor, keyConfidence, introMs, outroMs, strengthCount]
    #[allow(clippy::too_many_arguments)]
    pub fn finish(
        &mut self,
        meta: &mut [f64],
        beat_out: &mut [f64; 6],
        strength_idx: &mut [i64],
        strength_val: &mut [f32],
        section_starts: &mut [i64],
        section_energies: &mut [f32],
    ) -> usize {
        self.sync_chroma();
        self.tracker.snapshot(beat_out);
        let (si, sv) = self.tracker.strengths();
        let strength_n = si.len().min(sv.len()).min(strength_idx.len()).min(strength_val.len()).min(STRENGTH_CAP);
        strength_idx[..strength_n].copy_from_slice(&si[..strength_n]);
        strength_val[..strength_n].copy_from_slice(&sv[..strength_n]);

        let (key_index, minor, key_conf) = estimate_key_from_chroma(&self.chroma_total);
        let duration_ms = self.duration_ms();
        let loudness_db = if self.sample_total > 0 {
            (10.0 * (self.loudness_squares / self.sample_total as f64).max(1e-12).log10()) as f32
        } else {
            -120.0
        };
        let intro_ms = if self.first_active_ms >= 0 { self.first_active_ms } else { 0 };
        let outro_ms = if self.last_active_ms > 0 { self.last_active_ms } else { duration_ms };

        let sections = self.segment(beat_out[0], beat_out[1], beat_out[3] as f32);
        let n = sections.len().min(section_starts.len()).min(section_energies.len()).min(MAX_SECTIONS);
        for (i, (start_ms, energy)) in sections.into_iter().take(n).enumerate() {
            section_starts[i] = start_ms;
            section_energies[i] = energy;
        }

        if meta.len() >= 8 {
            meta[0] = duration_ms as f64;
            meta[1] = loudness_db as f64;
            meta[2] = key_index as f64;
            meta[3] = if minor { 1.0 } else { 0.0 };
            meta[4] = key_conf as f64;
            meta[5] = intro_ms as f64;
            meta[6] = outro_ms as f64;
            meta[7] = strength_n as f64;
        }
        n
    }

    fn segment(&self, period_s: f64, t0_s: f64, confidence: f32) -> Vec<(i64, f32)> {
        if self.levels.is_empty() {
            return Vec::new();
        }
        let hop_s = self.hop as f64 / self.rate as f64;
        let dur_s = self.duration_ms() as f64 / 1000.0;
        let mut blocks: Vec<(i64, f32)> = Vec::new();
        if period_s > 0.0 && confidence >= 0.4 {
            let block_s = period_s * 32.0;
            let mut start = if t0_s.is_finite() { t0_s.max(0.0) } else { 0.0 };
            while start < dur_s - 1.0 && blocks.len() < MAX_SECTIONS {
                blocks.push((round_to_i32(start * 1000.0) as i64, self.block_energy(start, block_s, hop_s)));
                start += block_s;
            }
        } else {
            let block_s = 30.0;
            let mut start = 0.0f64;
            while start < dur_s - 1.0 && blocks.len() < MAX_SECTIONS {
                blocks.push((round_to_i32(start * 1000.0) as i64, self.block_energy(start, block_s, hop_s)));
                start += block_s;
            }
        }
        let peak = if blocks.is_empty() { 0.0 } else { blocks.iter().map(|b| b.1).fold(f32::NEG_INFINITY, f32::max) };
        if peak <= 0.001 {
            return Vec::new();
        }
        blocks.into_iter().map(|(s, e)| (s, (e / peak).clamp(0.0, 1.0))).collect()
    }

    fn block_energy(&self, start_s: f64, block_s: f64, hop_s: f64) -> f32 {
        let last = self.levels.len() as i32 - 1;
        let from = ((start_s / hop_s) as i32).clamp(0, last);
        let to = (((start_s + block_s) / hop_s) as i32).clamp(from, last);
        let mut sum = 0.0f32;
        for i in from..=to {
            sum += self.levels[i as usize];
        }
        sum / (to - from + 1) as f32
    }
}

fn round_to_i32(v: f64) -> i32 {
    if v.is_nan() {
        0
    } else {
        (v + 0.5).floor().clamp(i32::MIN as f64, i32::MAX as f64) as i32
    }
}

fn estimate_key_from_chroma(chroma: &[f64; 12]) -> (i32, bool, f32) {
    let total: f64 = chroma.iter().sum();
    if total <= 1e-9 {
        return (-1, false, 0.0);
    }
    let normalized: [f64; 12] = std::array::from_fn(|i| chroma[i] / total);
    let mut best_major = -1i32;
    let mut best_major_score = f64::NEG_INFINITY;
    let mut best_minor = -1i32;
    let mut best_minor_score = f64::NEG_INFINITY;
    for root in 0..12 {
        let major = key_correlation(&normalized, root, &MAJOR_PROFILE);
        let minor = key_correlation(&normalized, root, &MINOR_PROFILE);
        if major > best_major_score {
            best_major_score = major;
            best_major = root as i32;
        }
        if minor > best_minor_score {
            best_minor_score = minor;
            best_minor = root as i32;
        }
    }
    let minor = best_minor_score > best_major_score;
    let best = if minor { best_minor_score } else { best_major_score };
    let second = if minor { best_major_score } else { best_minor_score };
    let confidence = ((best - second) / 0.05_f64.max(best.abs())).clamp(0.0, 1.0) as f32;
    (if minor { best_minor } else { best_major }, minor, confidence)
}

fn key_correlation(chroma: &[f64; 12], root: usize, profile: &[f64; 12]) -> f64 {
    let mut mean_chroma = 0.0;
    let mut mean_profile = 0.0;
    for i in 0..12 {
        mean_chroma += chroma[i];
        mean_profile += profile[i];
    }
    mean_chroma /= 12.0;
    mean_profile /= 12.0;
    let mut numerator = 0.0;
    let mut chroma_var = 0.0;
    let mut profile_var = 0.0;
    for i in 0..12 {
        let c = chroma[(root + i) % 12] - mean_chroma;
        let p = profile[i] - mean_profile;
        numerator += c * p;
        chroma_var += c * c;
        profile_var += p * p;
    }
    let denominator = (chroma_var * profile_var).sqrt();
    if denominator > 1e-9 { numerator / denominator } else { 0.0 }
}

unsafe fn push_byte_buffer(env: &mut JNIEnv, session: &mut AutomixSession, buffer: &JByteBuffer, encoding: i32) -> Option<i32> {
    if AsRef::<JObject>::as_ref(buffer).is_null() {
        return None;
    }
    let pos = env.call_method(buffer, "position", "()I", &[]).ok()?.i().ok()?;
    let limit = env.call_method(buffer, "limit", "()I", &[]).ok()?.i().ok()?;
    if pos < 0 || limit < pos {
        return None;
    }
    let size = (limit - pos) as usize;
    if size == 0 {
        return Some(0);
    }

    let mut scratch = std::mem::take(&mut session.byte_scratch);
    let consumed = if let Ok(ptr) = env.get_direct_buffer_address(buffer) {
        let cap = env.get_direct_buffer_capacity(buffer).ok()?;
        if pos as usize + size > cap {
            session.byte_scratch = scratch;
            return None;
        }
        let slice = slice::from_raw_parts(ptr.add(pos as usize), size);
        session.push_bytes(slice, encoding)
    } else {
        let arr_obj = env.call_method(buffer, "array", "()[B", &[]).ok()?.l().ok()?;
        let arr = JByteArray::from(arr_obj);
        let off = env.call_method(buffer, "arrayOffset", "()I", &[]).ok()?.i().ok()?;
        if off < 0 {
            session.byte_scratch = scratch;
            return None;
        }
        if scratch.len() < size {
            scratch.resize(size, 0);
        }
        if env.get_byte_array_region(&arr, off + pos, &mut scratch[..size]).is_err() {
            session.byte_scratch = scratch;
            return None;
        }
        session.push_bytes(slice::from_raw_parts(scratch.as_ptr() as *const u8, size), encoding)
    };
    session.byte_scratch = scratch;
    let new_pos = pos + consumed as i32;
    env.call_method(buffer, "position", "(I)Ljava/nio/Buffer;", &[jni::objects::JValue::Int(new_pos)]).ok()?;
    Some(consumed as i32)
}

#[no_mangle]
pub extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_automixCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
    channels: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        Box::into_raw(Box::new(AutomixSession::new(sample_rate, channels))) as jlong
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_automixDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            drop(Box::from_raw(handle as *mut AutomixSession));
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_automixConfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    channels: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(s) = (handle as *mut AutomixSession).as_mut() {
            s.configure(sample_rate, channels);
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_automixPushBuffer(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buffer: JByteBuffer,
    encoding: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(s) = (handle as *mut AutomixSession).as_mut() else { return -1; };
        push_byte_buffer(&mut env, s, &buffer, encoding).unwrap_or(-1)
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_automixDurationMs(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlong {
    (handle as *const AutomixSession).as_ref().map_or(0, |s| s.duration_ms())
}

#[allow(clippy::too_many_arguments)]
#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_automixFinish(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    meta: JDoubleArray,
    beat_out: JDoubleArray,
    strength_idx: JLongArray,
    strength_val: JFloatArray,
    section_starts: JLongArray,
    section_energies: JFloatArray,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(s) = (handle as *mut AutomixSession).as_mut() else { return -1; };
        if env.get_array_length(&meta).unwrap_or(0) < 8
            || env.get_array_length(&beat_out).unwrap_or(0) < 6
            || env.get_array_length(&strength_idx).unwrap_or(0) < 64
            || env.get_array_length(&strength_val).unwrap_or(0) < 64
            || env.get_array_length(&section_starts).unwrap_or(0) < 64
            || env.get_array_length(&section_energies).unwrap_or(0) < 64
        {
            return -1;
        }
        let mut m = [0.0f64; 8];
        let mut b = [0.0f64; 6];
        let mut si = [0i64; 64];
        let mut sv = [0.0f32; 64];
        let mut ss = [0i64; 64];
        let mut se = [0.0f32; 64];
        let n = s.finish(&mut m, &mut b, &mut si, &mut sv, &mut ss, &mut se);
        if env.set_double_array_region(&meta, 0, &m).is_err()
            || env.set_double_array_region(&beat_out, 0, &b).is_err()
            || env.set_long_array_region(&strength_idx, 0, &si).is_err()
            || env.set_float_array_region(&strength_val, 0, &sv).is_err()
            || env.set_long_array_region(&section_starts, 0, &ss).is_err()
            || env.set_float_array_region(&section_energies, 0, &se).is_err()
        {
            return -1;
        }
        n as jint
    }))
    .unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    fn synth_mixture(rate: i32, seconds: f64, freqs: &[f64], pulse_bpm: Option<f64>) -> Vec<f32> {
        let n = (rate as f64 * seconds) as usize;
        let mut out = Vec::with_capacity(n);
        let mut phase = vec![0.0f64; freqs.len()];
        for i in 0..n {
            let t = i as f64 / rate as f64;
            let mut s = 0.0f64;
            for (k, &f) in freqs.iter().enumerate() {
                phase[k] += 2.0 * PI * f / rate as f64;
                s += (phase[k].sin() * 0.12) + (2.0 * phase[k]).sin() * 0.04;
            }
            if let Some(bpm) = pulse_bpm {
                let beat_period = 60.0 / bpm;
                let pos = t % beat_period;
                if pos < 0.04 {
                    s += (-pos / 0.008).exp() * (2.0 * PI * 90.0 * pos).sin() * 0.9;
                }
            }
            out.push(s as f32);
        }
        out
    }

    fn encode(samples: &[f32], channels: usize, encoding: i32) -> Vec<u8> {
        let mut bytes = Vec::new();
        for &s in samples {
            match encoding {
                4 => {
                    for _ in 0..channels { bytes.extend_from_slice(&s.to_le_bytes()); }
                }
                3 => {
                    let q = ((s * 128.0).round() as i32 + 128).clamp(0, 255) as u8;
                    for _ in 0..channels { bytes.push(q); }
                }
                _ => {
                    let q = (s * 32768.0).round().clamp(-32768.0, 32767.0) as i16;
                    for _ in 0..channels { bytes.extend_from_slice(&q.to_le_bytes()); }
                }
            }
        }
        bytes
    }

    fn finish_summary(session: &mut AutomixSession) -> (Vec<f64>, [f64; 6], Vec<f32>) {
        let mut meta = [0.0f64; 8];
        let mut beat = [0.0f64; 6];
        let mut s_idx = [0i64; 64];
        let mut s_val = [0.0f32; 64];
        let mut starts = [0i64; 64];
        let mut energies = [0.0f32; 64];
        let n = session.finish(&mut meta, &mut beat, &mut s_idx, &mut s_val, &mut starts, &mut energies);
        (meta.to_vec(), beat, energies[..n].to_vec())
    }

    #[test]
    fn chunked_push_is_invariant_and_ignores_partial_frames() {
        let signal = synth_mixture(44_100, 8.0, &[261.63, 329.63, 392.0], Some(120.0));
        let bytes = encode(&signal, 2, 2);
        let mut whole = AutomixSession::new(44_100, 2);
        whole.push_bytes(&bytes, 2);
        let a = finish_summary(&mut whole);

        let mut chunked = AutomixSession::new(44_100, 2);
        for chunk in bytes.chunks(4 * 137) {
            chunked.push_bytes(chunk, 2);
        }
        // 不足一个立体声 frame（4 字节）的尾巴必须被忽略
        chunked.push_bytes(&bytes[..2], 2);
        let b = finish_summary(&mut chunked);
        assert_eq!(a.0[0], b.0[0]);
        assert!((a.0[1] - b.0[1]).abs() < 1e-5);
        assert_eq!(a.1[0], b.1[0]);
        assert_eq!(a.2, b.2);
    }

    #[test]
    fn pcm_8_16_float_and_multichannel_average_agree() {
        let mono = synth_mixture(48_000, 6.0, &[220.0, 261.63, 329.63], Some(120.0));
        let mono_q: Vec<f32> = mono.iter().map(|&s| (s * 128.0).round() / 128.0).collect();
        let b8 = encode(&mono_q, 1, 3);
        let b16 = encode(&mono_q, 1, 2);
        let bf = encode(&mono_q, 1, 4);

        let run = |bytes: &[u8], ch: i32, enc: i32| {
            let mut s = AutomixSession::new(48_000, ch);
            s.push_bytes(bytes, enc);
            finish_summary(&mut s)
        };
        let r8 = run(&b8, 1, 3);
        let r16 = run(&b16, 1, 2);
        let rf = run(&bf, 1, 4);
        assert!((r8.0[1] - r16.0[1]).abs() < 0.05, "8 vs 16 loudness: {} vs {}", r8.0[1], r16.0[1]);
        assert!((rf.0[1] - r16.0[1]).abs() < 0.05, "float vs 16 loudness");

        let stereo = encode(&mono_q, 2, 2);
        let r_st = run(&stereo, 2, 2);
        assert!((r_st.0[1] - r16.0[1]).abs() < 1e-3);

        let quarter: Vec<f32> = mono_q.iter().map(|s| s * 0.25).collect();
        let three_quarter: Vec<f32> = mono_q.iter().map(|s| s * 0.75).collect();
        let mut packed = Vec::new();
        for i in 0..quarter.len() {
            packed.extend_from_slice(&((quarter[i] * 32768.0) as i16).to_le_bytes());
            packed.extend_from_slice(&((three_quarter[i] * 32768.0) as i16).to_le_bytes());
        }
        let half_mono = encode(&mono_q.iter().map(|s| s * 0.5).collect::<Vec<_>>(), 1, 2);
        let r_half_ref = run(&half_mono, 1, 2);
        let r_avg = run(&packed, 2, 2);
        assert!((r_avg.0[1] - r_half_ref.0[1]).abs() < 0.05, "stereo avg loudness {} vs {}", r_avg.0[1], r_half_ref.0[1]);
    }

    #[test]
    fn sample_rate_switch_keeps_accumulated_totals_and_chroma() {
        let sig1 = synth_mixture(44_100, 6.0, &[261.63, 329.63, 392.0], Some(120.0));
        let sig2 = synth_mixture(48_000, 6.0, &[261.63, 329.63, 392.0], Some(120.0));
        let b1 = encode(&sig1, 1, 2);
        let b2 = encode(&sig2, 1, 2);
        let mut session = AutomixSession::new(44_100, 1);
        session.push_bytes(&b1, 2);
        let before = finish_summary(&mut session);
        session.configure(48_000, 1);
        session.push_bytes(&b2, 2);
        let after = finish_summary(&mut session);
        assert!(after.0[0] > before.0[0] + 5_000.0, "durationMs should accumulate across rate switch");
        assert!((after.0[1] - before.0[1]).abs() < 2.0, "loudness should remain similar");
        assert!(after.2.len() >= before.2.len());
        assert_eq!(after.0[2] as i32, before.0[2] as i32, "key from merged chroma should remain stable");
    }

    #[test]
    fn key_estimation_recognizes_c_major_and_a_minor() {
        let rate = 44_100;
        let cmaj = encode(&synth_mixture(rate, 10.0, &[261.63, 329.63, 392.0], None), 1, 2);
        let mut s1 = AutomixSession::new(rate, 1);
        s1.push_bytes(&cmaj, 2);
        let k1 = finish_summary(&mut s1);
        assert_eq!(k1.0[2] as i32, 0, "expected C major root, got meta {:?}", &k1.0[..5]);
        assert_eq!(k1.0[3] as i32, 0, "expected major mode");

        let amin = encode(&synth_mixture(rate, 10.0, &[220.0, 261.63, 329.63], None), 1, 2);
        let mut s2 = AutomixSession::new(rate, 1);
        s2.push_bytes(&amin, 2);
        let k2 = finish_summary(&mut s2);
        assert_eq!(k2.0[2] as i32, 9, "expected A minor root, got meta {:?}", &k2.0[..5]);
        assert_eq!(k2.0[3] as i32, 1, "expected minor mode");
    }

    #[test]
    fn beat_tracker_estimates_120_bpm_period() {
        let rate = 44_100;
        let pcm = synth_mixture(rate, 14.0, &[], Some(120.0));
        let bytes = encode(&pcm, 1, 2);
        let mut session = AutomixSession::new(rate, 1);
        session.push_bytes(&bytes, 2);
        let (_meta, beat, _sections) = finish_summary(&mut session);
        assert!(beat[0] > 0.0, "no beat grid: {beat:?}");
        assert!((beat[0] - 0.5).abs() < 0.04, "period expected ~0.5s, got {}", beat[0]);
    }
}
