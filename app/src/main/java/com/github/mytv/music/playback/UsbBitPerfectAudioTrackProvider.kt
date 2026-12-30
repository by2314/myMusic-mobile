package com.github.mytv.music.playback

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.github.mytv.music.AppLog

/**
 * Android 14+ 上，USB DAC 若为当前 PCM 格式提供 `MIXER_BEHAVIOR_BIT_PERFECT` 输出，
 * 在创建 AudioTrack 前把系统首选 mixer 切到该 bit-perfect 配置，让样点原样送到 DAC，
 * 不再经过 Android 混音器的重采样/音量缩放（参考 Convx / PixelPlayer / Mochy-Music）。
 *
 * 只匹配与输出完全一致的采样率、声道掩码和编码，匹配不到就清掉旧首选 mixer 走普通路径；
 * 失败不影响正常播放。仅主播放器接入，避免交叉淡化预载的下一路提前改掉正在出声的 DAC 配置。
 */
@Suppress("DEPRECATION")
@UnstableApi
internal class UsbBitPerfectAudioTrackProvider(
    context: Context,
    private val allowed: () -> Boolean = { true },
) : DefaultAudioSink.AudioTrackProvider {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)

    override fun getAudioTrack(
        audioTrackConfig: AudioSink.AudioTrackConfig,
        audioAttributes: AudioAttributes,
        audioSessionId: Int,
        context: Context?,
    ): AudioTrack {
        if (allowed() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            requestBitPerfectMixer(audioTrackConfig, audioAttributes)
        }
        return DefaultAudioSink.AudioTrackProvider.DEFAULT
            .getAudioTrack(audioTrackConfig, audioAttributes, audioSessionId, context)
    }

    override fun getAudioTrackChannelConfig(channelCount: Int): Int =
        DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrackChannelConfig(channelCount)

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun requestBitPerfectMixer(
        config: AudioSink.AudioTrackConfig,
        audioAttributes: AudioAttributes,
    ) {
        if (config.offload || config.tunneling) return
        if (config.encoding != C.ENCODING_PCM_16BIT &&
            config.encoding != C.ENCODING_PCM_24BIT &&
            config.encoding != C.ENCODING_PCM_32BIT &&
            config.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return
        }
        val manager = audioManager ?: return
        val platformAttributes = runCatching { audioAttributes.platformAudioAttributes }.getOrNull() ?: return
        val device = runCatching {
            manager.getAudioDevicesForAttributes(platformAttributes)
                .firstOrNull { it.type in USB_TYPES }
        }.getOrNull()
        if (device == null) {
            clearApplied()
            return
        }
        val mixer = runCatching {
            manager.getSupportedMixerAttributes(device).firstOrNull { candidate ->
                candidate.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    candidate.format.sampleRate == config.sampleRate &&
                    candidate.format.channelMask == config.channelConfig &&
                    candidate.format.encoding == config.encoding
            }
        }.getOrNull()
        if (mixer == null) {
            clearApplied()
            return
        }
        synchronized(lock) {
            val previous = applied
            if (previous != null && (previous.device.id != device.id || previous.attributes != platformAttributes)) {
                runCatching { manager.clearPreferredMixerAttributes(previous.attributes, previous.device) }
                applied = null
            }
            val current = runCatching {
                manager.getPreferredMixerAttributes(platformAttributes, device)
            }.getOrNull()
            if (current == mixer) {
                applied = Applied(device, platformAttributes)
                return
            }
            val ok = runCatching {
                manager.setPreferredMixerAttributes(platformAttributes, device, mixer)
            }.getOrDefault(false)
            if (ok) {
                applied = Applied(device, platformAttributes)
                AppLog.i(
                    "AudioOutput",
                    "USB bit-perfect mixer: ${device.productName} ${config.sampleRate}Hz " +
                        "chMask=${config.channelConfig} enc=${config.encoding}",
                )
            }
        }
    }

    private fun clearApplied() {
        val manager = audioManager ?: return
        synchronized(lock) {
            val previous = applied ?: return
            applied = null
            runCatching { manager.clearPreferredMixerAttributes(previous.attributes, previous.device) }
        }
    }

    private data class Applied(
        val device: AudioDeviceInfo,
        val attributes: android.media.AudioAttributes,
    )

    companion object {
        private val lock = Any()
        private var applied: Applied? = null
        private val USB_TYPES = setOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
        )

        /** 播放服务销毁时清掉本进程设置过的 USB 首选 mixer。 */
        fun clear(context: Context) {
            val manager = context.applicationContext.getSystemService(AudioManager::class.java) ?: return
            synchronized(lock) {
                val previous = applied ?: return
                applied = null
                runCatching { manager.clearPreferredMixerAttributes(previous.attributes, previous.device) }
            }
        }
    }
}
