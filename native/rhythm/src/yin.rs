//! YIN fundamental-frequency estimator (de Cheveigné & Kawahara 2002), ported from Kotlin Yin.
//! Uses a double-precision FFT for the difference function; runs on the mic analysis thread.

use jni::objects::{JClass, JFloatArray};
use jni::sys::{jfloat, jint, jlong};
use jni::JNIEnv;
use std::f64::consts::PI;
use std::panic::{catch_unwind, AssertUnwindSafe};

const MIN_HZ: f64 = 65.0;
const MAX_HZ: f64 = 1000.0;
const MAX_CANDIDATES: usize = 8;
const SILENT_ENERGY: f64 = 1e-10;

pub struct YinDsp {
    sample_rate: i32,
    window: usize,
    half: usize,
    min_tau: usize,
    max_tau: usize,
    size: usize,
    threshold: f64,
    cos_table: Vec<f64>,
    sin_table: Vec<f64>,
    reversed: Vec<usize>,
    re: Vec<f64>,
    im: Vec<f64>,
    energy: Vec<f64>,
    diff: Vec<f64>,
    cmndf: Vec<f64>,
    hz: [f32; MAX_CANDIDATES],
    value: [f32; MAX_CANDIDATES],
    source: Vec<f32>,
    analyzed: bool,
    pub candidates: usize,
    pub rms: f32,
}

impl YinDsp {
    pub fn new(sample_rate: i32, window: i32, threshold: f64) -> Self {
        let sample_rate = sample_rate.max(1);
        let window = window.max(2) as usize;
        let half = window / 2;
        let min_tau = ((sample_rate as f64 / MAX_HZ).floor() as usize).max(2);
        let max_tau = ((sample_rate as f64 / MIN_HZ).ceil() as usize).min(half.saturating_sub(2));
        let highest = highest_one_bit((window - 1).max(1));
        let size = highest << 1;
        let cos_table: Vec<f64> = (0..size / 2)
            .map(|i| (-2.0 * PI * i as f64 / size as f64).cos())
            .collect();
        let sin_table: Vec<f64> = (0..size / 2)
            .map(|i| (-2.0 * PI * i as f64 / size as f64).sin())
            .collect();
        let bits = size.trailing_zeros();
        let reversed: Vec<usize> = (0..size)
            .map(|i| i.reverse_bits() >> (usize::BITS - bits))
            .collect();
        Self {
            sample_rate,
            window,
            half,
            min_tau,
            max_tau,
            size,
            threshold,
            cos_table,
            sin_table,
            reversed,
            re: vec![0.0; size],
            im: vec![0.0; size],
            energy: vec![0.0; window + 1],
            diff: vec![0.0; half],
            cmndf: vec![0.0; half],
            hz: [0.0; MAX_CANDIDATES],
            value: [0.0; MAX_CANDIDATES],
            source: vec![0.0; window],
            analyzed: false,
            candidates: 0,
            rms: 0.0,
        }
    }

    #[cfg(test)]
    pub fn analyze(&mut self, samples: &[f32], offset: usize, min_rms: f32) -> usize {
        let window = self.window;
        if offset.saturating_add(window) > samples.len() {
            self.candidates = 0;
            self.analyzed = false;
            self.rms = 0.0;
            return 0;
        }
        self.source[..window].copy_from_slice(&samples[offset..offset + window]);
        self.analyze_source(min_rms)
    }

    pub fn analyze_source(&mut self, min_rms: f32) -> usize {
        self.candidates = 0;
        self.analyzed = false;
        let window = self.window;
        let mut sum = 0.0f64;
        self.energy[0] = 0.0;
        for i in 0..window {
            let v = self.source[i] as f64;
            sum += v * v;
            self.energy[i + 1] = sum;
        }
        self.rms = (sum / window as f64).sqrt() as f32;
        if sum < SILENT_ENERGY * window as f64 || self.rms < min_rms {
            return 0;
        }
        let size = self.size;
        let half = self.half;
        for i in 0..size {
            self.re[i] = if i < half { self.source[i] as f64 } else { 0.0 };
            self.im[i] = if i < window { self.source[i] as f64 } else { 0.0 };
        }
        fft_transform(
            size,
            &self.reversed,
            &self.cos_table,
            &self.sin_table,
            &mut self.re,
            &mut self.im,
            false,
        );
        let mask = size - 1;
        for k in 0..=size / 2 {
            let j = (size - k) & mask;
            let zr = self.re[k];
            let zi = self.im[k];
            let wr = self.re[j];
            let wi = self.im[j];
            let ar = (zr + wr) * 0.5;
            let ai = (zi - wi) * 0.5;
            let xr = (zi + wi) * 0.5;
            let xi = (wr - zr) * 0.5;
            let pr = ar * xr + ai * xi;
            let pi = ar * xi - ai * xr;
            self.re[k] = pr;
            self.im[k] = pi;
            self.re[j] = pr;
            self.im[j] = -pi;
        }
        fft_transform(
            size,
            &self.reversed,
            &self.cos_table,
            &self.sin_table,
            &mut self.re,
            &mut self.im,
            true,
        );
        let e0 = self.energy[half];
        let last = (half - 1).min(self.max_tau + 1);
        self.diff[0] = 0.0;
        self.cmndf[0] = 1.0;
        let mut running = 0.0f64;
        for tau in 1..=last {
            let r = self.re[tau] / size as f64;
            let d = (e0 + self.energy[tau + half] - self.energy[tau] - 2.0 * r).max(0.0);
            self.diff[tau] = d;
            running += d;
            self.cmndf[tau] = if running > 0.0 {
                d * tau as f64 / running
            } else {
                1.0
            };
        }
        self.analyzed = true;
        let mut tau = self.min_tau;
        while tau <= self.max_tau && self.candidates < MAX_CANDIDATES {
            if self.cmndf[tau] < self.threshold {
                while tau + 1 <= self.max_tau && self.cmndf[tau + 1] < self.cmndf[tau] {
                    tau += 1;
                }
                self.record(tau);
                while tau <= self.max_tau && self.cmndf[tau] < self.threshold {
                    tau += 1;
                }
            } else {
                tau += 1;
            }
        }
        self.candidates
    }

    fn record(&mut self, tau: usize) {
        let length = self.window.saturating_sub(tau + 1);
        let s0 = self.lag_difference(tau - 1, length);
        let s1 = self.lag_difference(tau, length);
        let s2 = self.lag_difference(tau + 1, length);
        let curvature = s0 - 2.0 * s1 + s2;
        let shift = if curvature > 1e-12 {
            ((s0 - s2) / (2.0 * curvature)).clamp(-1.0, 1.0)
        } else {
            0.0
        };
        let index = self.candidates;
        self.hz[index] = (self.sample_rate as f64 / (tau as f64 + shift)) as f32;
        self.value[index] = self.cmndf[tau] as f32;
        self.candidates += 1;
    }

    fn lag_difference(&self, lag: usize, length: usize) -> f64 {
        let mut sum = 0.0f64;
        for j in 0..length {
            let d = self.source[j] as f64 - self.source[j + lag] as f64;
            sum += d * d;
        }
        sum
    }

    pub fn candidate_hz(&self, i: usize) -> f32 {
        self.hz.get(i).copied().unwrap_or(0.0)
    }

    pub fn candidate_value(&self, i: usize) -> f32 {
        self.value.get(i).copied().unwrap_or(0.0)
    }

    #[cfg(test)]
    pub fn candidate_midi(&self, i: usize) -> f32 {
        midi_of(self.candidate_hz(i) as f64)
    }

    #[inline]
    fn midi_at(&self, i: usize) -> f32 {
        midi_of(self.candidate_hz(i) as f64)
    }

    pub fn periodicity_near(&self, midi: f32, cents: f32) -> f32 {
        if !self.analyzed || midi.is_nan() {
            return 1.0;
        }
        let center = self.sample_rate as f64 / hz_of(midi);
        let ratio = 2.0f64.powf(cents as f64 / 1200.0);
        let from = ((center / ratio).floor() as i64).max(self.min_tau as i64);
        let to = ((center * ratio).ceil() as i64).min(self.max_tau as i64);
        if from > to {
            return 1.0;
        }
        let mut best = 1.0f64;
        for tau in from as usize..=to as usize {
            if self.cmndf[tau] < best {
                best = self.cmndf[tau];
            }
        }
        best as f32
    }
}

fn highest_one_bit(x: usize) -> usize {
    if x == 0 {
        0
    } else {
        1usize << (usize::BITS - 1 - x.leading_zeros())
    }
}

fn midi_of(hz: f64) -> f32 {
    (69.0 + 12.0 * (hz / 440.0).ln() / 2.0f64.ln()) as f32
}

fn hz_of(midi: f32) -> f64 {
    440.0 * 2.0f64.powf((midi as f64 - 69.0) / 12.0)
}

fn fft_transform(
    n: usize,
    reversed: &[usize],
    cos_table: &[f64],
    sin_table: &[f64],
    re: &mut [f64],
    im: &mut [f64],
    inverse: bool,
) {
    for i in 0..n {
        let j = reversed[i];
        if j > i {
            re.swap(i, j);
            im.swap(i, j);
        }
    }
    let mut size = 2usize;
    while size <= n {
        let half = size / 2;
        let step = n / size;
        let mut start = 0usize;
        while start < n {
            let mut k = 0usize;
            for j in start..start + half {
                let wr = cos_table[k];
                let wi = if inverse { -sin_table[k] } else { sin_table[k] };
                let l = j + half;
                let tr = re[l] * wr - im[l] * wi;
                let ti = re[l] * wi + im[l] * wr;
                re[l] = re[j] - tr;
                im[l] = im[j] - ti;
                re[j] += tr;
                im[j] += ti;
                k += step;
            }
            start += size;
        }
        size <<= 1;
    }
}

#[no_mangle]
pub extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate: jint,
    window: jint,
    threshold: jni::sys::jdouble,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        Box::into_raw(Box::new(YinDsp::new(sample_rate, window, threshold))) as jlong
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            drop(Box::from_raw(handle as *mut YinDsp));
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinAnalyze(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    samples: JFloatArray,
    offset: jint,
    min_rms: jfloat,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let dsp = match (handle as *mut YinDsp).as_mut() {
            Some(d) => d,
            None => return 0,
        };
        if offset < 0 {
            return 0;
        }
        let window = dsp.window;
        if env.get_array_length(&samples).unwrap_or(0) < offset + window as jint {
            return 0;
        }
        if env.get_float_array_region(&samples, offset, &mut dsp.source[..window]).is_err() {
            return 0;
        }
        dsp.analyze_source(min_rms) as jint
    }))
    .unwrap_or(0);
    result
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinRms(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jfloat {
    catch_unwind(AssertUnwindSafe(|| {
        (handle as *mut YinDsp).as_ref().map(|d| d.rms).unwrap_or(0.0)
    }))
    .unwrap_or(0.0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinCandidateHz(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    index: jint,
) -> jfloat {
    catch_unwind(AssertUnwindSafe(|| {
        (handle as *mut YinDsp)
            .as_ref()
            .map(|d| d.candidate_hz(index.max(0) as usize))
            .unwrap_or(0.0)
    }))
    .unwrap_or(0.0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinAnalyzeCandidates(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    samples: JFloatArray,
    offset: jint,
    min_rms: jfloat,
    out: JFloatArray,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let dsp = match (handle as *mut YinDsp).as_mut() {
            Some(d) => d,
            None => return 0,
        };
        if offset < 0 {
            return 0;
        }
        let window = dsp.window;
        if env.get_array_length(&samples).unwrap_or(0) < offset + window as jint
            || env.get_array_length(&out).unwrap_or(0) < (MAX_CANDIDATES + 1) as jint
        {
            return 0;
        }
        if env.get_float_array_region(&samples, offset, &mut dsp.source[..window]).is_err() {
            return 0;
        }
        let count = dsp.analyze_source(min_rms);
        let mut buf = [0.0f32; MAX_CANDIDATES + 1];
        for i in 0..count.min(MAX_CANDIDATES) {
            buf[i] = dsp.midi_at(i);
        }
        buf[MAX_CANDIDATES] = dsp.rms;
        if env.set_float_array_region(&out, 0, &buf).is_err() {
            return 0;
        }
        count as jint
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinCandidateValue(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    index: jint,
) -> jfloat {
    catch_unwind(AssertUnwindSafe(|| {
        (handle as *mut YinDsp)
            .as_ref()
            .map(|d| d.candidate_value(index.max(0) as usize))
            .unwrap_or(0.0)
    }))
    .unwrap_or(0.0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_yinPeriodicityNear(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    midi: jfloat,
    cents: jfloat,
) -> jfloat {
    catch_unwind(AssertUnwindSafe(|| {
        (handle as *mut YinDsp)
            .as_ref()
            .map(|d| d.periodicity_near(midi, cents))
            .unwrap_or(1.0)
    }))
    .unwrap_or(1.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn yin_detects_440hz() {
        let rate = 48_000i32;
        let window = 2048usize;
        let mut yin = YinDsp::new(rate, window as i32, 0.20);
        let samples: Vec<f32> = (0..window)
            .map(|i| (2.0 * PI * 440.0 * i as f64 / rate as f64).sin() as f32)
            .collect();
        let count = yin.analyze(&samples, 0, 0.0);
        assert!(count >= 1, "expected at least one candidate");
        let midi = yin.candidate_midi(0);
        assert!((midi - 69.0).abs() < 0.35, "expected A4 (69), got {midi}");
        assert!(yin.periodicity_near(69.0, 50.0) < 0.2);
    }

    #[test]
    fn silence_has_no_candidates() {
        let mut yin = YinDsp::new(48_000, 2048, 0.20);
        let samples = vec![0.0f32; 2048];
        assert_eq!(yin.analyze(&samples, 0, 0.0), 0);
        assert_eq!(yin.rms, 0.0);
        assert_eq!(yin.periodicity_near(69.0, 50.0), 1.0);
    }
}
