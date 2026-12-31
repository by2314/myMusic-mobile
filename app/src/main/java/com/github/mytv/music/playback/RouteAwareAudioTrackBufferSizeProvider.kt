package com.github.mytv.music.playback

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider

/**
 * 按输出路由和采样率调整 PCM AudioTrack 缓冲（参考 Metrolist / Mochy-Music 的缓冲分档思路）：
 *
 * - 扬声器 / 有线耳机 / USB DAC：下限 150ms、上限 350ms、最小缓冲 4 倍，兼顾起播延迟与稳态；
 * - 蓝牙 A2DP / LE Audio：下限 300ms、上限 600ms、最小缓冲 6 倍——蓝牙编码与射频抖动比有线大得多，
 *   150ms 下限容易在抢网、切应用或 codec 重协商时欠载（噼啪/断续）；
 * - 96kHz 及以上高采样率：下限 200ms、上限 500ms，给大采样率下每秒帧数减半的周期留余量。
 *
 * 设备路由探测结果按 2 秒缓存，避免格式协商时反复做 Binder 调用；失败退回非蓝牙默认值。
 */
@UnstableApi
@Suppress("DEPRECATION")
internal class RouteAwareAudioTrackBufferSizeProvider(
    context: Context,
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : DefaultAudioSink.AudioTrackBufferSizeProvider {
    private val appContext = context.applicationContext
    private val speakerAndWire = DefaultAudioTrackBufferSizeProvider.Builder()
        .setPcmBufferMultiplicationFactor(4)
        .setMinPcmBufferDurationUs(150_000)
        .setMaxPcmBufferDurationUs(350_000)
        .setPassthroughBufferDurationUs(250_000)
        .build()
    private val highSampleRate = DefaultAudioTrackBufferSizeProvider.Builder()
        .setPcmBufferMultiplicationFactor(4)
        .setMinPcmBufferDurationUs(200_000)
        .setMaxPcmBufferDurationUs(500_000)
        .setPassthroughBufferDurationUs(250_000)
        .build()
    private val bluetooth = DefaultAudioTrackBufferSizeProvider.Builder()
        .setPcmBufferMultiplicationFactor(6)
        .setMinPcmBufferDurationUs(300_000)
        .setMaxPcmBufferDurationUs(600_000)
        .setPassthroughBufferDurationUs(250_000)
        .build()

    private var cachedBluetooth = false
    private var cachedRouteAtMs = 0L

    override fun getBufferSizeInBytes(
        minBufferSizeInBytes: Int,
        outputSampleRate: Int,
        outputChannelConfig: Int,
        outputPcmEncoding: Int,
        outputBufferType: Int,
        outputBitrate: Int,
        bufferSizeMultiplier: Double,
    ): Int {
        val delegate = when {
            outputBufferType != OUTPUT_MODE_PCM -> speakerAndWire
            isBluetoothOutput() -> bluetooth
            outputSampleRate >= HIGH_SAMPLE_RATE -> highSampleRate
            else -> speakerAndWire
        }
        return delegate.getBufferSizeInBytes(
            minBufferSizeInBytes,
            outputSampleRate,
            outputChannelConfig,
            outputPcmEncoding,
            outputBufferType,
            outputBitrate,
            bufferSizeMultiplier,
        )
    }

    private fun isBluetoothOutput(): Boolean {
        val now = clockMs()
        if (now - cachedRouteAtMs < ROUTE_CACHE_MS) return cachedBluetooth
        cachedRouteAtMs = now
        cachedBluetooth = runCatching {
            val manager = appContext.getSystemService(AudioManager::class.java) ?: return@runCatching false
            val routed = if (android.os.Build.VERSION.SDK_INT >= 33) {
                manager.getAudioDevicesForAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
            } else {
                manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            }
            routed.any { it.type in BLUETOOTH_TYPES }
        }.getOrDefault(false)
        return cachedBluetooth
    }

    private companion object {
        // AudioTrackAudioOutputProvider 的 bufferType：0 = PCM，1 = offload，2 = passthrough
        const val OUTPUT_MODE_PCM = 0
        const val HIGH_SAMPLE_RATE = 96_000
        const val ROUTE_CACHE_MS = 2_000L
        val BLUETOOTH_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )
    }
}
