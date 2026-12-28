package com.github.mytv.music.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import com.github.mytv.music.AppLog
import com.github.mytv.music.data.Song
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 智能过渡的离线分析：把下一首完整解码成 PCM，算出拍网格、响度、调性、首尾静音和段落。
 *
 * 只分析能提前拿到完整音频的歌：本地 / 已下载直接读文件，在线歌曲走播放缓存边下边存（用完删临时文件），
 * 直播、DRM 整曲、试听片段不进来。一首歌只分析一次，结果交给 [AutomixAnalysisStore]。
 */
class AutomixAnalyzer(
    private val context: Context,
    /** 播放缓存；关掉播放缓存时返回 null，分析就直接从上游读。 */
    private val cache: () -> SimpleCache?,
    private val store: AutomixAnalysisStore,
    /** 包一层上游（本地歌的 WebDAV 副本要带认证），和播放器用同一套；为空就用默认工厂。 */
    private val upstream: () -> DataSource.Factory = { DefaultDataSource.Factory(context) },
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "automix-analysis").apply { isDaemon = true }
    }
    private val queued = ConcurrentHashMap.newKeySet<String>()

    /** [song] 得是已经解析出地址的队列项；同一首重复请求会被合并，已经分析过的直接跳过。 */
    fun request(song: Song) {
        if (song.url.isBlank() || song.isLive) return
        if (!song.extra[AppleWidevineDrmCallback.EXTRA_DRM_SCHEME].isNullOrBlank()) return
        if (song.url.endsWith(".m3u8", ignoreCase = true)) return
        val key = song.key
        if (key.isBlank() || store.cached(key) != null) return
        if (!queued.add(key)) return
        executor.execute {
            try {
                analyze(song)
            } catch (error: Throwable) {
                AppLog.w("Automix", "分析失败《${song.title}》：${error.javaClass.simpleName}: ${error.message?.take(120)}")
            } finally {
                queued.remove(key)
            }
        }
    }

    private fun analyze(song: Song) {
        val expectedMs = song.duration * 1000L
        val cached = runBlocking { store.get(song.key, expectedMs) }
        if (cached != null) return
        val directory = File(context.cacheDir, "automix").apply { mkdirs() }
        val temp = File(directory, "audio.tmp")
        try {
            val bytes = copyAudio(song, temp)
            if (bytes <= 0L) return
            val features = decodeAndMeasure(temp) ?: return
            try {
                if (features.durationMs < MIN_DURATION_MS) return
                val analysis = features.toAnalysis(song.key, System.currentTimeMillis())
                runBlocking { store.put(analysis) }
                AppLog.i(
                    "Automix",
                    "分析完成《${song.title}》：${"%.0f".format(analysis.bpm)} BPM · " +
                        "${keyLabel(analysis.keyIndex, analysis.keyMinor)} · ${"%.1f".format(analysis.loudnessDb)} dBFS · " +
                        "前奏 ${analysis.introMs / 1000}s / 尾奏 ${analysis.outroMs / 1000}s · " +
                        "置信度 ${"%.2f".format(analysis.beatGrid.confidence)}",
                )
            } finally {
                features.close()
            }
        } finally {
            runCatching { temp.delete() }
        }
    }

    /** 把整首音频落到临时文件：本地直接抄，在线走播放缓存（缓存里有的就不再下载）。 */
    private fun copyAudio(song: Song, target: File): Long {
        val uri = Uri.parse(song.url)
        if (uri.scheme == "file") {
            val source = uri.path?.let(::File) ?: return 0L
            if (!source.exists()) return 0L
            if (source.length() > MAX_AUDIO_BYTES) return 0L
            source.copyTo(target, overwrite = true)
            return target.length()
        }
        if (uri.scheme == "content") {
            // 本地音乐：直接从文件读，不经过播放缓存（那边也不缓存本机文件）
            return runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    var total = 0L
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            total += read
                            if (total > MAX_AUDIO_BYTES) return@use
                        }
                    }
                    if (total > MAX_AUDIO_BYTES) 0L else total
                } ?: 0L
            }.getOrDefault(0L)
        }
        val factory = cache()?.let { mediaCache ->
            CacheDataSource.Factory()
                .setCache(mediaCache)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .setUpstreamDataSourceFactory(upstream())
        } ?: upstream()
        val dataSource = factory.createDataSource()
        return try {
            dataSource.open(DataSpec(uri))
            var total = 0L
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = dataSource.read(buffer, 0, buffer.size)
                    if (read == -1) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    total += read
                    if (total > MAX_AUDIO_BYTES) return 0L
                }
            }
            total
        } catch (error: Throwable) {
            AppLog.w("Automix", "取音频失败《${song.title}》：${error.message?.take(100)}")
            0L
        } finally {
            runCatching { dataSource.close() }
        }
    }

    /** MediaExtractor + MediaCodec 解成 PCM，逐跳送进离线特征提取。 */
    private fun decodeAndMeasure(file: File): OfflineFeatures? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var features: OfflineFeatures? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            val offline = OfflineFeatures(sampleRate, channels).also { features = it }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)
                        val size = if (buffer == null) -1 else extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                when (val outIndex = decoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outputFormat = decoder.outputFormat
                        sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        encoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                        offline.configure(sampleRate, channels)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    else -> if (outIndex >= 0) {
                        val buffer = decoder.getOutputBuffer(outIndex)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            offline.push(buffer, encoding)
                        }
                        decoder.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            features!!.finish()
        } catch (error: Throwable) {
            features?.close()
            AppLog.w("Automix", "解码失败：${error.javaClass.simpleName}: ${error.message?.take(120)}")
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private companion object {
        const val MAX_AUDIO_BYTES = 64L * 1024 * 1024
        const val MIN_DURATION_MS = 8_000L
    }
}

/**
 * 流式特征：PCM 解码下混、2048 窗口 RMS、谱通量/色度分析、节拍跟踪与调性估计全部在 Rust
 *（native/rhythm/src/automix.rs）内完成，每次 MediaCodec 输出 ByteBuffer 只走一次 JNI。
 */
private class OfflineFeatures(sampleRate: Int, channels: Int) {
    private var handle = RhythmNative.automixCreate(sampleRate, channels.coerceAtLeast(1))

    private val meta = DoubleArray(8)
    private val beatOut = DoubleArray(6)
    private val strengthIdx = LongArray(64)
    private val strengthVal = FloatArray(64)
    private val sectionStarts = LongArray(64)
    private val sectionEnergies = FloatArray(64)

    fun configure(sampleRate: Int, channels: Int) {
        RhythmNative.automixConfigure(handle, sampleRate, channels.coerceAtLeast(1))
    }

    fun push(buffer: ByteBuffer, encoding: Int) {
        RhythmNative.automixPushBuffer(handle, buffer, encoding)
    }

    fun finish(): OfflineFeatures = this

    val durationMs: Long get() = if (handle != 0L) RhythmNative.automixDurationMs(handle) else 0L

    fun toAnalysis(songKey: String, now: Long): AutomixAnalysis {
        val sectionCount = RhythmNative.automixFinish(
            handle, meta, beatOut, strengthIdx, strengthVal, sectionStarts, sectionEnergies,
        ).coerceIn(0, MAX_SECTIONS)
        val strengthCount = meta[7].toInt().coerceIn(0, 64)
        val grid = BeatGrid(
            periodS = beatOut[0],
            t0S = beatOut[1],
            k0 = beatOut[2].toLong(),
            confidence = beatOut[3].toFloat(),
            downbeat = beatOut[4].toInt(),
            downbeatClear = beatOut[5] != 0.0,
            strengthIndex = strengthIdx.copyOf(strengthCount),
            strengthValue = strengthVal.copyOf(strengthCount),
        )
        val sections = ArrayList<AutomixSection>(sectionCount)
        for (i in 0 until sectionCount) {
            sections += AutomixSection(sectionStarts[i], sectionEnergies[i])
        }
        return AutomixAnalysis(
            songKey = songKey,
            durationMs = meta[0].toLong(),
            beatGrid = grid,
            loudnessDb = meta[1].toFloat(),
            keyIndex = meta[2].toInt(),
            keyMinor = meta[3] != 0.0,
            keyConfidence = meta[4].toFloat(),
            introMs = meta[5].toLong(),
            outroMs = meta[6].toLong(),
            sections = sections,
            updatedAt = now,
        )
    }

    fun close() {
        if (handle != 0L) {
            RhythmNative.automixDestroy(handle)
            handle = 0L
        }
    }

    @Suppress("DEPRECATION")
    protected fun finalize() = close()

    private companion object {
        const val MAX_SECTIONS = 64
    }
}

private val KEY_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

internal fun keyLabel(index: Int, minor: Boolean): String {
    if (index !in KEY_NAMES.indices) return "未知调"
    return KEY_NAMES[index] + if (minor) " 小调" else " 大调"
}
