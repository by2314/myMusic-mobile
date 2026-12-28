package com.github.mytv.music.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.pow

/**
 * 有平台响度元数据时施加固定增益（带约 30ms 平滑）；
 * 没有元数据时改用实时 AGC + 峰值限幅，把不同歌曲的响度拉近。
 * 负增益、压缩和限幅都在这里做，不走系统 LoudnessEnhancer（那个只能加不能减）。
 *
 * 最后再乘上设置里的「播放器音量」（[PlayerVolumeState]）：那是应用内独立于系统音量的增益，
 * 和这里的响度归一化、和切歌过渡的音量包络都是相乘关系，互不覆盖。
 */
@UnstableApi
class VolumeGainAudioProcessor : BaseAudioProcessor() {
    private var sampleRate = 44100
    private var encoding = C.ENCODING_PCM_16BIT
    private var currentGain = 1f
    private var lastGeneration = Long.MIN_VALUE
    private var gainHandle = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        encoding = inputAudioFormat.encoding
        currentGain = targetGain()
        lastGeneration = VolumeNormalizationState.generation
        if (gainHandle != 0L) {
            RhythmNative.gainConfigure(gainHandle, sampleRate, currentGain)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        // 音量 100% 且未开响度归一化、增益已稳定在 1 时整块直通，不逐样本做乘法和平滑
        if (!VolumeNormalizationState.enabled && PlayerVolumeState.fraction == 1f &&
            currentGain == 1f && VolumeNormalizationState.generation == lastGeneration
        ) {
            val output = replaceOutputBuffer(size)
            output.put(inputBuffer)
            output.flip()
            return
        }
        val output = replaceOutputBuffer(size)
        val target = targetGain()
        if (VolumeNormalizationState.generation != lastGeneration) {
            currentGain = target
            lastGeneration = VolumeNormalizationState.generation
            if (gainHandle != 0L) RhythmNative.gainReset(gainHandle, currentGain)
        }
        val fallback = VolumeNormalizationState.enabled && VolumeNormalizationState.fallback
        val playerVolume = PlayerVolumeState.fraction
        val handle = if (gainHandle != 0L) gainHandle else {
            RhythmNative.gainCreate(sampleRate, currentGain).also { gainHandle = it }
        }
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        output.order(ByteOrder.LITTLE_ENDIAN)
        check(RhythmNative.gainProcess(handle, inputBuffer, output, target, fallback, playerVolume, encoding)) {
            "Rust gain processing failed"
        }
        output.flip()
    }

    override fun isActive(): Boolean = true

    override fun onReset() {
        currentGain = targetGain()
        lastGeneration = VolumeNormalizationState.generation
        if (gainHandle != 0L) RhythmNative.gainReset(gainHandle, currentGain)
    }

    @Suppress("DEPRECATION")
    protected fun finalize() {
        if (gainHandle != 0L) {
            RhythmNative.gainDestroy(gainHandle)
            gainHandle = 0L
        }
    }

    private fun targetGain(): Float {
        val normalization =
            if (VolumeNormalizationState.enabled && !VolumeNormalizationState.fallback) {
                10f.pow(VolumeNormalizationState.gainDb / 20f)
            } else {
                1f
            }
        return normalization * PlayerVolumeState.fraction
    }
}
