package com.github.mytv.music.playback

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import com.github.mytv.music.MyMusicApp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/**
 * 提前把下一首开头若干字节读进 Media3 播放缓存（思路参考 Mochy-Music 的 Preloader.save）。
 *
 * Media3 内置 PreloadConfiguration 要等地址先变成下一首 MediaItem 才开始预载；洛雪或慢源切歌时
 * 往往是「刚解析完地址马上切过去」，播放器还没来得及预缓冲。这里在预解析地址成功后顺手把
 * 开头一段写进 `mediaCache`（key 与播放器默认 `uri.toString()` 一致），切歌时直接从本地缓存命中起播。
 *
 * 让带宽策略：主播放器正在拉数据（isLoading）或处于缓冲态时先等待，避免抢正在播放那首歌的网络；
 * 每轮读之前检查协程取消，队列改动立即中止。只缓存普通 http(s) Progressive 流；直播 / HLS / DRM 跳过。
 */
@UnstableApi
internal object NextStreamPreheat {
    /** 预读约 15 秒无损或前 30 秒有损：封顶 4MB，足以起播又不会把移动流量用爆。 */
    private const val TARGET_BYTES = 4L * 1024L * 1024L
    private const val MIN_SKIP_BYTES = 256L * 1024L
    private const val READ_BUFFER_BYTES = 64 * 1024
    private const val MAX_WAIT_MS = 2_000L
    private const val POLL_INTERVAL_MS = 300L

    suspend fun preheatStart(
        app: MyMusicApp,
        url: String,
        isPlayerLoading: suspend () -> Boolean,
        waitUntilPlayerIdle: suspend (Long) -> Unit,
    ) {
        if (!PlaybackCachePolicy.enabled || url.isBlank()) return
        val uri = android.net.Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        val path = uri.path.orEmpty().lowercase()
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return

        withIo {
            val cache = app.mediaCache
            val key = uri.toString()
            // 之前已经缓存过足够开头：不再发请求（url 带新鉴权参数时 key 也不同，不会误命中）
            val cachedBytes = runCatching { cache.getCachedBytes(key, 0L, TARGET_BYTES) }.getOrDefault(0L)
            if (cachedBytes >= TARGET_BYTES) return@withIo

            val factory = cacheUpstream(app)
            val source = factory.createDataSource()
            try {
                currentCoroutineContext().ensureActive()
                source.open(DataSpec(uri))
                val buffer = ByteArray(READ_BUFFER_BYTES)
                var position = 0L
                while (position < TARGET_BYTES) {
                    currentCoroutineContext().ensureActive()
                    if (isPlayerLoading()) {
                        // 等播放器不忙再读；每轮最多等 2 秒，避免整段协程一直悬着
                        var waited = 0L
                        while (isPlayerLoading() && waited < MAX_WAIT_MS) {
                            currentCoroutineContext().ensureActive()
                            waitUntilPlayerIdle(POLL_INTERVAL_MS)
                            waited += POLL_INTERVAL_MS
                        }
                        if (isPlayerLoading()) break
                    }
                    val toRead = minOf(buffer.size.toLong(), TARGET_BYTES - position).toInt()
                    val read = source.read(buffer, 0, toRead)
                    if (read == C.RESULT_END_OF_INPUT) break
                    if (read > 0) position += read
                    // 流已经几乎读完：缓存多少算多少
                    if (position >= MIN_SKIP_BYTES && position >= cachedBytes) {
                        val knownLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
                        if (knownLength > 0L && position >= knownLength) break
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // 预热失败不影响切歌：正式切过去时播放器照旧自己联网读
            } finally {
                runCatching { source.close() }
            }
        }
    }

    private fun cacheUpstream(app: MyMusicApp): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(app.mediaCache)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setUpstreamDataSourceFactory(app.streamDataSourceFactory)

    private suspend fun withIo(block: suspend () -> Unit) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { block() }
}
