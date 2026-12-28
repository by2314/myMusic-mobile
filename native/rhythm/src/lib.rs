use jni::objects::{JClass, JDoubleArray, JFloatArray};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::VecDeque;
use std::f64::consts::PI;

mod automix;
mod beat;
mod center;
mod gain;
mod lyrics;
mod pipeline;
mod sink;
mod yin;

const FFT_SIZE: usize = 2048;
const HALF_FFT: usize = FFT_SIZE / 2;
const BAND_COUNT: usize = 48;

const MIN_DB: f32 = -100.0;
const MAX_DB: f32 = -30.0;
const ENERGY_ATTACK: f32 = 0.62;
const ENERGY_RELEASE: f32 = 0.13;

const AGC_FLOOR_SPAN: f32 = 24.0;
const AGC_MAX_RISE: f32 = 0.35;
const AGC_MAX_FALL: f32 = 0.0008;
const AGC_MIN_FALL: f32 = 0.15;
const AGC_MIN_RISE: f32 = 0.03;
const AGC_SILENCE: f32 = 12.0;
const AGC_GAMMA: f32 = 0.75;

const ONSET_WINDOW_MS: f32 = 1_000.0;
const ONSET_REFRACTORY_MS: f32 = 110.0;
const ONSET_RELEASE_MS: f32 = 125.0;
const ONSET_MIN_FLUX: f32 = 40.0;
const ONSET_MIN_HISTORY: usize = 8;
const ONSET_JUMP: f32 = 1.6;

const KICK_REFRACTORY_MS: f32 = 280.0;
const KICK_SENSITIVITY: f32 = 45.0;

const LOUDNESS_FLOOR_DB: f32 = -42.0;
const LOUDNESS_CEIL_DB: f32 = -8.0;

const CHROMA_MIN_HZ: f64 = 55.0;
const CHROMA_MAX_HZ: f64 = 2_000.0;

struct RealFft {
    reversed: Vec<usize>,
    cos_table: Vec<f32>,
    sin_table: Vec<f32>,
}

impl RealFft {
    fn new() -> Self {
        let size = FFT_SIZE;
        let mut reversed = vec![0usize; size];
        for i in 0..size {
            let mut v = i;
            let mut r = 0;
            for _ in 0..11 {
                r = (r << 1) | (v & 1);
                v >>= 1;
            }
            reversed[i] = r;
        }
        let cos_table = (0..size / 2).map(|i| (-2.0 * PI * i as f64 / size as f64).cos() as f32).collect();
        let sin_table = (0..size / 2).map(|i| (-2.0 * PI * i as f64 / size as f64).sin() as f32).collect();
        Self { reversed, cos_table, sin_table }
    }

    fn transform(&self, real: &mut [f32], imag: &mut [f32]) {
        let size = FFT_SIZE;
        for i in 0..size {
            let j = self.reversed[i];
            if j > i {
                real.swap(i, j);
                imag.swap(i, j);
            }
        }
        let mut length = 2usize;
        while length <= size {
            let half = length / 2;
            let table_step = size / length;
            let mut base = 0usize;
            while base < size {
                for j in 0..half {
                    let even = base + j;
                    let odd = even + half;
                    let ti = j * table_step;
                    let wr = self.cos_table[ti];
                    let wi = self.sin_table[ti];
                    let or = real[odd];
                    let oi = imag[odd];
                    let pr = or * wr - oi * wi;
                    let pi = or * wi + oi * wr;
                    let er = real[even];
                    let ei = imag[even];
                    real[even] = er + pr;
                    imag[even] = ei + pi;
                    real[odd] = er - pr;
                    imag[odd] = ei - pi;
                }
                base += length;
            }
            length <<= 1;
        }
    }
}

struct AgcTracker {
    min: f32,
    max: f32,
    span: f32,
    ready: bool,
}

impl AgcTracker {
    fn new() -> Self {
        Self { min: 0.0, max: 0.0, span: AGC_FLOOR_SPAN, ready: false }
    }
    fn reset(&mut self) {
        *self = Self::new();
    }
    fn push(&mut self, value: f32) -> f32 {
        if !value.is_finite() || value < AGC_SILENCE {
            return 0.0;
        }
        let v = value.clamp(0.0, 255.0);
        if !self.ready {
            self.min = v;
            self.max = v + AGC_FLOOR_SPAN;
            self.span = AGC_FLOOR_SPAN;
            self.ready = true;
        } else {
            if v > self.max {
                self.max += (v - self.max) * AGC_MAX_RISE;
            } else {
                self.max -= (self.max - v) * AGC_MAX_FALL;
            }
            if v < self.min {
                self.min += (v - self.min) * AGC_MIN_FALL;
            } else {
                self.min += (v - self.min) * AGC_MIN_RISE;
            }
            self.min = self.min.clamp(0.0, 255.0 - AGC_FLOOR_SPAN);
            self.span = (self.max - self.min).max(AGC_FLOOR_SPAN);
            self.max = (self.min + self.span).min(255.0);
        }
        ((value - self.min) / self.span).clamp(0.0, 1.0).powf(AGC_GAMMA)
    }
}

struct BandFlux {
    previous: Vec<f32>,
    from: i32,
}

impl BandFlux {
    fn new() -> Self {
        Self { previous: Vec::new(), from: -1 }
    }
    fn reset(&mut self) {
        self.previous.clear();
        self.from = -1;
    }
    fn push(&mut self, spectrum: &[f32], from: usize, to: usize) -> f32 {
        let end = to.min(spectrum.len());
        if end <= from {
            return 0.0;
        }
        let count = end - from;
        if self.previous.len() != count || self.from != from as i32 {
            self.previous = spectrum[from..end].to_vec();
            self.from = from as i32;
            return 0.0;
        }
        let mut flux = 0.0;
        for i in 0..count {
            let cur = spectrum[from + i];
            let diff = cur - self.previous[i];
            if diff > 0.0 {
                flux += diff;
            }
            self.previous[i] = cur;
        }
        flux / count as f32
    }
}

struct OnsetResult {
    onset: bool,
    flux: f32,
    pulse: f32,
}

struct OnsetDetector {
    bins: usize,
    refractory_ms: f32,
    previous: Vec<f32>,
    envelope: f32,
    clock_ms: f32,
    last_onset_ms: f32,
    history: VecDeque<(f32, f32)>,
}

impl OnsetDetector {
    fn new(refractory_ms: f32) -> Self {
        Self {
            bins: 80,
            refractory_ms,
            previous: Vec::new(),
            envelope: 0.0,
            clock_ms: 0.0,
            last_onset_ms: f32::NEG_INFINITY,
            history: VecDeque::new(),
        }
    }
    fn reset(&mut self) {
        self.previous.clear();
        self.envelope = 0.0;
        self.clock_ms = 0.0;
        self.last_onset_ms = f32::NEG_INFINITY;
        self.history.clear();
    }
    fn push(&mut self, spectrum: &[f32], dt_ms: f32, sensitivity: f32, bin_limit: usize) -> OnsetResult {
        let dt = if dt_ms.is_finite() && dt_ms != 0.0 {
            dt_ms.clamp(1.0, 500.0)
        } else {
            1000.0 / 30.0
        };
        self.clock_ms += dt;
        self.envelope *= (-dt / ONSET_RELEASE_MS).exp();

        let count = self.bins.max(1).min(bin_limit.max(1)).min(spectrum.len());
        if self.previous.len() != count {
            self.previous = spectrum[..count].to_vec();
            return OnsetResult { onset: false, flux: 0.0, pulse: self.envelope };
        }

        let mut flux = 0.0f32;
        for i in 0..count {
            let diff = spectrum[i] - self.previous[i];
            if diff > 0.0 {
                flux += diff;
            }
            self.previous[i] = spectrum[i];
        }

        let floor = self.clock_ms - ONSET_WINDOW_MS;
        while self.history.front().map_or(false, |h| h.0 <= floor) {
            self.history.pop_front();
        }
        let n = self.history.len();
        let mean = if n > 0 { self.history.iter().map(|h| h.1).sum::<f32>() / n as f32 } else { 0.0 };
        let var = if n > 0 {
            self.history.iter().map(|h| (h.1 - mean) * (h.1 - mean)).sum::<f32>() / n as f32
        } else {
            0.0
        };
        let std = var.sqrt();
        let sens = if sensitivity.is_finite() { sensitivity.clamp(0.0, 100.0) } else { 0.0 };
        let k = 2.0 - sens / 100.0 * 1.2;
        let threshold = ONSET_MIN_FLUX.max(mean + k * std).max(mean * ONSET_JUMP);

        let detected = n >= ONSET_MIN_HISTORY
            && flux >= ONSET_MIN_FLUX
            && flux > threshold
            && self.clock_ms - self.last_onset_ms >= self.refractory_ms;
        if detected {
            self.last_onset_ms = self.clock_ms;
            self.envelope = 1.0;
        }
        self.history.push_back((self.clock_ms, flux));
        OnsetResult { onset: detected, flux, pulse: self.envelope }
    }
}

struct RhythmEngine {
    fft: RealFft,
    window: Vec<f32>,
    real: Vec<f32>,
    imag: Vec<f32>,
    spectrum: Vec<f32>,
    magnitudes: Vec<f32>,
    chroma: [f64; 12],
    bass_agc: AgcTracker,
    mid_agc: AgcTracker,
    treble_agc: AgcTracker,
    onset: OnsetDetector,
    kick_onset: OnsetDetector,
    mid_flux: BandFlux,
    smooth_energy: f32,
    last_raw_energy: f32,
}

impl RhythmEngine {
    fn new() -> Self {
        let window = (0..FFT_SIZE)
            .map(|i| (0.5 - 0.5 * (2.0 * PI * i as f64 / (FFT_SIZE - 1) as f64).cos()) as f32)
            .collect();
        Self {
            fft: RealFft::new(),
            window,
            real: vec![0.0; FFT_SIZE],
            imag: vec![0.0; FFT_SIZE],
            spectrum: vec![0.0; HALF_FFT],
            magnitudes: vec![0.0; HALF_FFT],
            chroma: [0.0; 12],
            bass_agc: AgcTracker::new(),
            mid_agc: AgcTracker::new(),
            treble_agc: AgcTracker::new(),
            onset: OnsetDetector::new(ONSET_REFRACTORY_MS),
            kick_onset: OnsetDetector::new(KICK_REFRACTORY_MS),
            mid_flux: BandFlux::new(),
            smooth_energy: 0.0,
            last_raw_energy: 0.0,
        }
    }

    fn reset(&mut self) {
        self.bass_agc.reset();
        self.mid_agc.reset();
        self.treble_agc.reset();
        self.onset.reset();
        self.kick_onset.reset();
        self.mid_flux.reset();
        self.smooth_energy = 0.0;
        self.last_raw_energy = 0.0;
        self.chroma = [0.0; 12];
    }

    fn analyze(&mut self, samples: &[f32], sample_rate_hz: i32, dt_ms: f32, out: &mut [f32]) {
        let mut squares = 0.0f32;
        for i in 0..FFT_SIZE {
            let s = samples[i];
            squares += s * s;
            self.real[i] = s * self.window[i];
            self.imag[i] = 0.0;
        }
        self.fft.transform(&mut self.real, &mut self.imag);

        for i in 0..HALF_FFT {
            let mag = 2.0 * (self.real[i] * self.real[i] + self.imag[i] * self.imag[i]).sqrt() / FFT_SIZE as f32;
            self.magnitudes[i] = mag;
            let db = 20.0 * mag.max(1e-12).log10();
            self.spectrum[i] = ((db - MIN_DB) / (MAX_DB - MIN_DB) * 255.0).clamp(0.0, 255.0);
        }
        // 色度能量：同一趟 FFT 顺带累计，调性估计直接用
        let chroma_bin_hz = sample_rate_hz as f64 / FFT_SIZE as f64;
        if chroma_bin_hz > 0.0 {
            let from = (CHROMA_MIN_HZ / chroma_bin_hz).ceil() as usize;
            let to = ((CHROMA_MAX_HZ / chroma_bin_hz).floor() as usize).min(HALF_FFT - 1);
            for bin in from..=to {
                let mag = self.magnitudes[bin] as f64;
                if mag <= 0.0 {
                    continue;
                }
                let freq = bin as f64 * chroma_bin_hz;
                if freq <= 0.0 {
                    continue;
                }
                let midi = 69.0 + 12.0 * (freq / 440.0).ln() / std::f64::consts::LN_2;
                let pitch = (midi.round() as i64).rem_euclid(12) as usize;
                self.chroma[pitch] += mag * mag;
            }
        }
        let rms = (squares / FFT_SIZE as f32).sqrt();
        let loudness_db = 20.0 * rms.max(1e-6).log10();
        let loudness = ((loudness_db - LOUDNESS_FLOOR_DB) / (LOUDNESS_CEIL_DB - LOUDNESS_FLOOR_DB)).clamp(0.0, 1.0);

        let bins = HALF_FFT;
        let band_end = |freq: f32| -> usize {
            let width = sample_rate_hz as f64 / (bins * 2) as f64;
            bins.min((freq as f64 / width).ceil() as usize)
        };
        let bass_end = band_end(690.0);
        let mid_end = band_end(4_000.0);
        let treble_end = band_end(14_000.0);

        let spec = &self.spectrum[..];
        let onset_res = self.onset.push(spec, dt_ms, 55.0, treble_end);
        let kick_res = self.kick_onset.push(spec, dt_ms, KICK_SENSITIVITY, bass_end);
        let flux_mid = self.mid_flux.push(spec, bass_end, mid_end);

        let avg = |from: usize, to: usize| -> f32 {
            if to <= from || to > spec.len() { return 0.0; }
            spec[from..to].iter().sum::<f32>() / (to - from) as f32
        };
        let raw_bass = avg(0, bass_end);
        let raw_mid = avg(bass_end, mid_end);
        let raw_treble = avg(mid_end, treble_end);
        self.last_raw_energy = (raw_bass * 1.4 + raw_mid + raw_treble * 0.6) / 3.0;

        let bass = self.bass_agc.push(raw_bass);
        let mid = self.mid_agc.push(raw_mid);
        let treble = self.treble_agc.push(raw_treble);
        let coeff = if bass > self.smooth_energy { ENERGY_ATTACK } else { ENERGY_RELEASE };
        self.smooth_energy += (bass - self.smooth_energy) * coeff;

        let bin_hz = sample_rate_hz as f32 / (bins * 2) as f32;
        let top = (bins - 1).min((16_000f32 / bin_hz).round() as usize).max(64).min(bins - 1);

        out[0] = self.smooth_energy;
        out[1] = bass;
        out[2] = mid;
        out[3] = treble;
        out[4] = onset_res.pulse;
        out[5] = if onset_res.onset { 1.0 } else { 0.0 };
        out[6] = loudness;
        out[7] = if kick_res.onset { 1.0 } else { 0.0 };
        out[8] = if bass_end > 0 { kick_res.flux / bass_end as f32 } else { 0.0 };
        out[9] = flux_mid;

        let mut peak = 0.0f32;
        let mut peak_idx = 0usize;
        for i in 0..bins {
            if spec[i] > peak {
                peak = spec[i];
                peak_idx = i;
            }
        }
        out[10] = if peak > 0.0 { peak_idx as f32 * sample_rate_hz as f32 / (bins * 2) as f32 } else { 0.0 };
        out[11] = self.last_raw_energy;

        for i in 0..BAND_COUNT {
            let f = i as f32 / (BAND_COUNT - 1) as f32;
            let bin = bins.min((f * f * top as f32) as usize).min(bins - 1);
            out[12 + i] = spec[bin] / 255.0;
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_create(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    Box::into_raw(Box::new(RhythmEngine::new())) as jlong
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_destroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut RhythmEngine));
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_reset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Some(engine) = (handle as *mut RhythmEngine).as_mut() {
        engine.reset();
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_analyze(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    samples: JFloatArray,
    sample_rate_hz: jint,
    dt_ms: jfloat,
    out: JFloatArray,
) -> jboolean {
    let engine = match (handle as *mut RhythmEngine).as_mut() {
        Some(e) => e,
        None => return JNI_FALSE,
    };
    if env.get_array_length(&samples).unwrap_or(0) < FFT_SIZE as jint
        || env.get_array_length(&out).unwrap_or(0) < 60
    {
        return JNI_FALSE;
    }
    // 实时分析每 33ms 调用一次：用栈上缓冲，避免每次在堆上分配 2048 + 60 个 f32。
    let mut input = [0.0f32; FFT_SIZE];
    if env.get_float_array_region(&samples, 0, &mut input).is_err() {
        return JNI_FALSE;
    }
    let mut result = [0.0f32; 60];
    engine.analyze(&input, sample_rate_hz as i32, dt_ms as f32, &mut result);
    if env.set_float_array_region(&out, 0, &result).is_err() {
        return JNI_FALSE;
    }
    JNI_TRUE
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_chroma(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out: JDoubleArray,
) -> jboolean {
    let engine = match (handle as *mut RhythmEngine).as_mut() {
        Some(e) => e,
        None => return JNI_FALSE,
    };
    if env.get_array_length(&out).unwrap_or(0) < 12 {
        return JNI_FALSE;
    }
    if env.set_double_array_region(&out, 0, &engine.chroma).is_err() {
        return JNI_FALSE;
    }
    JNI_TRUE
}

#[cfg(test)]
mod chroma_tests {
    use super::*;

    #[test]
    fn chroma_tracks_sine_pitch_class() {
        let mut engine = RhythmEngine::new();
        let sample_rate = 48_000i32;
        let freq = 440.0f64; // A4 -> 音级 9
        let samples: Vec<f32> = (0..FFT_SIZE)
            .map(|i| (2.0 * PI * i as f64 * freq / sample_rate as f64).sin() as f32)
            .collect();
        let mut out = vec![0.0f32; 60];
        engine.analyze(&samples, sample_rate, 1000.0 / 30.0, &mut out);
        let total: f64 = engine.chroma.iter().sum();
        assert!(total > 0.0, "chroma should accumulate energy");
        let peak = (0..12)
            .max_by(|&a, &b| engine.chroma[a].partial_cmp(&engine.chroma[b]).unwrap())
            .unwrap();
        assert_eq!(peak, 9, "A4 should peak in pitch class A, got {peak}");
    }
}
