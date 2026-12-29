package com.github.mytv.music.ui.components

import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 等布局真正挂上焦点目标后再请求；电视窗口、懒加载列表和 Dialog 首次组合都可能比 effect 晚一帧。
 * 按帧数给重试预算而不是短墙钟：启动或首帧卡顿时单帧可能卡 1–2 秒，墙钟超时会被一帧吃光，
 * 弹窗内容刚挂上时循环已经退出，焦点就落空了。[timeoutMs] 只做兜底，避免内容始终没挂载时留下永久帧循环。
 */
internal suspend fun FocusRequester.requestFocusWithRetry(timeoutMs: Long = 10_000L, maxFrames: Int = 180) {
    withFrameNanos { }
    var frames = 0
    withTimeoutOrNull(timeoutMs) {
        while (frames < maxFrames) {
            if (runCatching { requestFocus() }.getOrDefault(false)) return@withTimeoutOrNull
            frames++
            withFrameNanos { }
        }
    }
}
