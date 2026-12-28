// AGC and spectral-flux onset detection adapted from ijoji42/YesPlayMusic (MIT).
// Upstream: https://github.com/ijoji42/YesPlayMusic
// Core DSP pipeline is implemented in Rust (native/rhythm) and called through JNI.
package com.github.mytv.music.playback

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
    external fun chroma(handle: Long, out: DoubleArray): Boolean
    external fun sinkCreate(): Long
    external fun sinkDestroy(handle: Long)
    external fun sinkPush(
        handle: Long,
        input: java.nio.ByteBuffer,
        encoding: Int,
        channels: Int,
        hop: Int,
        generation: Int,
        windowsOut: FloatArray,
        offsetsOut: IntArray,
    ): Int
    external fun gainCreate(sampleRate: Int, targetGain: Float): Long
    external fun gainDestroy(handle: Long)
    external fun gainConfigure(handle: Long, sampleRate: Int, targetGain: Float)
    external fun gainReset(handle: Long, targetGain: Float)
    external fun gainProcess(
        handle: Long,
        input: java.nio.ByteBuffer,
        output: java.nio.ByteBuffer,
        targetGain: Float,
        fallback: Boolean,
        playerVolume: Float,
        encoding: Int,
    ): Boolean
    external fun automixCreate(sampleRate: Int, channels: Int): Long
    external fun automixDestroy(handle: Long)
    external fun automixConfigure(handle: Long, sampleRate: Int, channels: Int)
    external fun automixPushBuffer(handle: Long, buffer: java.nio.ByteBuffer, encoding: Int): Int
    external fun automixDurationMs(handle: Long): Long
    external fun automixFinish(
        handle: Long,
        meta: DoubleArray,
        beatOut: DoubleArray,
        strengthIdx: LongArray,
        strengthVal: FloatArray,
        sectionStarts: LongArray,
        sectionEnergies: FloatArray,
    ): Int
    external fun pipelineCreate(sampleRate: Int, channels: Int, targetGain: Float): Long
    external fun pipelineDestroy(handle: Long)
    external fun pipelineConfigure(handle: Long, sampleRate: Int, channels: Int, targetGain: Float)
    external fun pipelineResetGain(handle: Long, targetGain: Float)
    external fun pipelineReset(handle: Long, targetGain: Float)
    external fun pipelineProcess(
        handle: Long,
        input: java.nio.ByteBuffer,
        output: java.nio.ByteBuffer,
        targetGain: Float,
        fallback: Boolean,
        playerVolume: Float,
        encoding: Int,
        lowPassHz: Float,
        highPassHz: Float,
        echoMix: Float,
    ): Boolean
    external fun centerCreate(n: Int, rate: Int): Long
    external fun centerDestroy(handle: Long)
    external fun centerReset(handle: Long)
    external fun centerAnalyze(
        handle: Long,
        frameL: FloatArray,
        frameR: FloatArray,
        ola: FloatArray,
        out: DoubleArray,
    ): Boolean
    external fun yinCreate(sampleRate: Int, window: Int, threshold: Double): Long
    external fun yinDestroy(handle: Long)
    external fun yinAnalyze(handle: Long, samples: FloatArray, offset: Int, minRms: Float): Int
    external fun yinAnalyzeCandidates(
        handle: Long,
        samples: FloatArray,
        offset: Int,
        minRms: Float,
        out: FloatArray,
    ): Int
    external fun yinRms(handle: Long): Float
    external fun yinCandidateHz(handle: Long, index: Int): Float
    external fun yinCandidateValue(handle: Long, index: Int): Float
    external fun yinPeriodicityNear(handle: Long, midi: Float, cents: Float): Float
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
        kickCount: Int = 0,
        ptsUs: Long = 0L,
    ): RhythmFrame {
        require(samples.size == RHYTHM_FFT_SIZE) { "Expected exactly $RHYTHM_FFT_SIZE PCM samples" }
        require(sampleRateHz > 0) { "sampleRateHz must be positive" }
        check(RhythmNative.analyze(handle, samples, sampleRateHz, dtMs, out)) { "Rust rhythm analysis failed" }
        lastRawEnergy = out[11]
        val kick = out[7] != 0f
        return RhythmFrame(
            energy = out[0],
            bass = out[1],
            mid = out[2],
            treble = out[3],
            pulse = out[4],
            beat = out[5] != 0f,
            loudness = out[6],
            kick = kick,
            kickCount = if (kick) kickCount + 1 else kickCount,
            ptsUs = ptsUs,
            fluxBass = out[8],
            fluxMid = out[9],
            bands = out.copyOfRange(12, NATIVE_OUT_SIZE),
            peakHz = out[10],
        )
    }

    /** 累计色度能量（12 个半音），复用 analyze 那一趟 FFT；给 Automix 调性估计用。 */
    fun readChroma(out: DoubleArray): Boolean = RhythmNative.chroma(handle, out)

    @Suppress("DEPRECATION")
    protected fun finalize() {
        RhythmNative.destroy(handle)
    }
}
