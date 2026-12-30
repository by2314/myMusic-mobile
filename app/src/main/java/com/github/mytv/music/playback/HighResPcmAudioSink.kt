package com.github.mytv.music.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.google.common.collect.ImmutableList
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 高解析 PCM 前置处理：
 *
 * DefaultAudioSink 在 enableFloatOutput 打开时，对 24/32bit/float PCM 走浮点输出分支，
 * 而这个分支会跳过用户 AudioProcessorChain（只保留裁剪/声道映射和 ToFloat）。因此在
 * 底层 sink 前面包一层，只对高解析 PCM 跑一遍 [processors]（伴唱、律动 Tee、音量/交叉淡化），
 * 再把同编码的缓冲交给底层 sink；底层浮点分支不会再跑一遍处理器，也不会先把 24bit 截成 16bit。
 *
 * 16bit PCM 与压缩直通完全原样转发，行为与原来走 DefaultAudioSink 内部链一致。
 */
@UnstableApi
internal class HighResPcmAudioSink(
    sink: AudioSink,
    private val processors: Array<AudioProcessor>,
) : ForwardingAudioSink(sink) {
    private var pipeline: AudioProcessingPipeline? = null
    private var processing = false
    private var sampleRate = 0
    private var frameSize = 0

    private var pendingOutput: ByteBuffer? = null
    private var pendingFrames = 0
    private var drainPtsUs = 0L
    private var inputInProgress = false

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        clearPipeline()
        super.configure(audioSinkConfig)
        val format = audioSinkConfig.format
        if (!shouldProcess(format)) return
        val next = AudioProcessingPipeline(ImmutableList.copyOf(processors.asList()))
        val outputFormat = try {
            next.configure(AudioProcessor.AudioFormat(format))
        } catch (error: AudioProcessor.UnhandledAudioFormatException) {
            throw AudioSink.ConfigurationException(error, format)
        }
        if (outputFormat.encoding != format.pcmEncoding ||
            outputFormat.sampleRate != format.sampleRate ||
            outputFormat.channelCount != format.channelCount
        ) {
            next.reset()
            throw AudioSink.ConfigurationException(
                IllegalStateException(
                    "高解析处理链改变了音频格式: ${format.pcmEncoding}/${format.sampleRate}/${format.channelCount} " +
                        "-> ${outputFormat.encoding}/${outputFormat.sampleRate}/${outputFormat.channelCount}",
                ),
                format,
            )
        }
        pipeline = next
        processing = true
        sampleRate = outputFormat.sampleRate
        frameSize = outputFormat.bytesPerFrame
        drainPtsUs = 0L
        inputInProgress = false
    }

    private fun shouldProcess(format: Format): Boolean =
        format.sampleMimeType == MimeTypes.AUDIO_RAW && isHighResPcm(format.pcmEncoding)

    private fun isHighResPcm(encoding: Int): Boolean =
        encoding == C.ENCODING_PCM_24BIT ||
            encoding == C.ENCODING_PCM_32BIT ||
            encoding == C.ENCODING_PCM_FLOAT

    // 大端/双精度 PCM 当前处理链不支持；宁可让上层选择转成 16bit，也不能让浮点分支静默跳过处理器
    private fun isUnsupportedHighRes(encoding: Int): Boolean =
        encoding == C.ENCODING_PCM_24BIT_BIG_ENDIAN ||
            encoding == C.ENCODING_PCM_32BIT_BIG_ENDIAN ||
            encoding == C.ENCODING_PCM_FLOAT_BIG_ENDIAN ||
            encoding == C.ENCODING_PCM_DOUBLE ||
            encoding == C.ENCODING_PCM_DOUBLE_BIG_ENDIAN

    override fun getFormatSupport(format: Format): Int {
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW && isUnsupportedHighRes(format.pcmEncoding)) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return super.getFormatSupport(format)
    }

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    private fun clearPipeline() {
        pipeline?.reset()
        pipeline = null
        processing = false
        pendingOutput = null
        pendingFrames = 0
        inputInProgress = false
        sampleRate = 0
        frameSize = 0
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        val active = pipeline
        if (!processing || active == null) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        if (!inputInProgress) drainPtsUs = presentationTimeUs
        if (buffer.hasRemaining()) {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            active.queueInput(buffer)
            inputInProgress = true
        }
        return drainOutputs(active, encodedAccessUnitCount)
    }

    private fun drainOutputs(pipeline: AudioProcessingPipeline, encodedAccessUnitCount: Int): Boolean {
        while (true) {
            val output = pendingOutput ?: pipeline.getOutput()
            if (!output.hasRemaining()) {
                pendingOutput = null
                inputInProgress = false
                return true
            }
            val frames = if (pendingOutput != null) pendingFrames else output.remaining() / frameSize
            output.order(ByteOrder.LITTLE_ENDIAN)
            val accepted = super.handleBuffer(output, drainPtsUs, encodedAccessUnitCount)
            if (!accepted) {
                pendingOutput = output
                pendingFrames = frames
                inputInProgress = true
                return false
            }
            pendingOutput = null
            if (frames > 0 && sampleRate > 0) {
                drainPtsUs += frames * 1_000_000L / sampleRate
            }
        }
    }

    override fun playToEndOfStream() {
        val active = pipeline
        if (!processing || active == null) {
            super.playToEndOfStream()
            return
        }
        active.queueEndOfStream()
        if (!drainEndOfStream(active)) return
        super.playToEndOfStream()
    }

    private fun drainEndOfStream(pipeline: AudioProcessingPipeline): Boolean {
        while (true) {
            val output = pendingOutput ?: pipeline.getOutput()
            if (!output.hasRemaining()) {
                pendingOutput = null
                return pipeline.isEnded
            }
            val frames = if (pendingOutput != null) pendingFrames else output.remaining() / frameSize
            output.order(ByteOrder.LITTLE_ENDIAN)
            val accepted = super.handleBuffer(output, drainPtsUs, 0)
            if (!accepted) {
                pendingOutput = output
                pendingFrames = frames
                return false
            }
            pendingOutput = null
            if (frames > 0 && sampleRate > 0) {
                drainPtsUs += frames * 1_000_000L / sampleRate
            }
        }
    }

    override fun hasPendingData(): Boolean = pendingOutput != null || super.hasPendingData()

    override fun flush() {
        if (processing) {
            pipeline?.flush()
            pendingOutput = null
            pendingFrames = 0
            inputInProgress = false
        }
        super.flush()
    }

    override fun reset() {
        clearPipeline()
        super.reset()
    }

    override fun release() {
        clearPipeline()
        super.release()
    }
}
