package com.github.mytv.music.aggregate

import com.github.mytv.music.AppLog
import com.github.mytv.music.data.MusicRepository
import com.github.mytv.music.data.Song
import com.github.mytv.music.data.local.LOCAL_SOURCE
import com.github.mytv.music.data.lx.LxPlatform
import com.github.mytv.music.data.native.AudioQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.LinkedHashMap

class SourceResolver(
    private val repository: MusicRepository,
    private val cookies: () -> Map<String, String>,
    private val settings: () -> AggregationSettings,
    private val workDir: () -> File,
    /** 播放音质偏好；换源解析和播放取流都要按它取，选了无损就不能偷偷给 128k。 */
    private val quality: () -> AudioQuality = { AudioQuality.Auto },
) {
    private data class CachedUrl(
        val url: String,
        val preview: Boolean,
        val at: Long,
        val ext: String = "",
        val bitrate: Int = 0,
        val extra: Map<String, String> = emptyMap(),
        /** 这条地址实际对应的档位；锁档失败回退 Auto 后不能继续记成用户请求的高档。 */
        val quality: String = AudioQuality.Auto.id,
        val actualQuality: String = "",
        val generation: Long = 0,
        /** 洛雪实际命中的歌曲可能与列表展示用的锚点歌曲不同。 */
        val song: Song? = null,
    )

    private data class CachedFailure(val at: Long, val generation: Long)

    private val urlCache = object : LinkedHashMap<String, CachedUrl>(32, 0.75f, true) {}
    private val negativeCache = object : LinkedHashMap<String, CachedFailure>(32, 0.75f, true) {}
    private val lock = Any()

    private class StreamFetchResult(
        val stream: com.github.mytv.music.data.native.PlayableStream?,
        val failure: Throwable?,
        val resolvedSong: Song,
        val fellBackToAuto: Boolean,
        val resolvedPreview: Boolean,
        val resolvedActualQuality: String,
    )

    private class InFlight(val deferred: Deferred<StreamFetchResult>, val waiters: java.util.concurrent.atomic.AtomicInteger)
    private val inFlightStreams = mutableMapOf<String, InFlight>()
    private val fetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private suspend fun performStreamFetch(
        source: TrackSource,
        cookie: String,
        custom: Boolean,
        customSongs: Lazy<List<Song>>,
    ): StreamFetchResult {
        var failure: Throwable? = null
        var resolvedSong = source.song
        var fellBackToAuto = false
        var stream = runCatching {
            if (custom) {
                val result = repository.playableLxStream(customSongs.value, quality())
                resolvedSong = result?.song ?: source.song
                result?.stream
            } else {
                repository.playableStream(source.song, cookie, workDir(), quality())
            }
        }.onFailure {
            if (it is CancellationException) throw it
            failure = it
        }.getOrNull()
        if (stream?.url.isNullOrBlank() && quality() != AudioQuality.Auto) {
            // 锁档失败退回 Auto 再取一次（与原先逻辑一致）
            fellBackToAuto = true
            stream = runCatching {
                if (custom) {
                    val result = repository.playableLxStream(customSongs.value, AudioQuality.Auto)
                    resolvedSong = result?.song ?: source.song
                    result?.stream
                } else {
                    repository.playableStream(source.song, cookie, workDir(), AudioQuality.Auto)
                }
            }.onFailure {
                if (it is CancellationException) throw it
            }.getOrNull()
        }
        val resolvedPreview = stream?.preview == true || source.isPreview || isPreviewSource(source.providerId, resolvedSong)
        val resolvedActualQuality = stream?.level?.let { AudioQuality.normalize(it) }?.id.orEmpty().ifBlank { stream?.level.orEmpty() }
        return StreamFetchResult(stream, failure, resolvedSong, fellBackToAuto, resolvedPreview, resolvedActualQuality)
    }

    private fun recordStreamOutcome(
        outcome: StreamFetchResult,
        cacheKey: String,
        qualityId: String,
        customGeneration: Long,
        custom: Boolean,
    ) {
        val stream = outcome.stream ?: return
        val url = stream.url
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (url.isBlank()) {
                negativeCache[cacheKey] = CachedFailure(now, customGeneration)
                return@synchronized
            }
            val resolvedSong = outcome.resolvedSong
            val actualQuality = outcome.resolvedActualQuality
            val cachedQuality = when {
                outcome.fellBackToAuto -> AudioQuality.Auto.id
                qualityId != AudioQuality.Auto.id && actualQuality.isNotBlank() && AudioQuality.normalize(actualQuality) != AudioQuality.Auto -> actualQuality
                else -> qualityId
            }
            urlCache[cacheKey] = CachedUrl(
                url = url,
                preview = outcome.resolvedPreview,
                at = now,
                ext = resolvedSong.ext,
                bitrate = resolvedSong.bitrate,
                extra = stream.extra,
                quality = cachedQuality,
                actualQuality = actualQuality,
                generation = customGeneration,
                song = resolvedSong,
            )
        }
    }

    fun buildPolicy(track: CanonicalTrack, pinnedProvider: String? = null): SourcePolicy {
        val current = settings()
        val available = buildList {
            track.sources.mapTo(this) { it.providerId }
            if (lxCandidates(track).isNotEmpty()) add(LxPlatform.PROVIDER_ID)
        }.distinct()
        val pinned = pinnedProvider
            ?: current.pinnedProvider.takeIf { current.playbackMode == PlaybackMode.Pinned }
        // 自动播放只允许已启用的音乐源；用户显式固定的平台和本地源永远允许
        val allowed = (available.filter { it in current.enabledProviders } + listOfNotNull(pinned) + LOCAL_SOURCE).toSet()
        return SourcePolicy(
            mode = current.playbackMode,
            priority = current.playbackOrder(available, track.sources.firstOrNull()?.providerId, pinned),
            pinnedProvider = pinned,
            allowPreview = current.allowPreview,
            allowedProviders = allowed,
        )
    }

    fun orderCandidates(
        track: CanonicalTrack,
        pinnedProvider: String?,
        excludeProviders: Set<String>,
        policy: SourcePolicy,
    ): List<TrackSource> {
        val cookieMap = cookies()
        val pinned = pinnedProvider ?: policy.pinnedProvider
        val allowed = policy.allowedProviders
        val nativeSources = track.sources
            .filterNot { it.providerId in excludeProviders }
            .filter { allowed == null || it.providerId in allowed || it.providerId == pinned }
        // 洛雪伪源只有被允许（或用户显式固定）时才合成：有候选不等于能用
        val lxAllowed = allowed == null || LxPlatform.PROVIDER_ID in allowed || pinned == LxPlatform.PROVIDER_ID
        val sources = nativeSources + listOfNotNull(unifiedLxSource(track, excludeProviders).takeIf { lxAllowed })
        val statuses = sources.associateWith { availabilityOf(it, cookieMap[it.providerId].orEmpty()) }
        // 手写策略没给顺序时沿用 sources 顺序；buildPolicy 生成的策略不这样回落，免得把未启用的平台带回来
        val priority = if (policy.priority.isEmpty() && allowed == null) {
            sources.map { it.providerId }.distinct()
        } else {
            policy.priority
        }
        fun priorityIndex(source: TrackSource): Int {
            val index = priority.indexOf(source.providerId)
            return if (index < 0) Int.MAX_VALUE else index
        }

        val pinnedSources = sources.filter { source ->
            source.providerId == pinned && statuses[source] != Availability.Unavailable
        }
        // 「按音质」和「首选平台」的备选排序：已启用的平台里挑码率最高的。没报码率的平台不参与比大小，
        // 按用户排的顺序跟在已知码率的候选后面——既不能把「未知」当成最差，也不能让它插到已知码率前面。
        // 「按顺序」模式相反：严格按用户排的顺序走，码率不参与跨平台比较。
        val byQuality = compareBy<TrackSource> { if (it.song.bitrate > 0) 0 else 1 }
            .thenByDescending { it.song.bitrate.coerceAtLeast(0) }
            .thenByDescending { it.matchScore }
            .thenBy { priorityIndex(it) }
        val byOrder = compareBy<TrackSource> { priorityIndex(it) }.thenByDescending { it.matchScore }
        val full = sources.filter { source ->
            val status = statuses.getValue(source)
            val custom = source.providerId == LxPlatform.PROVIDER_ID
            source.providerId != pinned &&
                status != Availability.Unavailable &&
                !(status == Availability.VipOnly && cookieMap[source.providerId].isNullOrBlank() && !custom) &&
                (status != Availability.PreviewOnly || custom)
        }.sortedWith(if (policy.mode == PlaybackMode.Priority) byOrder else byQuality)
        val preview = sources.filter { source ->
            source.providerId != pinned &&
                statuses.getValue(source) == Availability.PreviewOnly &&
                source.providerId != LxPlatform.PROVIDER_ID &&
                policy.allowPreview
        }.sortedWith(if (policy.mode == PlaybackMode.Priority) byOrder else byQuality)
        return (pinnedSources + full + preview).distinctBy { it.resolutionKey.ifBlank { it.song.key } }
    }

    /** 一个洛雪候选代表整个脚本集合；锚点只用于列表展示，实际歌曲由脚本解析结果决定。 */
    private fun unifiedLxSource(track: CanonicalTrack, excludeProviders: Set<String>): TrackSource? {
        if (LxPlatform.PROVIDER_ID in excludeProviders) return null
        val candidates = lxCandidates(track)
        val anchor = candidates.firstOrNull() ?: return null
        return anchor.copy(
            providerId = LxPlatform.PROVIDER_ID,
            providerName = LxPlatform.PROVIDER_NAME,
            availability = Availability.Playable,
            isPreview = false,
            // 候选指纹进缓存键：expand 补配出新平台变体后要能重新尝试洛雪，别被旧负缓存挡住
            resolutionKey = "${LxPlatform.PROVIDER_ID}:${track.id}:" +
                candidates.map { it.song.key }.sorted().joinToString(","),
        )
    }

    /** 能交给洛雪脚本处理的平台变体；脚本能不能播与原生源当前的可用性无关，不在这里过滤。 */
    private fun lxCandidates(track: CanonicalTrack): List<TrackSource> =
        track.sources.asSequence()
            .filter { repository.supportsCustomSource(it.providerId) }
            .sortedWith(compareByDescending<TrackSource> { it.matchScore }.thenByDescending { it.song.bitrate })
            .distinctBy { it.song.key }
            .toList()

    suspend fun resolve(
        track: CanonicalTrack,
        pinnedProvider: String? = null,
        excludeProviders: Set<String> = emptySet(),
        policy: SourcePolicy = buildPolicy(track, pinnedProvider),
    ): Resolution {
        val ordered = orderCandidates(track, pinnedProvider, excludeProviders, policy)
        val attempts = mutableListOf<Attempt>()
        val cookieMap = cookies()
        val explicitProvider = pinnedProvider ?: policy.pinnedProvider
        val customGeneration = repository.customSourceGeneration()
        // Lazy：串行路径一个候选都不走洛雪时不该白算一遍
        val customSongs = lazy { lxCandidates(track).map { it.song } }

        // 「按音质」要的是所有平台里码率最高的那个：串行会把第一个能响的当结果，
        // 哪怕后面的平台能给更高音质，所以并发问遍所有候选再挑
        if (policy.mode == PlaybackMode.Auto) {
            return resolveByQuality(track, ordered, policy, explicitProvider, cookieMap, customGeneration, customSongs)
        }
        // 「按顺序」「首选平台」顺序敏感：第一个能响的就用，提前返回也最快
        for (source in ordered) {
            when (val probe = probeSource(track, source, policy, explicitProvider, cookieMap, customGeneration, customSongs)) {
                is Probe.Ready -> return Resolution.Ready(probe.source, probe.url, probe.preview, probe.resolvedAt)
                is Probe.Skipped -> attempts += Attempt(source, probe.reason)
            }
        }

        val deepLink = track.sources.firstOrNull { it.song.link.isNotBlank() }?.song?.link.orEmpty()
        return Resolution.None(attempts, deepLink)
    }

    /**
     * 「按音质」：并发问遍所有候选，拿实际码率挑最高的。串行会把第一个能响的当结果，
     * 哪怕后面的平台能给更高音质。缓存命中的不重复发请求，按已知码率参与竞争；
     * 显式指定的平台仍然优先，码率竞争只在不指定时才有意义。洛雪伪源同样参与——
     * 脚本能给更高码率时没理由不用它，并发也不会让总耗时超过最慢的那个。
     */
    private suspend fun resolveByQuality(
        track: CanonicalTrack,
        ordered: List<TrackSource>,
        policy: SourcePolicy,
        explicitProvider: String?,
        cookieMap: Map<String, String>,
        customGeneration: Long,
        customSongs: Lazy<List<Song>>,
    ): Resolution = coroutineScope {
        val startedAt = System.currentTimeMillis()
        val results = Channel<IndexedValue<Probe>>(Channel.UNLIMITED)
        val jobs = ordered.mapIndexed { index, source ->
            launch {
                val probe = probeSource(track, source, policy, explicitProvider, cookieMap, customGeneration, customSongs)
                results.trySend(IndexedValue(index, probe))
            }
        }
        val attempts = mutableListOf<Attempt>()
        val ready = mutableListOf<Probe.Ready>()
        val completed = BooleanArray(ordered.size)
        var completedCount = 0
        var firstReadyAt = 0L
        // 已拿到可用结果后按当前最好档位决定还等多久：最高档立即返回，无损/Hi-Res 只给极短抢答窗口，
        // 不让已经能播的歌陪着慢源干等。
        fun readyGraceMs(): Long {
            val bestRank = ready.maxOfOrNull { sourceQualityRank(it.source) } ?: -1
            return when {
                bestRank >= 11 -> 0L
                bestRank >= 10 -> 350L
                bestRank >= 9 -> 650L
                else -> NATIVE_RACE_GRACE_MS
            }
        }
        fun remainingDeadline(now: Long): Long {
            // 用户点名的平台还没回来时不提前收口，保证切源面板选的平台优先
            if (explicitProvider != null && ready.none { it.source.providerId == explicitProvider }) {
                return startedAt + if (explicitProvider == LxPlatform.PROVIDER_ID) CUSTOM_TOTAL_TIMEOUT_MS else NATIVE_QUALITY_TIMEOUT_MS
            }
            if (firstReadyAt > 0L) return firstReadyAt + readyGraceMs()
            val nativePending = ordered.indices.any { !completed[it] && ordered[it].providerId != LxPlatform.PROVIDER_ID }
            val customPending = ordered.indices.any { !completed[it] && ordered[it].providerId == LxPlatform.PROVIDER_ID }
            if (!nativePending && !customPending) return now
            // 洛雪仍在跑而原生超时：不要用原生 6 秒预算把洛雪也一起取消；洛雪是独立兜底路径
            if (customPending) return startedAt + CUSTOM_TOTAL_TIMEOUT_MS
            return startedAt + NATIVE_QUALITY_TIMEOUT_MS
        }
        while (completedCount < ordered.size) {
            if (explicitProvider != null && ready.any { it.source.providerId == explicitProvider }) break
            val now = System.currentTimeMillis()
            val wait = remainingDeadline(now) - now
            if (wait <= 0) break
            val item = withTimeoutOrNull(wait) { results.receive() } ?: break
            val source = ordered[item.index]
            completed[item.index] = true
            completedCount++
            when (val probe = item.value) {
                is Probe.Skipped -> attempts += Attempt(source, probe.reason)
                is Probe.Ready -> {
                    ready += probe
                    if (firstReadyAt == 0L) firstReadyAt = System.currentTimeMillis()
                }
            }
        }
        jobs.forEach { it.cancel() }
        // 超时被跳过的候选记进 attempts，便于换源面板与日志定位慢源
        ordered.forEachIndexed { index, source ->
            if (!completed[index]) {
                val reason = if (source.providerId == LxPlatform.PROVIDER_ID && ready.any { it.source.providerId != LxPlatform.PROVIDER_ID }) {
                    "脚本取流较慢，已先用其他平台"
                } else {
                    "取流超时，已先返回其他平台结果"
                }
                if (source.providerId == LxPlatform.PROVIDER_ID) {
                    AppLog.d("SourceResolver", "洛雪取流超时《${track.title}》：$reason")
                }
                attempts += Attempt(source, reason)
            }
        }
        val deepLink = track.sources.firstOrNull { it.song.link.isNotBlank() }?.song?.link.orEmpty()
        // 先看实际音质等级，再比码率与匹配度，避免码率 0 的高解析档被低档高码率流压过
        val best = ready.firstOrNull { it.source.providerId == explicitProvider }
            ?: ready.maxWithOrNull(
                compareBy<Probe.Ready> { sourceQualityRank(it.source) }
                    .thenBy { it.source.song.bitrate }
                    .thenBy { it.source.matchScore },
            )
        best?.let { Resolution.Ready(it.source, it.url, it.preview, it.resolvedAt) }
            ?: Resolution.None(attempts, deepLink)
    }

    /** 单个候选探一次的结果：拿到了可用地址，或者因为某个原因跳过。 */
    private sealed class Probe {
        data class Ready(
            val source: TrackSource,
            val url: String,
            val preview: Boolean,
            val resolvedAt: Long,
        ) : Probe()

        data class Skipped(val reason: String) : Probe()
    }

    /**
     * 对单个候选探一次：可用性、地址缓存、负缓存、取流、锁档回退、试听判定都在这里。
     * 串行路径命中即返回；并发路径收集全部结果后挑码率最高的。
     */
    private suspend fun probeSource(
        track: CanonicalTrack,
        source: TrackSource,
        policy: SourcePolicy,
        explicitProvider: String?,
        cookieMap: Map<String, String>,
        customGeneration: Long,
        customSongs: Lazy<List<Song>>,
    ): Probe {
        val cookie = cookieMap[source.providerId].orEmpty()
        val custom = source.providerId == LxPlatform.PROVIDER_ID
        val status = availabilityOf(source, cookie)
        if (status == Availability.Unavailable) return Probe.Skipped("不可用")
        if (status == Availability.VipOnly && cookie.isBlank() && !custom) return Probe.Skipped("需要登录或会员")
        val explicit = source.providerId == explicitProvider
        if ((status == Availability.PreviewOnly || source.isPreview) && !policy.allowPreview && !explicit && !custom) {
            return Probe.Skipped("仅提供试听")
        }

        val now = System.currentTimeMillis()
        val cacheKey = source.resolutionKey.ifBlank { source.song.key }
        val cached = synchronized(lock) { urlCache[cacheKey] }
        // 换过音质偏好就不能复用旧地址：用户选了无损，缓存里那条 128k 必须作废
        val qualityId = quality().id
        if (cached != null && cached.quality == qualityId && cached.generation == customGeneration && now - cached.at < URL_TTL_MS) {
            // 汽水这类取流后才知道是试听的源，缓存里带着试听标记：同样受「允许试听」约束
            if (cached.preview && !policy.allowPreview && !explicit) {
                AppLog.d("SourceResolver", "跳过试听《${track.title}》：${source.providerName}（缓存）")
                return Probe.Skipped("仅提供试听")
            }
            val cachedSource = source.copy(song = if (custom) cached.song ?: source.song else source.song, isPreview = cached.preview)
                .withQuality(cached.ext, cached.bitrate, cached.extra, cached.actualQuality)
            return Probe.Ready(cachedSource, cached.url, cached.preview, cached.at)
        }
        if (cached != null) synchronized(lock) { urlCache.remove(cacheKey) }

        val cachedFailure = synchronized(lock) { negativeCache[cacheKey] }
        // 洛雪脚本失败多半是临时性风控/上游抖动：负缓存短一些，兜底能尽快重试
        val negativeTtl = if (custom) CUSTOM_NEGATIVE_TTL_MS else NEGATIVE_TTL_MS
        if (cachedFailure != null && cachedFailure.generation == customGeneration && now - cachedFailure.at < negativeTtl) {
            return Probe.Skipped("近期解析失败")
        }

        val fetchKey = "$cacheKey|$qualityId|$customGeneration"
        val entry: InFlight
        synchronized(lock) {
            val running = inFlightStreams[fetchKey]
            if (running != null) {
                running.waiters.incrementAndGet()
                entry = running
            } else {
                val lazySongs = customSongs
                val created = fetchScope.async {
                    val outcome = performStreamFetch(source, cookie, custom, lazySongs)
                    recordStreamOutcome(outcome, cacheKey, qualityId, customGeneration, custom)
                    outcome
                }
                entry = InFlight(created, java.util.concurrent.atomic.AtomicInteger(1))
                inFlightStreams[fetchKey] = entry
                created.invokeOnCompletion { synchronized(lock) { if (inFlightStreams[fetchKey] === entry) inFlightStreams.remove(fetchKey) } }
            }
        }
        val deferred = entry.deferred
        // 取消某个调用方只减它的等待计数；如果没人还在等（全部跳歌/取消），立即取消底层取流省掉无用下载与限流配额。
        val fetched = try {
            deferred.await()
        } catch (cancel: CancellationException) {
            if (entry.waiters.decrementAndGet() <= 0) deferred.cancel()
            throw cancel
        } catch (_: Exception) {
            StreamFetchResult(null, null, source.song, false, false, "")
        }
        val stream = fetched.stream
        val failure = fetched.failure
        val resolvedSong = fetched.resolvedSong
        val fellBackToAuto = fetched.fellBackToAuto
        val url = stream?.url.orEmpty()
        if (url.isBlank()) {
            // 洛雪是「换源点了却回退」的主要出处，失败原因要进应用内日志，用户导日志时能看见
            if (custom) {
                val reason = repository.customSourceFailure().ifBlank { failure?.message.orEmpty() }
                AppLog.w("SourceResolver", "洛雪取流失败《${track.title}》：${reason.take(300)}")
            }

            val reason = failure?.message
                ?.takeIf { source.providerId == "soda" && it.contains("签名器") }
                ?.substringBefore("\n")
                ?: "没有返回播放地址"
            return Probe.Skipped(reason)
        }
        val fromCustom = custom || stream?.extra?.containsKey("lx_source") == true
        val preview = if (fromCustom) stream?.preview == true else {
            source.isPreview || stream?.preview == true || isPreviewSource(source.providerId, source.song)
        }
        val actualQuality = stream?.level?.let { AudioQuality.normalize(it) }
        val cachedQuality = when {
            fellBackToAuto -> AudioQuality.Auto.id
            qualityId != AudioQuality.Auto.id && actualQuality != null && actualQuality != AudioQuality.Auto ->
                actualQuality.id
            else -> qualityId
        }
        val resolvedSource = source.copy(song = resolvedSong, isPreview = preview).withQuality(
            stream?.ext.orEmpty(),
            stream?.bitrate ?: 0,
            stream?.extra.orEmpty(),
            stream?.level.orEmpty().ifBlank { actualQuality?.id.orEmpty() },
        )
        // urlCache 已由共享任务统一写入；此处只按调用方的 allowPreview / explicit 决定是否采纳

        // 地址拿到了但只是片段，而设置里不允许试听：当没有可用地址，继续试下一个平台；
        // 缓存里留着这份试听地址，用户打开「允许试听」后可以直接复用
        if (preview && !policy.allowPreview && !explicit) {
            AppLog.d("SourceResolver", "跳过试听《${track.title}》：${source.providerName}")
            return Probe.Skipped("仅提供试听")
        }
        if (custom) {
            AppLog.d("SourceResolver", "洛雪取流成功《${track.title}》：${stream?.extra?.get("lx_source").orEmpty()}")
        }
        return Probe.Ready(resolvedSource, url, preview, System.currentTimeMillis())
    }

    private fun TrackSource.withQuality(
        ext: String,
        bitrate: Int,
        extra: Map<String, String> = emptyMap(),
        actualQuality: String = "",
    ): TrackSource = copy(
        song = song.withQuality(ext, bitrate, extra),
        actualQuality = actualQuality.ifBlank { this.actualQuality },
    )

    private fun Song.withQuality(ext: String, bitrate: Int, extra: Map<String, String> = emptyMap()): Song {
        val resolvedExt = ext.ifBlank { this.ext }
        val resolvedBitrate = bitrate.takeIf { it > 0 } ?: this.bitrate
        val resolvedExtra = this.extra.filterKeys { !it.startsWith("lx_") } + extra
        return if (resolvedExt == this.ext && resolvedBitrate == this.bitrate && resolvedExtra == this.extra) this
        else copy(ext = resolvedExt, bitrate = resolvedBitrate, extra = resolvedExtra)
    }

    fun invalidate(source: TrackSource) {
        val cacheKey = source.resolutionKey.ifBlank { source.song.key }
        synchronized(lock) {
            urlCache.remove(cacheKey)
            negativeCache.remove(cacheKey)
        }
    }

    fun clearCache() {
        synchronized(lock) {
            urlCache.clear()
            negativeCache.clear()
        }
    }

    /**
     * 平台私有高档位语义不同：酷狗 Ultra/Spatial 是 96kHz/6ch 的 FLAC，不是 Lx 的 640k 有损。
     * 无损容器里的高档按真实解析度抬到 Hi-Res/Master 级别，避免 CD 无损把它压下去。
     */
    private fun sourceQualityRank(source: TrackSource): Int {
        val quality = AudioQuality.normalize(source.actualQuality)
        if (quality == AudioQuality.Ultra || quality == AudioQuality.Spatial) {
            val ext = source.song.ext.trim().lowercase()
            if (ext == "flac" || ext == "wav" || ext == "ape" || ext == "alac") {
                return if (source.song.bitrate >= 3000) 11 else 10
            }
        }
        return qualityRankOf(source.actualQuality)
    }

    private fun qualityRankOf(quality: String): Int = when (AudioQuality.normalize(quality)) {
        AudioQuality.Low -> 0
        AudioQuality.Standard -> 1
        AudioQuality.Higher -> 2
        AudioQuality.High -> 3
        AudioQuality.Ultra -> 4
        AudioQuality.Spatial -> 5
        AudioQuality.Vivid -> 6
        AudioQuality.Atmos -> 7
        AudioQuality.Atmos51 -> 8
        AudioQuality.Lossless -> 9
        AudioQuality.HiRes -> 10
        AudioQuality.Master -> 11
        else -> -1
    }

    private companion object {
        const val URL_TTL_MS = 3 * 60_000L
        const val NEGATIVE_TTL_MS = 10 * 60_000L
        const val CUSTOM_NEGATIVE_TTL_MS = 60_000L

        /** 并发探源的总预算；没有结果时不能一直等慢源。 */
        const val NATIVE_QUALITY_TIMEOUT_MS = 6_000L
        /** 原生已有可播结果后，最多再等其它原生/洛雪源这么久去抢更高音质。 */
        const val NATIVE_RACE_GRACE_MS = 1_200L
        /** 原生全部失败时给洛雪脚本的总等待上限；原生已有结果时按实际档位只给短抢答窗口。 */
        const val CUSTOM_TOTAL_TIMEOUT_MS = 12_000L
    }
}
