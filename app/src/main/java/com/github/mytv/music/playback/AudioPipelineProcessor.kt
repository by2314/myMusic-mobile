package com.github.mytv.music.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow

/**
 * 增益/AGC 与交叉淡化（biquad + 回声）融合成单次 JNI 调用的音频处理器。
 * 两路都直通时仍在 Kotlin 侧整块拷贝；只有任一效果激活时才进入 Rust 管线。
 */
@UnstableApi
class AudioPipelineProcessor(private val params: CrossfadeParams) : BaseAudioProcessor() {
    private var sampleRate = 44100
    private var encoding = C.ENCODING_PCM_16BIT
    private var channels = 2
    private var currentGain = 1f
    private var lastGeneration = Long.MIN_VALUE
    private var crossfadeLowHz = 0f
    private var crossfadeHighHz = 0f
    private var pipelineHandle = 0L
    private var cachedNormEnabled = false
    private var cachedNormFallback = false
    private var cachedGainDb = 0f
    private var cachedPlayerVolume = 1f
    private var cachedTargetGain = 1f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_24BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_32BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        encoding = inputAudioFormat.encoding
        channels = inputAudioFormat.channelCount
        currentGain = targetGain()
        lastGeneration = VolumeNormalizationState.generation
        crossfadeLowHz = 0f
        crossfadeHighHz = 0f
        val handle = if (pipelineHandle != 0L) pipelineHandle else {
            RhythmNative.pipelineCreate(sampleRate, channels, currentGain).also { pipelineHandle = it }
        }
        RhythmNative.pipelineConfigure(handle, sampleRate, channels, currentGain)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val lowTarget = params.lowPassHz.coerceIn(0f, sampleRate * 0.45f)
        val highTarget = params.highPassHz.coerceIn(0f, sampleRate * 0.45f)
        val echoNow = params.echoMix.coerceIn(0f, 1f)
        val generation = VolumeNormalizationState.generation
        val gainBypass = !VolumeNormalizationState.enabled && PlayerVolumeState.fraction == 1f &&
            currentGain == 1f && generation == lastGeneration
        val crossfadeBypass = lowTarget == 0f && highTarget == 0f && echoNow <= 0f &&
            crossfadeLowHz == 0f && crossfadeHighHz == 0f
        if (gainBypass && crossfadeBypass) {
            val output = replaceOutputBuffer(size)
            output.put(inputBuffer)
            output.flip()
            return
        }

        val output = replaceOutputBuffer(size)
        val target = targetGain()
        if (generation != lastGeneration) {
            currentGain = target
            lastGeneration = generation
            if (pipelineHandle != 0L) RhythmNative.pipelineResetGain(pipelineHandle, currentGain)
        }
        val fallback = VolumeNormalizationState.enabled && VolumeNormalizationState.fallback
        val playerVolume = PlayerVolumeState.fraction
        val handle = if (pipelineHandle != 0L) pipelineHandle else {
            RhythmNative.pipelineCreate(sampleRate, channels, currentGain).also { pipelineHandle = it }
        }
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        output.order(ByteOrder.LITTLE_ENDIAN)
        check(
            RhythmNative.pipelineProcess(
                handle,
                inputBuffer,
                output,
                target,
                fallback,
                playerVolume,
                encoding,
                lowTarget,
                highTarget,
                echoNow,
            ),
        ) { "Rust audio pipeline processing failed" }
        if (abs(lowTarget - crossfadeLowHz) > 1f || (lowTarget == 0f) != (crossfadeLowHz == 0f)) {
            crossfadeLowHz = lowTarget
        }
        if (abs(highTarget - crossfadeHighHz) > 1f || (highTarget == 0f) != (crossfadeHighHz == 0f)) {
            crossfadeHighHz = highTarget
        }
        output.flip()
    }

    override fun isActive(): Boolean = true

    override fun onReset() {
        currentGain = targetGain()
        lastGeneration = VolumeNormalizationState.generation
        crossfadeLowHz = 0f
        crossfadeHighHz = 0f
        if (pipelineHandle != 0L) RhythmNative.pipelineReset(pipelineHandle, currentGain)
    }

    @Suppress("DEPRECATION")
    protected fun finalize() {
        if (pipelineHandle != 0L) {
            RhythmNative.pipelineDestroy(pipelineHandle)
            pipelineHandle = 0L
        }
    }

    private fun targetGain(): Float {
        val enabled = VolumeNormalizationState.enabled
        val fallback = VolumeNormalizationState.fallback
        val gainDb = VolumeNormalizationState.gainDb
        val volume = PlayerVolumeState.fraction
        if (enabled != cachedNormEnabled || fallback != cachedNormFallback ||
            gainDb != cachedGainDb || volume != cachedPlayerVolume
        ) {
            cachedNormEnabled = enabled
            cachedNormFallback = fallback
            cachedGainDb = gainDb
            cachedPlayerVolume = volume
            val normalization = if (enabled && !fallback) 10f.pow(gainDb / 20f) else 1f
            cachedTargetGain = normalization * volume
        }
        return cachedTargetGain
    }
}
