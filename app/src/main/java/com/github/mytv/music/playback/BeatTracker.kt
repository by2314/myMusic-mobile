package com.github.mytv.music.playback

import kotlin.math.max

class BeatGrid internal constructor(
    val periodS: Double,
    val t0S: Double,
    val k0: Long,
    val confidence: Float,
    val downbeat: Int,
    val downbeatClear: Boolean,
    private val strengthIndex: LongArray,
    private val strengthValue: FloatArray,
) {
    val bpm: Double get() = if (periodS > 0.0) 60.0 / periodS else 0.0

    fun strength(index: Long): Float {
        for (i in strengthIndex.indices.reversed()) if (strengthIndex[i] == index) return strengthValue[i]
        return Float.NaN
    }

    fun isDownbeat(index: Long): Boolean = Math.floorMod(index - downbeat, 4L) == 0L

    companion object {
        val NONE = BeatGrid(0.0, 0.0, 0L, 0f, 0, false, LongArray(0), FloatArray(0))
    }
}

class BeatState internal constructor(
    val grid: BeatGrid,
    private val previous: BeatGrid?,
    private val boundaryS: Double,
) {
    fun gridAt(tS: Double): BeatGrid = if (previous != null && tS < boundaryS) previous else grid

    companion object {
        val EMPTY = BeatState(BeatGrid.NONE, null, Double.NEGATIVE_INFINITY)
    }
}

internal const val ONSET_DETECT_LAG_S = 0.03

internal object BeatNative {
    init { System.loadLibrary("rhythm_core") }
    external fun create(fps: Double): Long
    external fun destroy(handle: Long)
    external fun configure(handle: Long, fps: Double)
    external fun reset(handle: Long, keepTempo: Boolean)
    external fun push(handle: Long, ptsS: Double, fluxBass: Float, fluxMid: Float)
    external fun revision(handle: Long): Int
    external fun snapshot(handle: Long, out: DoubleArray, sIdx: LongArray, sVal: FloatArray): Int
}

/** 节拍跟踪：测速、相位锁定与置信度计算均在 Rust（native/rhythm/src/beat.rs）执行。 */
internal class BeatTracker(fps: Double = RHYTHM_TARGET_FPS.toDouble()) {
    private val handle = BeatNative.create(fps)
    private val out = DoubleArray(6)
    private val sIdx = LongArray(64)
    private val sVal = FloatArray(64)

    val revision: Int get() = BeatNative.revision(handle)

    fun configure(framesPerSecond: Double) = BeatNative.configure(handle, framesPerSecond)

    fun reset(keepTempo: Boolean) = BeatNative.reset(handle, keepTempo)

    fun push(ptsS: Double, fluxBass: Float, fluxMid: Float) = BeatNative.push(handle, ptsS, fluxBass, fluxMid)

    fun grid(): BeatGrid {
        val n = BeatNative.snapshot(handle, out, sIdx, sVal).coerceAtLeast(0)
        return BeatGrid(
            periodS = out[0],
            t0S = out[1],
            k0 = out[2].toLong(),
            confidence = out[3].toFloat(),
            downbeat = out[4].toInt(),
            downbeatClear = out[5] != 0.0,
            strengthIndex = sIdx.copyOf(max(0, n)),
            strengthValue = sVal.copyOf(max(0, n)),
        )
    }

    @Suppress("DEPRECATION")
    protected fun finalize() = BeatNative.destroy(handle)
}
