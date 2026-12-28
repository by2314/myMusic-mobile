//! Real-time center-channel extraction (live vocal removal), ported from Kotlin CenterExtractor.
//! Two packed-L/R complex FFTs per hop run on the audio thread; keeping them in Rust removes
//! Kotlin FFT/array overhead from the render thread.

use jni::objects::{JDoubleArray, JFloatArray, JClass};
use jni::sys::{jboolean, jdouble, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::f64::consts::PI;
use std::panic::{catch_unwind, AssertUnwindSafe};

const LOW_HZ: f64 = 200.0;
const DETECT_LOW_HZ: f64 = 120.0;
const DETECT_HIGH_HZ: f64 = 8000.0;
const EDGE_BINS: i32 = 4;
const ALPHA_MEMORY: f32 = 0.3;

pub struct CenterDsp {
    n: usize,
    window: Vec<f32>,
    cos_table: Vec<f32>,
    sin_table: Vec<f32>,
    reversed: Vec<usize>,
    spec_re: Vec<f32>,
    spec_im: Vec<f32>,
    center_re: Vec<f32>,
    center_im: Vec<f32>,
    alpha_smooth: Vec<f32>,
    bin_lo: usize,
    detect_lo: usize,
    detect_hi: usize,
    frame_l: Vec<f32>,
    frame_r: Vec<f32>,
    ola: Vec<f32>,
    pub mid: f64,
    pub side: f64,
}

impl CenterDsp {
    pub fn new(n: i32, rate: i32) -> Self {
        let n = n.max(2) as usize;
        assert!(n.is_power_of_two(), "FFT length must be a power of two");
        let rate = rate.max(1);
        let half = n / 2;
        let window: Vec<f32> = (0..n)
            .map(|i| (PI * (i as f64 + 0.5) / n as f64).sin() as f32)
            .collect();
        let cos_table: Vec<f32> = (0..half)
            .map(|i| (-2.0 * PI * i as f64 / n as f64).cos() as f32)
            .collect();
        let sin_table: Vec<f32> = (0..half)
            .map(|i| (-2.0 * PI * i as f64 / n as f64).sin() as f32)
            .collect();
        let bits = n.trailing_zeros();
        let reversed: Vec<usize> = (0..n)
            .map(|i| i.reverse_bits() >> (usize::BITS - bits))
            .collect();
        let bin_lo = ((LOW_HZ * n as f64 / rate as f64).ceil() as i64).clamp(1, half as i64) as usize;
        let detect_lo = ((DETECT_LOW_HZ * n as f64 / rate as f64).ceil() as i64).max(1) as usize;
        let detect_hi = ((DETECT_HIGH_HZ * n as f64 / rate as f64).floor() as i64)
            .min(half as i64 - 1)
            .max(0) as usize;
        Self {
            n,
            window,
            cos_table,
            sin_table,
            reversed,
            spec_re: vec![0.0; n],
            spec_im: vec![0.0; n],
            center_re: vec![0.0; n],
            center_im: vec![0.0; n],
            alpha_smooth: vec![0.0; half + 1],
            bin_lo,
            detect_lo,
            detect_hi,
            frame_l: vec![0.0; n],
            frame_r: vec![0.0; n],
            ola: vec![0.0; n],
            mid: 0.0,
            side: 0.0,
        }
    }

    pub fn reset(&mut self) {
        self.alpha_smooth.fill(0.0);
    }

    /// Analyze one frame, accumulating the synthesized center into `ola`.
    #[cfg(test)]
    pub fn analyze(&mut self, frame_l: &[f32], frame_r: &[f32], ola: &mut [f32]) {
        let n = self.n;
        if frame_l.len() < n || frame_r.len() < n || ola.len() < n {
            return;
        }
        self.frame_l[..n].copy_from_slice(&frame_l[..n]);
        self.frame_r[..n].copy_from_slice(&frame_r[..n]);
        self.ola[..n].copy_from_slice(&ola[..n]);
        self.analyze_loaded();
        ola[..n].copy_from_slice(&self.ola[..n]);
    }

    fn analyze_loaded(&mut self) {
        let n = self.n;
        let half = n / 2;
        for m in 0..n {
            let w = self.window[m];
            self.spec_re[m] = self.frame_l[m] * w;
            self.spec_im[m] = self.frame_r[m] * w;
        }
        fft_transform(
            n,
            &self.reversed,
            &self.cos_table,
            &self.sin_table,
            &mut self.spec_re,
            &mut self.spec_im,
            false,
        );
        self.center_re.fill(0.0);
        self.center_im.fill(0.0);
        let mut mid_sum = 0.0f64;
        let mut side_sum = 0.0f64;
        for k in 0..=half {
            let nk = (n - k) % n;
            let zr = self.spec_re[k];
            let zi = self.spec_im[k];
            let cr = self.spec_re[nk];
            let ci = -self.spec_im[nk];
            let lr = (zr + cr) * 0.5f32;
            let li = (zi + ci) * 0.5f32;
            let rr = (zi - ci) * 0.5f32;
            let ri = -(zr - cr) * 0.5f32;
            let sr = lr + rr;
            let si = li + ri;
            if k >= self.detect_lo && k <= self.detect_hi {
                let dr = lr - rr;
                let di = li - ri;
                mid_sum += (sr * sr + si * si) as f64;
                side_sum += (dr * dr + di * di) as f64;
            }
            if k < self.bin_lo {
                continue;
            }
            let alpha = self.alpha_smooth[k] * ALPHA_MEMORY
                + center_weight(lr, li, rr, ri) * (1.0 - ALPHA_MEMORY);
            self.alpha_smooth[k] = alpha;
            let weight = alpha * edge_taper(k, self.bin_lo);
            let c_re = sr * weight;
            let c_im = si * weight;
            self.center_re[k] = c_re;
            self.center_im[k] = c_im;
            if k >= 1 && k < half {
                self.center_re[n - k] = c_re;
                self.center_im[n - k] = -c_im;
            }
        }
        fft_transform(
            n,
            &self.reversed,
            &self.cos_table,
            &self.sin_table,
            &mut self.center_re,
            &mut self.center_im,
            true,
        );
        let scale = 1.0f32 / n as f32;
        for m in 0..n {
            self.ola[m] += self.center_re[m] * scale * self.window[m];
        }
        self.mid = mid_sum;
        self.side = side_sum;
    }
}

fn fft_transform(
    n: usize,
    reversed: &[usize],
    cos_table: &[f32],
    sin_table: &[f32],
    re: &mut [f32],
    im: &mut [f32],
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

fn edge_taper(k: usize, bin_lo: usize) -> f32 {
    let from_low = k as i32 - bin_lo as i32;
    if from_low >= EDGE_BINS {
        1.0
    } else {
        (from_low as f32 + 1.0) / (EDGE_BINS as f32 + 1.0)
    }
}

fn center_weight(lr: f32, li: f32, rr: f32, ri: f32) -> f32 {
    let sr = lr + rr;
    let si = li + ri;
    let dr = lr - rr;
    let di = li - ri;
    let sum = sr * sr + si * si;
    if sum <= 1e-20f32 {
        return 0.0;
    }
    let ratio = (dr * dr + di * di) / sum;
    (0.5f32 - 0.5f32 * ratio.sqrt()).clamp(0.0, 0.5)
}

#[no_mangle]
pub extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_centerCreate(
    _env: JNIEnv,
    _class: JClass,
    n: jint,
    rate: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| Box::into_raw(Box::new(CenterDsp::new(n, rate))) as jlong))
        .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_centerDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            drop(Box::from_raw(handle as *mut CenterDsp));
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_centerReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(dsp) = (handle as *mut CenterDsp).as_mut() {
            dsp.reset();
        }
    }));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_RhythmNative_centerAnalyze(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    frame_l: JFloatArray,
    frame_r: JFloatArray,
    ola: JFloatArray,
    out: JDoubleArray,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let dsp = match (handle as *mut CenterDsp).as_mut() {
            Some(d) => d,
            None => return false,
        };
        let n = dsp.n;
        if env.get_array_length(&frame_l).unwrap_or(0) < n as jint
            || env.get_array_length(&frame_r).unwrap_or(0) < n as jint
            || env.get_array_length(&ola).unwrap_or(0) < n as jint
            || env.get_array_length(&out).unwrap_or(0) < 2
        {
            return false;
        }
        if env.get_float_array_region(&frame_l, 0, &mut dsp.frame_l[..n]).is_err()
            || env.get_float_array_region(&frame_r, 0, &mut dsp.frame_r[..n]).is_err()
            || env.get_float_array_region(&ola, 0, &mut dsp.ola[..n]).is_err()
        {
            return false;
        }
        dsp.analyze_loaded();
        if env.set_float_array_region(&ola, 0, &dsp.ola[..n]).is_err() {
            return false;
        }
        let metrics = [dsp.mid as jdouble, dsp.side as jdouble];
        if env.set_double_array_region(&out, 0, &metrics).is_err() {
            return false;
        }
        true
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn center_weight_extremes() {
        assert!((center_weight(1.0, 0.0, 1.0, 0.0) - 0.5).abs() < 1e-6);
        assert_eq!(center_weight(1.0, 0.0, -1.0, 0.0), 0.0);
        assert_eq!(center_weight(0.0, 0.0, 0.0, 0.0), 0.0);
    }

    #[test]
    fn identical_channels_have_center_energy_and_no_side() {
        let n = 2048usize;
        let rate = 48_000i32;
        let mut dsp = CenterDsp::new(n as i32, rate);
        let frame: Vec<f32> = (0..n)
            .map(|i| (2.0 * PI * 440.0 * i as f64 / rate as f64).sin() as f32)
            .collect();
        let mut ola = vec![0.0f32; n];
        dsp.analyze(&frame, &frame, &mut ola);
        assert!(dsp.mid > 0.0);
        assert!(dsp.side < dsp.mid * 1e-5);
        assert!(ola.iter().any(|v| v.abs() > 1e-4));
    }

    #[test]
    fn opposite_channels_have_no_mid_energy() {
        let n = 2048usize;
        let rate = 48_000i32;
        let mut dsp = CenterDsp::new(n as i32, rate);
        let left: Vec<f32> = (0..n)
            .map(|i| (2.0 * PI * 440.0 * i as f64 / rate as f64).sin() as f32)
            .collect();
        let right: Vec<f32> = left.iter().map(|v| -v).collect();
        let mut ola = vec![0.0f32; n];
        dsp.analyze(&left, &right, &mut ola);
        assert!(dsp.mid < 1e-8);
    }
}
