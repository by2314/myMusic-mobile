package com.github.mytv.music.playback.karaoke

import com.github.mytv.music.playback.RhythmNative
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 实时消人声的人声估计：短时傅里叶变换（sqrt-sine 窗、50% 重叠），逐频点用软掩码估左右声道共有的中置成分。
 * 伴唱处理器逐帧调 [analyze]，录音合成时用 [extract] 整首离线跑。
 *
 * 掩码照 Center Cut 的思路（只取公式，没用它的代码）：每个频点
 * α = 0.5 − 0.5·√(|L − R|² / |L + R|²)，夹在 0..0.5，中置 = (L + R)·α。完全居中时 α = 0.5（中置就是原声），
 * 只在一边或左右反相时 α = 0。[LOW_HZ] 以下不取（低音和底鼓留在伴奏里），往上一直取到 Nyquist；
 * 掩码随时间轻微平滑（[ALPHA_MEMORY]），不做开关式的门限。
 *
 * 帧长 [n]（48kHz 及以下 2048，更高 4096），跳步 n/2。同一实例只给一个线程用。
 */
internal class CenterExtractor(val n: Int, rate: Int) {
    val hop = n / 2

    /** sqrt-sine：分析、合成各乘一次，50% 重叠相加正好还原。 */
    val window = FloatArray(n) { sin(PI * (it + 0.5) / n).toFloat() }
    private val handle = RhythmNative.centerCreate(n, rate).also { check(it != 0L) { "Rust center extractor init failed" } }
    private val metrics = DoubleArray(2)

    /** 上一帧 120Hz–8kHz 里的中、侧能量：判断单声道用（和掩码的范围无关）。 */
    var mid = 0.0
        private set
    var side = 0.0
        private set

    fun reset() {
        RhythmNative.centerReset(handle)
    }

    /** 一帧（[n] 个未加窗的样本）估中置成分，合成后叠进 [ola]（已乘合成窗）。 */
    fun analyze(frameL: FloatArray, frameR: FloatArray, ola: FloatArray) {
        check(RhythmNative.centerAnalyze(handle, frameL, frameR, ola, metrics)) {
            "Rust center extraction failed"
        }
        mid = metrics[0]
        side = metrics[1]
    }

    /**
     * 离线：整段立体声估出单声道人声，长度和输入一样（前后各补半帧零，对齐不偏移）。
     * [read] 读第 start 帧起 count 帧（越界补零），[write] 按顺序收输出。
     */
    fun extract(
        frames: Long,
        read: (start: Long, count: Int, left: FloatArray, right: FloatArray) -> Unit,
        write: (FloatArray, Int) -> Unit,
        cancelled: () -> Boolean = { false },
    ): Boolean {
        val frameL = FloatArray(n)
        val frameR = FloatArray(n)
        val ola = FloatArray(n)
        val inL = FloatArray(hop)
        val inR = FloatArray(hop)
        // 第一帧从 -hop 开始：输出第 k 个跳步对应输入同一位置
        var start = -hop.toLong()
        var emitted = 0L
        reset()
        while (emitted < frames) {
            if (cancelled()) return false
            System.arraycopy(frameL, hop, frameL, 0, n - hop)
            System.arraycopy(frameR, hop, frameR, 0, n - hop)
            read(start + n - hop, hop, inL, inR)
            inL.copyInto(frameL, n - hop)
            inR.copyInto(frameR, n - hop)
            analyze(frameL, frameR, ola)
            if (start >= 0) {
                val count = minOf(hop.toLong(), frames - emitted).toInt()
                write(ola, count)
                emitted += count
            }
            System.arraycopy(ola, hop, ola, 0, n - hop)
            java.util.Arrays.fill(ola, n - hop, n, 0f)
            start += hop
        }
        return true
    }

    @Suppress("DEPRECATION")
    protected fun finalize() {
        RhythmNative.centerDestroy(handle)
    }

    companion object {
        const val LOW_HZ = 200.0
        const val DETECT_LOW_HZ = 120.0
        const val DETECT_HIGH_HZ = 8000.0
        const val EDGE_BINS = 4

        /** 掩码的时间平滑：上一帧占的比例。 */
        const val ALPHA_MEMORY = 0.3f

        fun frameSize(rate: Int): Int = if (rate > 64_000) 4096 else 2048

        /** 一个频点的中置比例 α = 0.5 − 0.5·√(|L − R|² / |L + R|²)，夹在 0..0.5；L + R 几乎为零时取 0。 */
        fun centerWeight(lr: Float, li: Float, rr: Float, ri: Float): Float {
            val sr = lr + rr
            val si = li + ri
            val dr = lr - rr
            val di = li - ri
            val sum = sr * sr + si * si
            if (sum <= 1e-20f) return 0f
            val ratio = (dr * dr + di * di) / sum
            return (0.5f - 0.5f * sqrt(ratio)).coerceIn(0f, 0.5f)
        }
    }
}
