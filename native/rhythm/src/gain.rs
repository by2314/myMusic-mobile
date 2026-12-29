pub struct GainDsp {
    pub sample_rate: i32,
    pub current_gain: f32,
    pub smoothing: f32,
    pub rms_coeff: f32,
    pub agc_up_coeff: f32,
    pub agc_down_coeff: f32,
    pub limiter_decay: f32,
    pub rms_env: f32,
    pub peak_env: f32,
    pub agc_gain: f32,
}

impl GainDsp {
    pub fn new(sample_rate: i32, target_gain: f32) -> Self {
        let mut dsp = Self {
            sample_rate: 0,
            current_gain: target_gain,
            smoothing: 0.0,
            rms_coeff: 0.0,
            agc_up_coeff: 0.0,
            agc_down_coeff: 0.0,
            limiter_decay: 0.0,
            rms_env: INITIAL_RMS,
            peak_env: 0.0,
            agc_gain: 1.0,
        };
        dsp.configure(sample_rate, target_gain);
        dsp
    }

    pub fn configure(&mut self, sample_rate: i32, target_gain: f32) {
        self.sample_rate = sample_rate.max(1);
        self.smoothing = coefficient(self.sample_rate, 0.03);
        self.rms_coeff = coefficient(self.sample_rate, 0.4);
        self.agc_up_coeff = coefficient(self.sample_rate, 0.8);
        self.agc_down_coeff = coefficient(self.sample_rate, 0.25);
        self.limiter_decay = (-1.0_f64 / (self.sample_rate as f64 * 0.08)).exp() as f32;
        self.current_gain = target_gain;
        self.reset_fallback();
    }

    pub fn reset(&mut self, target_gain: f32) {
        self.current_gain = target_gain;
        self.reset_fallback();
    }

    /// 静态增益路径的单样本推进：返回本样本使用的增益（与 process 的平滑顺序一致）。
    pub(crate) fn static_gain_next(&mut self, target_gain: f32) -> f32 {
        self.current_gain += (target_gain - self.current_gain) * self.smoothing;
        self.current_gain
    }

    /// fallback AGC/限幅路径的单样本增益。
    pub(crate) fn fallback_gain(&mut self, sample: f32, player_volume: f32) -> f32 {
        self.next_fallback_gain(sample, player_volume)
    }

    pub(crate) fn reset_fallback(&mut self) {
        self.rms_env = INITIAL_RMS;
        self.peak_env = 0.0;
        self.agc_gain = 1.0;
    }

    #[cfg(test)]
    #[allow(clippy::too_many_arguments)]
    pub fn process(
        &mut self,
        input: &[u8],
        output: &mut [u8],
        target_gain: f32,
        fallback: bool,
        player_volume: f32,
        encoding: i32,
    ) {
        let len = input.len().min(output.len());
        match (encoding, fallback) {
            (PCM_16BIT, true) => {
                for (src, dst) in input[..len].chunks_exact(2).zip(output[..len].chunks_exact_mut(2)) {
                    let sample = i16::from_le_bytes([src[0], src[1]]) as f32 / 32768.0;
                    let gain = self.next_fallback_gain(sample, player_volume);
                    let value = (sample * gain).clamp(-1.0, 1.0);
                    let out = kotlin_round(value * 32767.0).clamp(-32768, 32767) as i16;
                    dst.copy_from_slice(&out.to_le_bytes());
                }
            }
            (PCM_FLOAT, true) => {
                for (src, dst) in input[..len].chunks_exact(4).zip(output[..len].chunks_exact_mut(4)) {
                    let sample = f32::from_le_bytes([src[0], src[1], src[2], src[3]]);
                    let gain = self.next_fallback_gain(sample, player_volume);
                    let out = (sample * gain).clamp(-1.0, 1.0).to_le_bytes();
                    dst.copy_from_slice(&out);
                }
            }
            (PCM_16BIT, false) => {
                for (src, dst) in input[..len].chunks_exact(2).zip(output[..len].chunks_exact_mut(2)) {
                    self.current_gain += (target_gain - self.current_gain) * self.smoothing;
                    let sample = i16::from_le_bytes([src[0], src[1]]) as i32;
                    let out = kotlin_round(sample as f32 * self.current_gain).clamp(-32768, 32767) as i16;
                    dst.copy_from_slice(&out.to_le_bytes());
                }
            }
            (PCM_FLOAT, false) => {
                for (src, dst) in input[..len].chunks_exact(4).zip(output[..len].chunks_exact_mut(4)) {
                    self.current_gain += (target_gain - self.current_gain) * self.smoothing;
                    let sample = f32::from_le_bytes([src[0], src[1], src[2], src[3]]);
                    let out = (sample * self.current_gain).clamp(-1.0, 1.0).to_le_bytes();
                    dst.copy_from_slice(&out);
                }
            }
            _ => {
                output[..len].copy_from_slice(&input[..len]);
            }
        }
    }

    fn next_fallback_gain(&mut self, sample: f32, player_volume: f32) -> f32 {
        self.rms_env = (self.rms_env * self.rms_env * (1.0 - self.rms_coeff)
            + sample * sample * self.rms_coeff)
            .sqrt();
        let desired = (TARGET_RMS / self.rms_env.max(1e-4)).clamp(MIN_AGC, MAX_AGC);
        let coeff = if desired > self.agc_gain { self.agc_up_coeff } else { self.agc_down_coeff };
        self.agc_gain += (desired - self.agc_gain) * coeff;
        let scaled = (sample * self.agc_gain).abs();
        self.peak_env = scaled.max(self.peak_env * self.limiter_decay);
        let limiter = if self.peak_env > LIMIT { LIMIT / self.peak_env } else { 1.0 };
        self.agc_gain * limiter * player_volume
    }
}

fn coefficient(sample_rate: i32, seconds: f64) -> f32 {
    (1.0 - (-1.0 / (sample_rate as f64 * seconds)).exp()) as f32
}

/// Kotlin `Float.roundToInt()` / `Math.round(float)`：四舍五入且 0.5 平局向正无穷取整。
pub(crate) fn kotlin_round(v: f32) -> i32 {
    if v.is_nan() {
        return 0;
    }
    ((v as f64) + 0.5).floor().clamp(i32::MIN as f64, i32::MAX as f64) as i32
}

const INITIAL_RMS: f32 = 0.1;
const TARGET_RMS: f32 = 0.13;
const MIN_AGC: f32 = 0.1;
const MAX_AGC: f32 = 2.0;
const LIMIT: f32 = 0.98;
#[cfg(test)]
const PCM_16BIT: i32 = 2;
#[cfg(test)]
const PCM_FLOAT: i32 = 4;

#[cfg(test)]
mod tests {
    use super::*;

    fn f32_bytes(values: &[f32]) -> Vec<u8> {
        values.iter().flat_map(|v| v.to_le_bytes()).collect()
    }

    fn i16_values(bytes: &[u8]) -> Vec<i16> {
        bytes.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]])).collect()
    }

    #[test]
    fn static_gain_matches_kotlin_rounding_and_clamps() {
        let mut dsp = GainDsp::new(48_000, 0.5);
        let input: Vec<u8> = [1i16, -1, 3, -3, 32767, -32768].into_iter().flat_map(|v| v.to_le_bytes()).collect();
        let mut out = vec![0u8; input.len()];
        dsp.process(&input, &mut out, 0.5, false, 1.0, PCM_16BIT);
        assert_eq!(i16_values(&out), vec![1, 0, 2, -1, 16384, -16384]);

        let mut loud = GainDsp::new(48_000, 8.0);
        loud.smoothing = 1.0;
        let full: Vec<u8> = [32767i16, -32768].into_iter().flat_map(|v| v.to_le_bytes()).collect();
        let mut full_out = vec![0u8; full.len()];
        loud.process(&full, &mut full_out, 8.0, false, 1.0, PCM_16BIT);
        assert_eq!(i16_values(&full_out), vec![32767, -32768]);

        let mut float_dsp = GainDsp::new(48_000, 4.0);
        float_dsp.smoothing = 1.0;
        let mut f_out = vec![0u8; 16];
        float_dsp.process(&f32_bytes(&[0.5, -0.5, 1.0, -1.0]), &mut f_out, 4.0, false, 1.0, PCM_FLOAT);
        let floats: Vec<f32> = f_out.chunks_exact(4).map(|c| f32::from_le_bytes(c.try_into().unwrap())).collect();
        assert_eq!(floats, vec![1.0, -1.0, 1.0, -1.0]);
    }

    #[test]
    fn fallback_limits_full_scale_and_converges_agc() {
        let mut dsp = GainDsp::new(48_000, 1.0);
        let loud: Vec<u8> = [32767i16; 4096].into_iter().flat_map(|v| v.to_le_bytes()).collect();
        let mut out = vec![0u8; loud.len()];
        dsp.process(&loud, &mut out, 1.0, true, 1.0, PCM_16BIT);
        let values = i16_values(&out);
        assert!(values.iter().all(|v| v.abs() <= 32112));
        assert!(dsp.agc_gain < 1.0);

        let quiet: Vec<u8> = [300i16; 96000].into_iter().flat_map(|v| v.to_le_bytes()).collect();
        let mut quiet_out = vec![0u8; quiet.len()];
        let mut quiet_dsp = GainDsp::new(48_000, 1.0);
        quiet_dsp.process(&quiet, &mut quiet_out, 1.0, true, 1.0, PCM_16BIT);
        assert!(quiet_dsp.agc_gain > 1.2, "AGC should boost quiet material, got {}", quiet_dsp.agc_gain);
        let quiet_max = i16_values(&quiet_out).into_iter().map(|v| v.abs()).max().unwrap();
        assert!(quiet_max <= 32112, "quiet output clipped: {quiet_max}");
        dsp.process(&loud, &mut out, 1.0, true, 0.5, PCM_16BIT);
        assert!(i16_values(&out).iter().all(|v| v.abs() <= 16056));
    }

    #[test]
    fn reset_fallback_restores_envelopes_and_coefficients_match_kotlin() {
        let mut dsp = GainDsp::new(44_100, 1.0);
        dsp.agc_gain = 1.8;
        dsp.peak_env = 0.7;
        dsp.rms_env = 0.03;
        dsp.reset(1.25);
        assert_eq!(dsp.rms_env, INITIAL_RMS);
        assert_eq!(dsp.peak_env, 0.0);
        assert_eq!(dsp.agc_gain, 1.0);
        assert_eq!(dsp.current_gain, 1.25);
        assert_eq!(dsp.smoothing, (1.0 - (-1.0_f64 / (44_100.0 * 0.03)).exp()) as f32);
        assert_eq!(dsp.rms_coeff, (1.0 - (-1.0_f64 / (44_100.0 * 0.4)).exp()) as f32);
        assert_eq!(dsp.agc_up_coeff, (1.0 - (-1.0_f64 / (44_100.0 * 0.8)).exp()) as f32);
        assert_eq!(dsp.agc_down_coeff, (1.0 - (-1.0_f64 / (44_100.0 * 0.25)).exp()) as f32);
        assert_eq!(dsp.limiter_decay, (-1.0_f64 / (44_100.0 * 0.08)).exp() as f32);
    }
}
