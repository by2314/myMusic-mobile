package com.github.mytv.music.playback.karaoke

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import kotlin.math.floor

/**
 * 一首歌的一条音轨（16 位 PCM，内存映射读，不占堆），音频线程按歌曲时间取样（线性插值）。
 * 立体声的是伴奏轨（[channels] = 2，处理器放它），单声道的是干净人声（只拿来提参考音高）。
 * 两种都已经换算到原曲的时间线上：第 0 帧就是原曲第 0 帧。
 *
 * 文件格式（小端）：魔数 `MVOX`、版本、采样率、帧数、第 5 个字段（版本 1 是增益 float，
 * 版本 2 是声道数），然后是交错的 PCM。
 */
class StemTrack private constructor(
    val mediaId: String,
    val sampleRate: Int,
    private val samples: ShortBuffer,
    private val channel: FileChannel?,
    /** 缓存文件；内存里现成的轨道是 null。 */
    val file: File? = null,
    val channels: Int = 1,
) : Closeable {
    val frames: Int = samples.limit() / channels
    val durationMs: Long get() = frames * 1000L / sampleRate

    /** 歌曲时间（秒）处第 [ch] 声道的样本，范围约 −1..1；超出轨道范围是 0。 */
    fun sampleAt(seconds: Double, ch: Int = 0): Float {
        val position = seconds * sampleRate
        if (position < 0.0) return 0f
        val index = floor(position).toInt()
        if (index + 1 >= frames) return 0f
        val fraction = (position - index).toFloat()
        val a = samples.get(index * channels + ch).toFloat()
        val b = samples.get((index + 1) * channels + ch).toFloat()
        return (a + (b - a) * fraction) * SCALE
    }

    /** 第 [index] 帧第 [ch] 声道（越界是 0）。 */
    fun frame(index: Long, ch: Int): Float =
        if (index in 0 until frames) samples.get((index * channels).toInt() + ch) * SCALE else 0f

    /**
     * 帧位置 [position]（可以带小数）处第 [ch] 声道的样本：整数位置直接取，带小数时四点三次插值
     * （线性插值在高频掉得多，采样率不一样时伴奏会发闷）。
     */
    fun frameAt(position: Double, ch: Int): Float {
        val index = floor(position).toLong()
        val fraction = (position - index).toFloat()
        if (fraction == 0f) return frame(index, ch)
        val y0 = frame(index - 1, ch)
        val y1 = frame(index, ch)
        val y2 = frame(index + 1, ch)
        val y3 = frame(index + 2, ch)
        val c1 = 0.5f * (y2 - y0)
        val c2 = y0 - 2.5f * y1 + 2f * y2 - 0.5f * y3
        val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
        return ((c3 * fraction + c2) * fraction + c1) * fraction + y1
    }

    /**
     * 从第 [baseFrame] 帧起按 [step] 连续取 [count] 帧立体声到 [outL]/[outR]：
     * [step] = 1.0 时是整数帧直接取；否则按 `(baseFrame + m) * step` 做四点三次插值（与逐个调 [frameAt] 一致）。
     * 越界帧为 0；单声道轨道两路相同。整跳步一次取完，省掉逐样本的边界检查和重复的字段读取。
     */
    fun readStereoAt(baseFrame: Long, step: Double, outL: FloatArray, outR: FloatArray, count: Int) {
        val pcm = samples
        val total = frames
        val ch = channels
        fun at(index: Long, channel: Int): Float =
            if (index >= 0 && index < total) pcm.get((index * ch).toInt() + channel) * SCALE else 0f
        if (step == 1.0) {
            if (ch >= 2) {
                for (m in 0 until count) {
                    val index = baseFrame + m
                    if (index >= 0 && index < total) {
                        val p = (index * 2).toInt()
                        outL[m] = pcm.get(p) * SCALE
                        outR[m] = pcm.get(p + 1) * SCALE
                    } else {
                        outL[m] = 0f
                        outR[m] = 0f
                    }
                }
            } else {
                for (m in 0 until count) {
                    val index = baseFrame + m
                    val v = if (index >= 0 && index < total) pcm.get(index.toInt()) * SCALE else 0f
                    outL[m] = v
                    outR[m] = v
                }
            }
            return
        }
        for (m in 0 until count) {
            val position = (baseFrame + m) * step
            val index = floor(position).toLong()
            val fraction = (position - index).toFloat()
            if (fraction == 0f) {
                val l = at(index, 0)
                outL[m] = l
                outR[m] = if (ch >= 2) at(index, 1) else l
                continue
            }
            val y0 = at(index - 1, 0)
            val y1 = at(index, 0)
            val y2 = at(index + 1, 0)
            val y3 = at(index + 2, 0)
            val c1 = 0.5f * (y2 - y0)
            val c2 = y0 - 2.5f * y1 + 2f * y2 - 0.5f * y3
            val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
            outL[m] = ((c3 * fraction + c2) * fraction + c1) * fraction + y1
            if (ch >= 2) {
                val r0 = at(index - 1, 1)
                val r1 = at(index, 1)
                val r2 = at(index + 1, 1)
                val r3 = at(index + 2, 1)
                val d1 = 0.5f * (r2 - r0)
                val d2 = r0 - 2.5f * r1 + 2f * r2 - 0.5f * r3
                val d3 = 0.5f * (r3 - r0) + 1.5f * (r1 - r2)
                outR[m] = ((d3 * fraction + d2) * fraction + d1) * fraction + r1
            } else {
                outR[m] = outL[m]
            }
        }
    }

    /** 从第 [start] 帧起读 [count] 帧到 [out]，多声道取平均（越界补零）。 */
    fun read(start: Int, out: FloatArray, count: Int) {
        for (i in 0 until count) {
            val index = start + i
            out[i] = if (index in 0 until frames) {
                if (channels == 1) {
                    samples.get(index) * SCALE
                } else {
                    var sum = 0
                    for (ch in 0 until channels) sum += samples.get(index * channels + ch)
                    sum * SCALE / channels
                }
            } else {
                0f
            }
        }
    }

    /** 从第 [start] 帧起读 [count] 帧立体声（单声道两路一样，越界补零）。 */
    fun readStereo(start: Int, left: FloatArray, right: FloatArray, count: Int) {
        for (i in 0 until count) {
            val index = start + i
            if (index in 0 until frames) {
                left[i] = samples.get(index * channels) * SCALE
                right[i] = samples.get(index * channels + if (channels > 1) 1 else 0) * SCALE
            } else {
                left[i] = 0f
                right[i] = 0f
            }
        }
    }

    override fun close() {
        runCatching { channel?.close() }
    }

    companion object {
        private const val MAGIC = 0x584F564D // "MVOX"
        const val VERSION = 1
        private const val VERSION_CHANNELS = 2
        const val HEADER_BYTES = 20
        private const val SCALE = 1f / 32768f

        fun open(mediaId: String, file: File): StemTrack? = runCatching {
            val raf = RandomAccessFile(file, "r")
            val channel = raf.channel
            val map = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()).order(ByteOrder.LITTLE_ENDIAN)
            val version = map.getInt(4)
            if (map.getInt(0) != MAGIC || (version != VERSION && version != VERSION_CHANNELS)) {
                channel.close()
                return null
            }
            val rate = map.getInt(8)
            val frames = map.getInt(12)
            val channels = if (version == VERSION_CHANNELS) map.getInt(16).coerceIn(1, 2) else 1
            map.position(HEADER_BYTES)
            val pcm = map.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            pcm.limit(minOf(frames * channels, pcm.capacity() / channels * channels))
            StemTrack(mediaId, rate, pcm, channel, file, channels)
        }.getOrNull()

        /** 单声道照旧写版本 1（老缓存、老代码都认）；立体声写版本 2 带声道数。 */
        fun writeHeader(raf: RandomAccessFile, sampleRate: Int, frames: Int, channels: Int = 1) {
            val header = java.nio.ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            header.putInt(MAGIC)
            if (channels == 1) {
                header.putInt(VERSION).putInt(sampleRate).putInt(frames).putFloat(1f)
            } else {
                header.putInt(VERSION_CHANNELS).putInt(sampleRate).putInt(frames).putInt(channels)
            }
            raf.seek(0)
            raf.write(header.array())
        }
    }
}
