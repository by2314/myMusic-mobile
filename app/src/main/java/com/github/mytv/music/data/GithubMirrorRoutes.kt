package com.github.mytv.music.data

/** 镜像的工作方式：[PREFIX] 把地址拼在原 URL 前面，[RAW_HOST] 只替换 raw 的主机名。 */
enum class MirrorKind { PREFIX, RAW_HOST }

/**
 * 一条可用的镜像线路。设置页、检查更新测速、下载回退共用同一份。
 */
data class MirrorRoute(
    val id: String,
    val label: String,
    /** [MirrorKind.PREFIX] 是拼在原 URL 前的前缀；[MirrorKind.RAW_HOST] 只存主机名；直连为空串。 */
    val prefix: String,
    val kind: MirrorKind,
    /** 是否转发 `api.github.com`；不转发的线路只能下载资产与 raw 文件。 */
    val proxiesApi: Boolean,
    /** 排序档位，见 [TIER_FAST] 一族常量。 */
    val tier: Int,
    val enabled: Boolean = true,
) {
    /**
     * 为 [target] 拼出这条线路的 URL。线路不适用时返回 null——
     * 例如 raw_host 线路遇到 Release 资产地址，拼出来也是 404，不如直接不生成。
     */
    fun urlFor(target: String): String? = when (kind) {
        MirrorKind.PREFIX ->
            if (prefix.isEmpty()) target else prefix.trimEnd('/') + "/" + target
        MirrorKind.RAW_HOST ->
            if (target.startsWith(RAW_URL_PREFIX)) {
                target.replaceFirst(RAW_URL_PREFIX, "https://${prefix.trimEnd('/')}/")
            } else {
                null
            }
    }
}

/** 只服务 raw 的镜像就是替换这个主机。 */
private const val RAW_URL_PREFIX = "https://raw.githubusercontent.com/"

/**
 * 线路排序档位。铁律：镜像(0) → 国内直连(1) → 慢镜像(2) → 只服务 raw 的镜像(3)。
 * 顶层常量而不是枚举伴生对象里的，避免枚举条目依赖伴生对象的初始化顺序。
 */
const val TIER_MODE = -1
const val TIER_FAST = 0
const val TIER_DIRECT = 1
const val TIER_SLOW = 2
const val TIER_RAW_ONLY = 3

/**
 * 镜像线路的候选顺序。内置一份 [GithubMirror] 作兜底，按 [tier] 升序取，
 * 同档位保持声明顺序。
 *
 * 判定「活」的唯一标准：能前缀式代理抓回 raw 文件正文（HTTP 200 且返回 raw 正文，
 * 不是 HTML 反爬页）。网页能否打开不作数。
 *
 * 排序铁律：**镜像 / 国内直连优先，raw 最后兜底**。
 */
object GithubMirrors {
    /**
     * 应用内用镜像时的速度门槛：前 [SPEED_GATE_MS] 毫秒拉不到 [SPEED_GATE_MIN_BYTES]
     * 就踢掉换下一站。小于门槛的小文件要求 5 秒内下完，由调用方按总长度取 min。
     */
    const val SPEED_GATE_MS = 5_000L
    const val SPEED_GATE_MIN_BYTES = 1L shl 20

    /** 内置线路顺序：tier 升序，同 tier 保持声明顺序。 */
    private val builtInRoutes: List<MirrorRoute> =
        GithubMirror.entries.filter { it != GithubMirror.Auto }.sortedBy { it.tier }.map { it.toRoute() }

    /**
     * 候选线路：用户钉住的排最前，其余按铁律顺序兜底。
     * [forApi] 时剔掉不转发 `api.github.com` 的线路，[target] 不适用的线路也不生成。
     */
    fun candidates(
        target: String,
        selected: GithubMirror,
        forApi: Boolean = false,
    ): List<MirrorRoute> {
        val applicable = builtInRoutes
            .filter { !forApi || it.proxiesApi }
            .filter { it.urlFor(target) != null }
        if (selected == GithubMirror.Auto) return applicable
        val pinned = applicable.firstOrNull { it.id == selected.id } ?: return applicable
        return listOf(pinned) + applicable.filterNot { it == pinned }
    }
}
