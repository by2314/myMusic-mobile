// AGC and spectral-flux onset detection adapted from ijoji42/YesPlayMusic (MIT).
// Upstream: https://github.com/ijoji42/YesPlayMusic
// Core DSP pipeline is implemented in Rust (native/rhythm) and called through JNI.
package com.github.mytv.music.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sqrt

const val RHYTHM_FFT_SIZE = 2048

const val RHYTHM_BAND_COUNT = 48

private const val NATIVE_OUT_SIZE = 12 + RHYTHM_BAND_COUNT

object RhythmNative {
    init {
        System.loadLibrary("rhythm_core")
    }

    external fun create(): Long
    external fun destroy(handle: Long)
    external fun reset(handle: Long)
    external fun analyze(handle: Long, samples: FloatArray, sampleRateHz: Int, dtMs: Float, out: FloatArray): Boolean
}

data class RhythmFrame(
    val energy: Float = 0f,
    val bass: Float = 0f,
    val mid: Float = 0f,
    val treble: Float = 0f,
    val pulse: Float = 0f,
    val beat: Boolean = false,
    /** 整个分析窗口的 RMS 响度，-42 dBFS → 0、-8 dBFS → 1；逐帧原始值，平滑交给界面。 */
    val loudness: Float = 0f,
    /** 只看 0–690 Hz 的起拍：镲片和人声咬字不算鼓点。只表示这一帧分析出了鼓点，界面按 [kickCount] 判断。 */
    val kick: Boolean = false,
    /**
     * 到这一帧为止发布过的鼓点数，只增不减，由 [RhythmAnalyzer] 填写。StateFlow 会合并来不及收的帧，
     * 主线程卡顿超过一个分析帧时单帧的 [kick] 会丢；按序号前进判断就不会漏。重置和切代时保持不变。
     */
    val kickCount: Int = 0,
    /**
     * 分析窗口末尾那个样本的媒体时刻（微秒，渲染器时间轴，和 [PlaybackClock] 同一条轴），由 [RhythmAnalyzer] 填写。
     * 界面等耳朵听到这个位置才用这一帧；分析比耳朵早一个 AudioTrack 缓冲（约半秒）。
     */
    val ptsUs: Long = 0L,
    /** 0–690 Hz 的谱通量（只算变强的部分），按频点数平均；给节拍跟踪用。 */
    val fluxBass: Float = 0f,
    /** 690–4000 Hz 的谱通量，按频点数平均：军鼓、拍手那一路。中频频点比低频多得多，不平均的话拍手会比底鼓还“响”。 */
    val fluxMid: Float = 0f,
    /**
     * 48 段频谱柱，0..1：第 i 段取 (i/47)² × 16 kHz 处那个频点的电平（−100..−30 dB 线性映射），
     * 和 Folia spectrum-visualizer 的平方映射一致。给全屏歌词的频谱图层和歌词动画用；没分析时为空。
     */
    val bands: FloatArray = EMPTY_BANDS,
    /** 电平最高的频点对应的频率（Hz），频谱图层的读数用；静音时为 0。 */
    val peakHz: Float = 0f,
)

private val EMPTY_BANDS = FloatArray(0)

class RhythmAnalysis {
    private val handle = RhythmNative.create()
    private val out = FloatArray(NATIVE_OUT_SIZE)

    /** Raw all-band level, retained for diagnostics. */
    internal var lastRawEnergy = 0f
        private set

    fun reset() {
        RhythmNative.reset(handle)
        lastRawEnergy = 0f
    }

    fun analyzePcm(
        samples: FloatArray,
        sampleRateHz: Int,
        dtMs: Float = 1000f / 30f,
    ): RhythmFrame {
        require(samples.size == RHYTHM_FFT_SIZE) { "Expected exactly $RHYTHM_FFT_SIZE PCM samples" }
        require(sampleRateHz > 0) { "sampleRateHz must be positive" }
        check(RhythmNative.analyze(handle, samples, sampleRateHz, dtMs, out)) { "Rust rhythm analysis failed" }
        lastRawEnergy = out[11]
        return RhythmFrame(
            energy = out[0],
            bass = out[1],
            mid = out[2],
            treble = out[3],
            pulse = out[4],
            beat = out[5] != 0f,
            loudness = out[6],
            kick = out[7] != 0f,
            fluxBass = out[8],
            fluxMid = out[9],
            bands = out.copyOfRange(12, NATIVE_OUT_SIZE),
            peakHz = out[10],
        )
    }

    @Suppress("DEPRECATION")
    protected fun finalize() {
        RhythmNative.destroy(handle)
    }
}

/** 窗口 RMS（时域、未加窗）换算成 0..1 的响度。 */
internal fun rhythmLoudness(rms: Float): Float {
    val db = 20f * log10(rms.coerceAtLeast(1e-6f))
    return ((db - -42f) / (-8f - -42f)).coerceIn(0f, 1f)
}

/** In-place radix-2 FFT; retained for offline automix analysis. */
internal class RealFft(private val size: Int = RHYTHM_FFT_SIZE) {
    private val reversed: IntArray
    private val cosTable = FloatArray(size / 2) { i -> cos(-2.0 * PI * i / size).toFloat() }
    private val sinTable = FloatArray(size / 2) { i -> kotlin.math.sin(-2.0 * PI * i / size).toFloat() }

    init {
        require(size >= 2 && (size and (size - 1)) == 0) { "FFT size must be a power of two" }
        reversed = IntArray(size)
        var value = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while ((value and bit) != 0) {
                value = value xor bit
                bit = bit shr 1
            }
            value = value xor bit
            reversed[i] = value
        }
    }

    fun transform(real: FloatArray, imag: FloatArray) {
        require(real.size == size && imag.size == size) { "Input arrays must match FFT size" }

        for (i in 0 until size) {
            val j = reversed[i]
            if (j > i) {
                real[i] = real[j].also { real[j] = real[i] }
                imag[i] = imag[j].also { imag[j] = imag[i] }
            }
        }

        var length = 2
        while (length <= size) {
            val half = length / 2
            val tableStep = size / length
            var base = 0
            while (base < size) {
                for (j in 0 until half) {
                    val even = base + j
                    val odd = even + half
                    val tableIndex = j * tableStep
                    val wr = cosTable[tableIndex]
                    val wi = sinTable[tableIndex]
                    val oddReal = real[odd]
                    val oddImag = imag[odd]
                    val productReal = oddReal * wr - oddImag * wi
                    val productImag = oddReal * wi + oddImag * wr
                    val evenReal = real[even]
                    val evenImag = imag[even]
                    real[even] = evenReal + productReal
                    imag[even] = evenImag + productImag
                    real[odd] = evenReal - productReal
                    imag[odd] = evenImag - productImag
                }
                base += length
            }
            length = length shl 1
        }
    }
}
