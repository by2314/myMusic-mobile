package com.github.mytv.music.ui

import java.util.LinkedHashMap
import java.util.Locale

data class LyricWord(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val words: List<LyricWord> = emptyList(),
    val translation: String = "",
    val romanization: String = "",
)

data class ParsedLyrics(
    val lines: List<LyricLine>,
    val raw: String,
    val synced: Boolean,
)

fun ParsedLyrics.offsetBy(deltaMs: Long): ParsedLyrics {
    if (deltaMs == 0L || !synced) return this
    return copy(
        lines = lines.map { line ->
            line.copy(
                timeMs = (line.timeMs + deltaMs).coerceAtLeast(0L),
                words = line.words.map { word ->
                    val start = (word.startMs + deltaMs).coerceAtLeast(0L)
                    word.copy(startMs = start, endMs = (word.endMs + deltaMs).coerceAtLeast(start + 1L))
                },
            )
        },
    )
}

object LyricNative {
    init { System.loadLibrary("rhythm_core") }
    external fun parse(raw: String): Array<Any>
}

/** LRC / 增强 LRC 歌词解析：时间轴、逐字、多语层合并由 Rust（native/rhythm/src/lyrics.rs）完成。 */
object LyricsParser {
    // 同一首歌词在播放页、K 歌参考、通知栏等多处消费，按原文缓存解析结果，避免重复 JNI 和对象图分配
    private val cache = LinkedHashMap<String, ParsedLyrics>()
    private const val CACHE_SIZE = 8

    fun parse(raw: String): ParsedLyrics {
        if (raw.isBlank()) return ParsedLyrics(emptyList(), raw, false)
        synchronized(cache) { cache[raw]?.let { return it } }
        val parsed = parseUncached(raw)
        synchronized(cache) {
            cache[raw] = parsed
            while (cache.size > CACHE_SIZE) {
                val oldest = cache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        return parsed
    }

    private fun parseUncached(raw: String): ParsedLyrics {
        val packed = LyricNative.parse(raw)
        val meta = packed[0] as LongArray
        val texts = packed[1] as Array<*>
        val lineCount = meta[0].toInt()
        if (lineCount == 0) return ParsedLyrics(emptyList(), raw, false)
        var cursor = 2
        val lineMeta = Array(lineCount) { Triple(meta[cursor], meta[cursor + 1].toInt(), cursor).also { cursor += 2 } }
        val wordCursorStart = cursor
        val out = ArrayList<LyricLine>(lineCount)
        var wordOffset = 0
        for (i in 0 until lineCount) {
            val (timeMs, wordCount) = lineMeta[i]
            val textBase = i * 3
            val words = ArrayList<LyricWord>(wordCount)
            for (w in 0 until wordCount) {
                val mIdx = wordCursorStart + (wordOffset + w) * 2
                val tIdx = lineCount * 3 + wordOffset + w
                words += LyricWord(meta[mIdx], meta[mIdx + 1], texts[tIdx] as String)
            }
            wordOffset += wordCount
            out += LyricLine(
                timeMs = timeMs,
                text = texts[textBase] as String,
                words = words,
                translation = texts[textBase + 1] as String,
                romanization = texts[textBase + 2] as String,
            )
        }
        return ParsedLyrics(out, raw, true)
    }

    fun activeLineIndex(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        var lo = 0
        var hi = lines.size - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) { best = mid; lo = mid + 1 } else hi = mid - 1
        }
        return if (best < 0) 0 else best
    }

    fun formatTime(milliseconds: Long): String {
        val totalSeconds = milliseconds.coerceAtLeast(0) / 1_000
        return String.format(Locale.ROOT, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }
}
