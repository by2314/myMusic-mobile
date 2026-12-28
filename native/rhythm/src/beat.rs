use jni::objects::{JClass, JDoubleArray, JFloatArray, JLongArray};
use jni::sys::{jdouble, jfloat, jint, jlong};
use jni::JNIEnv;

const HISTORY_S: f64 = 8.0;
const PHASE_S: f64 = 4.0;
const MIN_BPM: f64 = 60.0;
const MAX_BPM: f64 = 180.0;
const BPM_STEP: f64 = 0.25;
const ESTIMATE_EVERY: i32 = 8;
const TEMPO_AFTER_S: f64 = 4.0;
const RELOCK_AFTER_S: f64 = 1.5;
const RECENT_S: f64 = 4.0;
const QUIET_ONSET: f64 = 0.15;
const YOUNG_S: f64 = 6.0;
const PHASE_STEPS: usize = 48;
const PHASE_PULL: f64 = 0.35;
const COUNT_MARGIN_S: f64 = 0.12;
const STRENGTH_KEPT: usize = 64;
const NOT_COUNTED: i64 = i64::MIN;
const COVERED: f64 = 0.12;
const COVERAGE_FLOOR: f64 = 0.4;
const COVERAGE_SPAN: f64 = 0.3;
const PRIOR_BPM: f64 = 100.0;
const PRIOR_WIDTH: f64 = 0.7;
const MID_WEIGHT: f64 = 0.3;
const BASELINE_RATE: f64 = 0.06;
const ONSET_DETECT_LAG_S: f64 = 0.03;
const GAUSS: [f64; 7] = [0.04, 0.11, 0.21, 0.28, 0.21, 0.11, 0.04];

fn history_size(fps: f64) -> usize {
    ((fps * HISTORY_S).ceil() as usize).max(16)
}

fn parabolic_offset(a: f64, b: f64, c: f64) -> f64 {
    let curvature = a - 2.0 * b + c;
    if curvature < 0.0 { (0.5 * (a - c) / curvature).clamp(-0.5, 0.5) } else { 0.0 }
}

fn smooth01(x: f64) -> f32 {
    let t = x.clamp(0.0, 1.0);
    (t * t * (3.0 - 2.0 * t)) as f32
}

pub struct BeatTracker {
    fps: f64,
    size: usize,
    onset: Vec<f32>,
    bass: Vec<f32>,
    smoothed: Vec<f32>,
    smoothed_count: usize,
    written: i32,
    last_pts: f64,
    baseline: f64,
    since: i32,
    hint_bpm: f64,
    hint_conf: f32,
    period: f64,
    t0: f64,
    k0: i64,
    conf: f32,
    raw_conf: f32,
    tempo_conf: f32,
    phase_conf: f32,
    adopted_at: f64,
    fresh: bool,
    candidate: f64,
    candidate_hits: i32,
    accent: [f64; 4],
    downbeat: i32,
    downbeat_clear: bool,
    counted: i64,
    strength_index: Vec<i64>,
    strength_value: Vec<f32>,
    peak_strength: f64,
    pub revision: i32,
    scores: Vec<f64>,
    comb: [f64; PHASE_STEPS],
}

impl BeatTracker {
    pub fn new(fps: f64) -> Self {
        let size = history_size(fps);
        Self {
            fps,
            size,
            onset: vec![0.0; size],
            bass: vec![0.0; size],
            smoothed: vec![0.0; size],
            smoothed_count: 0,
            written: 0,
            last_pts: f64::NAN,
            baseline: 0.0,
            since: 0,
            hint_bpm: 0.0,
            hint_conf: 0.0,
            period: 0.0,
            t0: 0.0,
            k0: 0,
            conf: 0.0,
            raw_conf: 0.0,
            tempo_conf: 0.0,
            phase_conf: 0.0,
            adopted_at: f64::NEG_INFINITY,
            fresh: false,
            candidate: 0.0,
            candidate_hits: 0,
            accent: [0.0; 4],
            downbeat: 0,
            downbeat_clear: false,
            counted: NOT_COUNTED,
            strength_index: Vec::with_capacity(STRENGTH_KEPT),
            strength_value: Vec::with_capacity(STRENGTH_KEPT),
            peak_strength: 1.0,
            revision: 0,
            scores: vec![0.0; ((MAX_BPM - MIN_BPM) / BPM_STEP) as usize + 1],
            comb: [0.0; PHASE_STEPS],
        }
    }

    pub fn configure(&mut self, fps: f64) {
        if fps == self.fps || !(fps > 0.0) {
            return;
        }
        self.fps = fps;
        self.size = history_size(fps);
        self.onset = vec![0.0; self.size];
        self.bass = vec![0.0; self.size];
        self.smoothed = vec![0.0; self.size];
        self.reset(false);
    }

    pub fn reset(&mut self, keep_tempo: bool) {
        if keep_tempo && self.period > 0.0 {
            self.hint_bpm = 60.0 / self.period;
            self.hint_conf = self.conf;
        } else {
            self.hint_bpm = 0.0;
            self.hint_conf = 0.0;
        }
        self.onset.fill(0.0);
        self.bass.fill(0.0);
        self.written = 0;
        self.last_pts = f64::NAN;
        self.baseline = 0.0;
        self.since = 0;
        self.period = 0.0;
        self.t0 = 0.0;
        self.k0 = 0;
        self.conf = 0.0;
        self.raw_conf = 0.0;
        self.candidate = 0.0;
        self.candidate_hits = 0;
        self.accent = [0.0; 4];
        self.downbeat = 0;
        self.downbeat_clear = false;
        self.counted = NOT_COUNTED;
        self.strength_index.clear();
        self.strength_value.clear();
        self.peak_strength = 1.0;
        self.revision += 1;
    }

    pub fn push(&mut self, pts_s: f64, flux_bass: f32, flux_mid: f32) {
        if !self.last_pts.is_nan() && (pts_s < self.last_pts - 0.001 || pts_s > self.last_pts + 2.0) {
            self.reset(true);
        }
        if !self.last_pts.is_nan() {
            let gap = ((pts_s - self.last_pts) * self.fps).round() as i32 - 1;
            let pad = gap.min(self.size as i32).max(0);
            for _ in 0..pad {
                self.write(0.0, 0.0);
            }
        }
        let raw = flux_bass as f64 + MID_WEIGHT * flux_mid as f64;
        self.baseline += (raw - self.baseline) * BASELINE_RATE;
        self.write((raw - self.baseline).max(0.0) as f32, flux_bass);
        self.last_pts = pts_s;
        self.since += 1;
        if self.since >= ESTIMATE_EVERY {
            if (self.written as f64) >= self.fps * TEMPO_AFTER_S {
                self.since = 0;
                self.estimate();
            } else if self.hint_bpm > 0.0 && (self.written as f64) >= self.fps * RELOCK_AFTER_S {
                self.since = 0;
                self.relock();
            }
        }
    }

    pub fn snapshot(&self, out: &mut [f64; 6]) {
        out[0] = self.period;
        out[1] = self.t0;
        out[2] = self.k0 as f64;
        out[3] = self.conf as f64;
        out[4] = self.downbeat as f64;
        out[5] = if self.downbeat_clear { 1.0 } else { 0.0 };
    }

    pub fn strengths(&self) -> (&[i64], &[f32]) {
        (&self.strength_index, &self.strength_value)
    }

    fn write(&mut self, o: f32, b: f32) {
        let idx = (self.written as usize) % self.size;
        self.onset[idx] = o;
        self.bass[idx] = b;
        self.written += 1;
    }

    fn value_at(&self, values: &[f32], k: i32) -> f64 {
        let lo = self.written - (self.written.min(self.size as i32));
        if k < lo || k >= self.written { 0.0 } else { values[(k as usize) % self.size] as f64 }
    }

    fn value(&self, x: f64, values: &[f32]) -> f64 {
        let i = x.floor() as i32;
        let f = x - i as f64;
        self.value_at(values, i) * (1.0 - f) + self.value_at(values, i + 1) * f
    }

    fn smooth_value(&self, x: f64) -> f64 {
        self.value(x, &self.onset)
            + 0.5 * (self.value(x - 1.0, &self.onset) + self.value(x + 1.0, &self.onset))
    }

    fn pts_of(&self, x: f64) -> f64 {
        self.last_pts - (self.written as f64 - 1.0 - x) / self.fps
    }

    fn frame_of(&self, t: f64) -> f64 {
        self.written as f64 - 1.0 - (self.last_pts - t) * self.fps
    }

    fn smooth_history(&mut self) {
        let m = (self.written as usize).min(self.size);
        let first = self.written - m as i32;
        for i in 0..m {
            let mut sum = 0.0;
            for d in -3..=3 {
                let k = first + i as i32 + d;
                if k >= first && k < self.written {
                    sum += GAUSS[(d + 3) as usize] * self.onset[(k as usize) % self.size] as f64;
                }
            }
            self.smoothed[i] = sum as f32;
        }
        self.smoothed_count = m;
    }

    fn history(&self, x: f64) -> f64 {
        let i = x.floor() as i32;
        let f = x - i as f64;
        let at = |k: i32| -> f64 {
            if k < 0 || k >= self.smoothed_count as i32 { 0.0 } else { self.smoothed[k as usize] as f64 }
        };
        at(i) * (1.0 - f) + at(i + 1) * f
    }

    fn rho(&self, lag_s: f64) -> f64 {
        let p = lag_s * self.fps;
        let m = self.smoothed_count as f64;
        if m <= 0.0 { return 0.0; }
        let mean = self.smoothed[..self.smoothed_count].iter().map(|v| *v as f64).sum::<f64>() / m;
        let variance = self.smoothed[..self.smoothed_count]
            .iter()
            .map(|v| { let d = *v as f64 - mean; d * d })
            .sum::<f64>();
        if variance < 1e-12 || p >= m - 1.0 { return 0.0; }
        let mut c = 0.0;
        let mut n = 0.0;
        for k in (p.ceil() as i32)..self.smoothed_count as i32 {
            c += (self.smoothed[k as usize] as f64 - mean) * (self.history(k as f64 - p) - mean);
            n += 1.0;
        }
        c / n / (variance / m)
    }

    fn score(&self, bpm: f64, energy: f64) -> f64 {
        let p = 60.0 / bpm * self.fps;
        let mut s = 0.0;
        for k in ((2.0 * p).ceil() as i32)..self.smoothed_count as i32 {
            let a = self.smoothed[k as usize] as f64;
            if a > 0.0 {
                s += a * (self.history(k as f64 - p) + 0.5 * self.history(k as f64 - 2.0 * p));
            }
        }
        let octaves = (bpm / PRIOR_BPM).ln() / 2.0_f64.ln() / PRIOR_WIDTH;
        s / energy * (-0.5 * octaves * octaves).exp()
    }

    fn estimate(&mut self) {
        self.smooth_history();
        let m = self.smoothed_count;
        let mut energy = 0.0;
        let mut recent = 0.0;
        let recent_from = m as i32 - (RECENT_S * self.fps) as i32;
        for k in 0..m {
            let a = self.smoothed[k] as f64;
            energy += a * a;
            if (k as i32) >= recent_from { recent += a; }
        }
        self.revision += 1;
        if energy < 1e-6 || recent / (RECENT_S * self.fps) < QUIET_ONSET {
            self.raw_conf = 0.0;
            self.update_conf();
            return;
        }
        let mut best = 0usize;
        for i in 0..self.scores.len() {
            self.scores[i] = self.score(MIN_BPM + i as f64 * BPM_STEP, energy);
            if self.scores[i] > self.scores[best] { best = i; }
        }
        let y1 = self.scores[best];
        let y0 = if best > 0 { self.scores[best - 1] } else { y1 };
        let y2 = self.scores.get(best + 1).copied().unwrap_or(y1);
        let best_bpm = MIN_BPM + (best as f64 + parabolic_offset(y0, y1, y2)) * BPM_STEP;
        let current_bpm = if self.period > 0.0 { 60.0 / self.period } else { 0.0 };
        let young = self.last_pts - self.adopted_at < YOUNG_S;
        let margin = if young { 1.04 } else { 1.12 };
        let need = if young { 2 } else { 3 };
        if current_bpm == 0.0 {
            self.adopt(best_bpm);
        } else if (best_bpm / current_bpm - 1.0).abs() < 0.03 {
            self.period += (60.0 / best_bpm - self.period) * 0.15;
        } else {
            let current = self.score(current_bpm, energy);
            let better = y1 > current * margin;
            let same_candidate = (best_bpm / (if self.candidate > 0.0 { self.candidate } else { best_bpm }) - 1.0).abs() < 0.03;
            self.candidate_hits = if better && same_candidate { self.candidate_hits + 1 } else if better { 1 } else { 0 };
            self.candidate = best_bpm;
            if self.candidate_hits >= need {
                self.adopt(best_bpm);
                self.candidate_hits = 0;
            }
        }
        let bar = if 4.0 * self.period * self.fps <= m as f64 - RECENT_S * self.fps { self.rho(4.0 * self.period) } else { 0.0 };
        let r = self.rho(self.period).max(self.rho(2.0 * self.period)).max(bar);
        self.tempo_conf = smooth01((r - 0.22) / (0.42 - 0.22));
        self.update_phase();
        self.update_conf();
        self.count_beats();
    }

    fn relock(&mut self) {
        if self.period == 0.0 { self.adopt(self.hint_bpm); }
        self.smooth_history();
        self.update_phase();
        self.raw_conf = self.hint_conf * self.phase_conf;
        self.conf = self.raw_conf;
        self.count_beats();
        self.revision += 1;
    }

    fn adopt(&mut self, bpm: f64) {
        self.period = 60.0 / bpm;
        self.t0 = 0.0;
        self.k0 = 0;
        self.adopted_at = self.last_pts;
        self.accent = [0.0; 4];
        self.counted = NOT_COUNTED;
        self.strength_index.clear();
        self.strength_value.clear();
        self.fresh = true;
    }

    fn update_phase(&mut self) {
        let p = self.period * self.fps;
        let last = self.written as f64 - 1.0;
        let beats = (PHASE_S * self.fps / p).floor() as i32;
        let mut best_j = 0usize;
        self.comb = [0.0; PHASE_STEPS];
        for j in 0..PHASE_STEPS {
            let phase = j as f64 / PHASE_STEPS as f64 * p;
            let mut c = 0.0;
            let mut w = 1.0;
            for k in 0..=beats {
                c += w * self.smooth_value(last - phase - k as f64 * p);
                w *= 0.88;
            }
            self.comb[j] = c;
            if c > self.comb[best_j] { best_j = j; }
        }
        let mean = self.comb.iter().sum::<f64>() / PHASE_STEPS as f64;
        self.phase_conf = smooth01(((self.comb[best_j] - mean) / self.comb[best_j].max(1e-9) - 0.3) / 0.3);
        self.phase_conf *= self.coverage(last - best_j as f64 / PHASE_STEPS as f64 * p, p);
        self.raw_conf = self.tempo_conf * self.phase_conf;
        let off = parabolic_offset(
            self.comb[(best_j + PHASE_STEPS - 1) % PHASE_STEPS],
            self.comb[best_j],
            self.comb[(best_j + 1) % PHASE_STEPS],
        );
        let measured = self.pts_of(last - (best_j as f64 + off) / PHASE_STEPS as f64 * p) - ONSET_DETECT_LAG_S;
        if self.fresh {
            self.t0 = measured;
            self.k0 = 0;
            self.fresh = false;
            return;
        }
        let k = ((measured - self.t0) / self.period).round() as i64;
        let predicted = self.t0 + k as f64 * self.period;
        self.t0 = predicted + (measured - predicted) * PHASE_PULL;
        self.k0 += k;
    }

    fn coverage(&self, newest: f64, p: f64) -> f32 {
        let oldest = (self.written - (self.written.min(self.size as i32))) as f64;
        let mut hits = [0.0f64; 64];
        let mut top: f64 = 0.0;
        let mut positions = 0usize;
        let mut x = newest;
        while x >= oldest + 1.0 && positions < hits.len() {
            let hit = self.smooth_value(x).max(self.smooth_value(x - 1.0).max(self.smooth_value(x + 1.0)));
            hits[positions] = hit;
            positions += 1;
            top = top.max(hit);
            x -= p;
        }
        if positions < 3 { return 1.0; }
        let covered = hits[..positions].iter().filter(|h| **h >= COVERED * top).count();
        smooth01((covered as f64 / positions as f64 - COVERAGE_FLOOR) / COVERAGE_SPAN)
    }

    fn update_conf(&mut self) {
        self.conf += (self.raw_conf - self.conf) * 0.25;
    }

    fn count_beats(&mut self) {
        if self.period == 0.0 { return; }
        let safe = self.last_pts - COUNT_MARGIN_S;
        let k_to = ((safe - self.t0) / self.period).floor() as i64;
        let mut k_from = if self.counted == NOT_COUNTED { k_to - (3.0 / self.period).floor() as i64 } else { self.counted - self.k0 + 1 };
        k_from = k_from.max(k_to - STRENGTH_KEPT as i64);
        for k in k_from..=k_to {
            let x = self.frame_of(self.t0 + k as f64 * self.period + ONSET_DETECT_LAG_S);
            let mut s = 0.0f64;
            for d in -2..=2 { s = s.max(self.value(x + d as f64, &self.bass)); }
            let index = self.k0 + k;
            let position = index.rem_euclid(4) as usize;
            for i in 0..4 { if i != position { self.accent[i] *= 0.97; } }
            self.accent[position] = self.accent[position] * 0.85 + s;
            self.peak_strength = s.max(self.peak_strength * 0.995);
            if self.strength_index.len() == STRENGTH_KEPT {
                self.strength_index.remove(0);
                self.strength_value.remove(0);
            }
            self.strength_index.push(index);
            self.strength_value.push((s / self.peak_strength) as f32);
            self.counted = index;
        }
        let mut best = 0usize;
        let mut sum = 0.0;
        for i in 0..4 {
            sum += self.accent[i];
            if self.accent[i] > self.accent[best] { best = i; }
        }
        self.downbeat_clear = self.accent[best] > sum / 4.0 * 1.25;
        self.downbeat = best as i32;
    }
}

#[no_mangle]
pub extern "system" fn Java_com_github_mytv_music_playback_BeatNative_create(
    _env: JNIEnv, _class: JClass, fps: jdouble,
) -> jlong {
    Box::into_raw(Box::new(BeatTracker::new(fps))) as jlong
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_BeatNative_destroy(
    _env: JNIEnv, _class: JClass, handle: jlong,
) {
    if handle != 0 { drop(Box::from_raw(handle as *mut BeatTracker)); }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_BeatNative_configure(
    _env: JNIEnv, _class: JClass, handle: jlong, fps: jdouble,
) {
    if let Some(t) = (handle as *mut BeatTracker).as_mut() { t.configure(fps); }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_BeatNative_reset(
    _env: JNIEnv, _class: JClass, handle: jlong, keep_tempo: jni::sys::jboolean,
) {
    if let Some(t) = (handle as *mut BeatTracker).as_mut() { t.reset(keep_tempo != 0); }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_BeatNative_push(
    _env: JNIEnv, _class: JClass, handle: jlong, pts: jdouble, flux_bass: jfloat, flux_mid: jfloat,
) {
    if let Some(t) = (handle as *mut BeatTracker).as_mut() { t.push(pts, flux_bass, flux_mid); }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_BeatNative_revision(
    _env: JNIEnv, _class: JClass, handle: jlong,
) -> jint {
    (handle as *const BeatTracker).as_ref().map_or(0, |t| t.revision)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_github_mytv_music_playback_BeatNative_snapshot(
    env: JNIEnv, _class: JClass, handle: jlong,
    out: JDoubleArray, s_idx: JLongArray, s_val: JFloatArray,
) -> jint {
    let Some(t) = (handle as *const BeatTracker).as_ref() else { return -1; };
    let mut o = [0.0f64; 6];
    t.snapshot(&mut o);
    let n = t.strength_index.len().min(STRENGTH_KEPT);
    if env.set_double_array_region(&out, 0, &o).is_err() { return -1; }
    if env.set_long_array_region(&s_idx, 0, &t.strength_index[..n]).is_err() { return -1; }
    if env.set_float_array_region(&s_val, 0, &t.strength_value[..n]).is_err() { return -1; }
    n as jint
}
