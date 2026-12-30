package com.github.mytv.music.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.github.mytv.music.playback.karaoke.Accompaniment
import com.github.mytv.music.playback.karaoke.CenterExtractor
import com.github.mytv.music.playback.karaoke.Karaoke
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * 伴唱：处理链最前面一级。v 是人声比例（1 原唱、0.3 导唱、0 伴奏）。
 *
 * - 有真伴奏轨（[Accompaniment]：平台伴奏版或本机分离出的伴奏，离线对好了原曲的时间线和响度）：
 *   输出 = (1 − v) × 伴奏轨 + v × 原曲，按歌曲时间取样。伴奏档放的就是伴奏轨本身，和对齐精度无关。
 *   对不上原曲、用户选了「直接放」的伴奏版只有两档（v ≥ 0.5 原曲、其余伴奏版）。准备好后 0.3 秒淡过去；
 * - 没有时退回实时消人声：输出 = 原曲 − (1 − v) × 中置估计。短时傅里叶变换（sqrt-sine 窗、50% 重叠，
 *   帧长约 46ms），按左右声道的差和估每个频点的中置比例（软掩码），200Hz 以下不动。单声道歌左右完全一样，
 *   估出来就是整首歌，所以检测到单声道就停用（报给 [Karaoke.reportLive]）。
 *
 * 送出去的声音同时交给 [Karaoke.tapOutput]（串音判定的参考）。
 *
 * 伴唱关着时原样直通、零延迟；开着时多一个跳步（约 23ms）的延迟。开关切换时先 8ms 淡出、
 * 换路、再 8ms 淡入，听不到咔哒。时间：[RhythmAudioSink] 在每个缓冲进来时报 pts（[onSinkInput]），
 * 这里按采样数往后推，跳转（flush）后重新对齐；无缝接下一首时按输出段偏移换算回歌曲时间。
 *
 * 全部在音频渲染线程上调用。
 */
@UnstableApi
internal class VocalMixAudioProcessor(private val source: Int) : BaseAudioProcessor() {
    private var channels = 0
    private var rate = 0
    private var encoding = C.ENCODING_PCM_16BIT
    private val bytesPerSample: Int
        get() = pcmBytes(encoding)

    // 当前生效的格式；configure 只登记，flush 时才换（见 onConfigure）
    private var applied = AudioProcessor.AudioFormat.NOT_SET

    // 短时傅里叶变换
    private var n = 0
    private var hop = 0
    private var extractor: CenterExtractor? = null
    private var frameL = FloatArray(0)
    private var frameR = FloatArray(0)
    private var ola = FloatArray(0)
    private var accL = FloatArray(0)
    private var accR = FloatArray(0)
    private var pos = 0

    // 直通时也记着最近 n 帧，开伴唱时拿来垫进分析帧
    private var historyL = FloatArray(0)
    private var historyR = FloatArray(0)
    private var historyPos = 0

    private var armed = false
    private var bypassed = false
    private var fadeGain = 1f
    private var fadeStep = 0f
    private var switching = false

    // 时间
    private var reportedPtsUs = C.TIME_UNSET
    private var seenPtsUs = C.TIME_UNSET
    private var anchorPtsUs = C.TIME_UNSET
    private var anchorIndex = 0L
    private var totalIn = 0L
    private var offsetUs = C.TIME_UNSET
    private var previousOffsetUs = 0L
    private var offsetFromIndex = 0L

    // 伴奏轨；淡出那 0.3 秒还要接着读它
    private var stemHold = false
    private var holdGeneration = 0
    private var playing: Accompaniment? = null
    private var accMix = 0f
    private var stemStep = 0f
    private var removal = 0f
    private var removalCoefficient = 0f

    // 单声道检测
    private var midEnergy = 0.0
    private var sideEnergy = 0.0
    private var analyzedFrames = 0L
    private var liveOk = true
    private var liveDecided = false

    private var out = FloatArray(0)
    private var pcmOut = ShortArray(0)
    private var pcm32Out = IntArray(0)
    private var outCount = 0

    // 这一块输出第一帧对应的输入帧序号（算歌曲时间交给串音参考）
    private var outFirstIndex = 0L

    // 这段流的尾巴补过零了没有。AudioProcessingPipeline 每轮都会再调一次 queueEndOfStream，
    // 每次都补就永远有新输出、永远不结束：播放器放着无尽的静音过了结尾也不切歌
    private var drained = false

    // 结尾补进去的零：算歌曲时间时接着往后数
    private var padded = 0L

    /** [RhythmAudioSink.handleBuffer]：这个缓冲开头的 pts（渲染器时间，含输出段偏移）。 */
    fun onSinkInput(presentationTimeUs: Long) {
        reportedPtsUs = presentationTimeUs
    }

    /** [RhythmAudioSink.setOutputStreamOffsetUs]：输出换到播放列表的下一项。 */
    fun onOutputStreamOffset(outputStreamOffsetUs: Long) {
        if (offsetUs == C.TIME_UNSET) {
            offsetUs = outputStreamOffsetUs
            previousOffsetUs = outputStreamOffsetUs
            offsetFromIndex = 0
        } else if (outputStreamOffsetUs != offsetUs) {
            previousOffsetUs = offsetUs
            offsetUs = outputStreamOffsetUs
            offsetFromIndex = totalIn
        }
        onNewStream()
    }

    /**
     * 只校验、不动正在用的状态：新格式要等下一次 flush 才生效（[BaseAudioProcessor] 的约定）。
     * 换格式时 DefaultAudioSink 先 configure、再按旧格式把上一首排空、最后才 flush，
     * 这里提前换掉帧长和缓冲区的话，排空那段就拿旧下标去读写新数组。
     */
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT &&
            encoding != C.ENCODING_PCM_24BIT &&
            encoding != C.ENCODING_PCM_32BIT &&
            encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    /**
     * 换上 flush 之后生效的格式。帧长跟采样率走（≤48kHz 2048、更高 4096），
     * 所有按帧长取模的下标都得一起归零：96kHz 停在 3952 的写位置拿到 2048 长的新数组上就越界（#144）。
     */
    private fun applyFormat(format: AudioProcessor.AudioFormat) {
        applied = format
        channels = format.channelCount
        rate = format.sampleRate
        encoding = format.encoding
        n = CenterExtractor.frameSize(rate)
        hop = n / 2
        extractor = CenterExtractor(n, rate)
        frameL = FloatArray(n)
        frameR = FloatArray(n)
        ola = FloatArray(n)
        accL = FloatArray(hop)
        accR = FloatArray(hop)
        historyL = FloatArray(n)
        historyR = FloatArray(n)
        pos = 0
        historyPos = 0
        fadeStep = 1f / (FADE_SECONDS * rate)
        stemStep = 1f / (STEM_FADE_SECONDS * rate)
        removalCoefficient = (1.0 - exp(-1.0 / (REMOVAL_SMOOTH_SECONDS * rate))).toFloat()
        // 声道数可能变了：单声道判定按新格式重来
        resetMonoDetection()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytesPerFrame = channels * bytesPerSample
        val frames = inputBuffer.remaining() / bytesPerFrame
        if (frames == 0) return
        syncAnchor()
        val supported = channels in 1..2
        // 伴唱没开、没在淡入淡出、也没接串音参考时整块直通，省掉逐样本读写环形缓冲和拷贝
        if (supported && !armed && !switching && fadeGain >= 1f &&
            !Karaoke.armed && Karaoke.outputTap == null
        ) {
            bypassed = true
            val output = replaceOutputBuffer(inputBuffer.remaining())
            output.put(inputBuffer)
            output.flip()
            totalIn += frames
            return
        }
        if (bypassed) {
            // 直通期间历史环形缓冲没更新，不能拿旧声音垫分析帧
            bypassed = false
            historyL.fill(0f)
            historyR.fill(0f)
            historyPos = 0
        }
        if (!supported) {
            // 多声道：不处理，原样交出去
            val output = replaceOutputBuffer(inputBuffer.remaining())
            output.put(inputBuffer)
            output.flip()
            totalIn += frames
            return
        }
        ensureOut(frames + n)
        outCount = 0
        val startPos = inputBuffer.position()
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        // 按编码和声道数外提分支，用顺序视图一次读完，循环里不再逐样本判断和走 ByteBuffer 元素 API
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> {
                val input = inputBuffer.asFloatBuffer()
                if (channels == 2) {
                    for (i in 0 until frames) pushSample(input.get(), input.get())
                } else {
                    for (i in 0 until frames) {
                        val l = input.get()
                        pushSample(l, l)
                    }
                }
            }
            C.ENCODING_PCM_24BIT -> {
                if (channels == 2) {
                    for (i in 0 until frames) {
                        val at = startPos + i * 6
                        pushSample(readPcm24(inputBuffer, at), readPcm24(inputBuffer, at + 3))
                    }
                } else {
                    for (i in 0 until frames) {
                        val l = readPcm24(inputBuffer, startPos + i * 3)
                        pushSample(l, l)
                    }
                }
            }
            C.ENCODING_PCM_32BIT -> {
                val input = inputBuffer.asIntBuffer()
                if (channels == 2) {
                    for (i in 0 until frames) pushSample(input.get() / 2147483648f, input.get() / 2147483648f)
                } else {
                    for (i in 0 until frames) {
                        val l = input.get() / 2147483648f
                        pushSample(l, l)
                    }
                }
            }
            else -> {
                val input = inputBuffer.asShortBuffer()
                if (channels == 2) {
                    for (i in 0 until frames) pushSample(input.get() / 32768f, input.get() / 32768f)
                } else {
                    for (i in 0 until frames) {
                        val l = input.get() / 32768f
                        pushSample(l, l)
                    }
                }
            }
        }
        inputBuffer.position(startPos + frames * bytesPerFrame)
        writeOutput()
    }

    override fun onQueueEndOfStream() {
        if (drained || !armed || channels !in 1..2) return
        drained = true
        // 管线里还压着 n − hop + pos 帧真实声音，补零把它们推出来
        val pending = n - hop + pos
        ensureOut(pending + n)
        outCount = 0
        while (outCount < pending) pushSample(0f, 0f, countInput = false)
        outCount = pending
        writeOutput()
    }

    override fun onFlush() {
        val format = inputAudioFormat
        if (format != AudioProcessor.AudioFormat.NOT_SET && format != applied) applyFormat(format)
        drained = false
        padded = 0
        anchorPtsUs = C.TIME_UNSET
        seenPtsUs = C.TIME_UNSET
        historyL.fill(0f)
        historyR.fill(0f)
        historyPos = 0
        pos = 0
        if (armed) {
            resetPipeline(fromHistory = false)
            // 跳转后从静音缓缓起来
            fadeGain = 0f
        }
    }

    override fun onReset() {
        drained = false
        padded = 0
        armed = false
        switching = false
        fadeGain = 1f
        reportedPtsUs = C.TIME_UNSET
        seenPtsUs = C.TIME_UNSET
        anchorPtsUs = C.TIME_UNSET
        offsetUs = C.TIME_UNSET
        totalIn = 0
        accMix = 0f
        removal = 0f
        pos = 0
        historyPos = 0
        historyL.fill(0f)
        historyR.fill(0f)
        // reset 之后下一次 configure + flush 一定重新套格式，哪怕和之前一样
        applied = AudioProcessor.AudioFormat.NOT_SET
        onNewStream()
    }

    private fun onNewStream() {
        // 上一首的伴奏不能淡进这一首
        playing = null
        accMix = 0f
        resetMonoDetection()
        // 无缝接歌时渲染器先于界面换到下一首：等服务报上新歌再认人声轨，免得把上一首的人声减到这首上
        stemHold = !Karaoke.slotChangedWithin(source, STEM_HOLD_GRACE_MS)
        holdGeneration = Karaoke.slotGeneration(source)
    }

    private fun resetMonoDetection() {
        midEnergy = 0.0
        sideEnergy = 0.0
        analyzedFrames = 0
        liveOk = channels == 2
        liveDecided = channels != 2
        if (channels == 1) Karaoke.reportLive(source, false)
    }

    private fun syncAnchor() {
        val reported = reportedPtsUs
        if (reported == C.TIME_UNSET || reported == seenPtsUs) return
        seenPtsUs = reported
        val anchor = anchorPtsUs
        if (anchor == C.TIME_UNSET || rate == 0) {
            anchorPtsUs = reported
            anchorIndex = totalIn
            return
        }
        val expected = anchor + (totalIn - anchorIndex) * 1_000_000L / rate
        if (abs(reported - expected) > RESYNC_US) {
            anchorPtsUs = reported
            anchorIndex = totalIn
        }
    }

    /** 第 [index] 个输入帧对应的歌曲时间（微秒）；还没对上 pts 时返回 [C.TIME_UNSET]。 */
    private fun songTimeUs(index: Long): Long {
        val anchor = anchorPtsUs
        if (anchor == C.TIME_UNSET) return C.TIME_UNSET
        val pts = anchor + (index - anchorIndex) * 1_000_000L / rate
        return pts - streamOffsetUs(index)
    }

    /**
     * 第 [index] 个输入帧在歌曲里是第几帧（按输入采样率）；还没对上 pts 时返回 [Long.MIN_VALUE]。
     * pts 那一部分取整到整帧，之后按采样数精确往后数：同采样率的伴奏轨逐样本取，不插值。
     */
    private fun songFrame(index: Long): Long {
        val anchor = anchorPtsUs
        if (anchor == C.TIME_UNSET) return Long.MIN_VALUE
        val start = Math.round((anchor - streamOffsetUs(index)) * rate / 1_000_000.0)
        return start + (index - anchorIndex)
    }

    private fun streamOffsetUs(index: Long): Long = when {
        offsetUs == C.TIME_UNSET -> 0L
        index >= offsetFromIndex -> offsetUs
        else -> previousOffsetUs
    }

    private fun pushSample(l: Float, r: Float, countInput: Boolean = true) {
        if (countInput) {
            historyL[historyPos] = l
            historyR[historyPos] = r
            historyPos++
            if (historyPos == n) historyPos = 0
        }
        val want = Karaoke.armed
        if (!armed) {
            if (want != switching) switching = want
            if (switching) {
                fadeGain -= fadeStep
                if (fadeGain <= 0f) {
                    fadeGain = 0f
                    armed = true
                    switching = false
                    resetPipeline(fromHistory = true)
                    removal = 0f
                }
            } else if (fadeGain < 1f) {
                fadeGain = (fadeGain + fadeStep).coerceAtMost(1f)
            }
            emit(l * fadeGain, r * fadeGain, totalIn)
            if (countInput) totalIn++
            return
        }
        if (countInput) totalIn++ else padded++
        frameL[n - hop + pos] = l
        frameR[n - hop + pos] = r
        pos++
        if (pos == hop) processFrame()
    }

    private fun resetPipeline(fromHistory: Boolean) {
        pos = 0
        ola.fill(0f)
        extractor?.reset()
        if (fromHistory) {
            // 最近 n − hop 帧垫进分析帧的前段（新样本从 n − hop 开始写）
            val keep = n - hop
            for (k in 0 until keep) {
                val h = (historyPos - keep + k + n) % n
                frameL[k] = historyL[h]
                frameR[k] = historyR[h]
            }
            for (k in keep until n) {
                frameL[k] = 0f
                frameR[k] = 0f
            }
        } else {
            frameL.fill(0f)
            frameR.fill(0f)
        }
    }

    private fun processFrame() {
        val firstIndex = totalIn + padded - n
        val accNow = Karaoke.accompanimentFor(source)?.takeIf { !holdStem() }
        if (accNow != null) playing = accNow
        val accTarget = if (accNow != null) 1f else 0f
        val needLive = liveOk && (accMix < 1f || accTarget < 1f)
        if (needLive) analyzeCenter()
        val timeUs = songTimeUs(firstIndex)
        val asked = if (timeUs == C.TIME_UNSET) 0f else Karaoke.removalAt(timeUs / 1000)
        // 对不上原曲的伴奏版只有原曲 / 伴奏版两档
        val target = if (accNow != null && !accNow.aligned) (if (asked >= 0.5f) 1f else 0f) else asked
        val acc = playing?.track
        val stereoAcc = acc != null && acc.channels >= 2
        val baseFrame = songFrame(firstIndex)
        // 伴奏轨的帧位置：同采样率时就是歌曲帧号，不同时按比例换算（三次插值）
        val step = if (acc == null || acc.sampleRate == rate) 1.0 else acc.sampleRate.toDouble() / rate
        // 整跳步先把伴奏取样到连续数组，避免混音循环里逐样本做越界检查和插值
        val accReady = acc != null && baseFrame != Long.MIN_VALUE
        val accFrom = if (baseFrame < 0L) (-baseFrame).coerceAtMost(hop.toLong()).toInt() else 0
        if (accReady && acc != null) acc.readStereoAt(baseFrame, step, accL, accR, hop)
        val want = Karaoke.armed
        for (m in 0 until hop) {
            accMix = when {
                accMix < accTarget -> (accMix + stemStep).coerceAtMost(1f)
                accMix > accTarget -> (accMix - stemStep).coerceAtLeast(0f)
                else -> accMix
            }
            removal += (target - removal) * removalCoefficient
            if (!want) {
                fadeGain -= fadeStep
            } else if (fadeGain < 1f) {
                fadeGain = (fadeGain + fadeStep).coerceAtMost(1f)
            }
            val g = fadeGain.coerceAtLeast(0f)
            val live = if (needLive) ola[m] else 0f
            val fl = frameL[m]
            val fr = frameR[m]
            var outL = fl - removal * live
            var outR = fr - removal * live
            if (accMix > 0f && accReady && m >= accFrom) {
                var aL = accL[m]
                var aR = if (stereoAcc) accR[m] else aL
                if (channels == 1) {
                    aL = (aL + aR) * 0.5f
                    aR = aL
                }
                // (1 − v) × 伴奏轨 + v × 原曲，再和消人声路线按 accMix 交叉淡化
                val dL = fl + removal * (aL - fl)
                val dR = fr + removal * (aR - fr)
                outL += (dL - outL) * accMix
                outR += (dR - outR) * accMix
            }
            emit(outL * g, outR * g, firstIndex + m)
        }
        if (accMix <= 0f && accNow == null) playing = null
        // 往前挪一个跳步
        System.arraycopy(frameL, hop, frameL, 0, n - hop)
        System.arraycopy(frameR, hop, frameR, 0, n - hop)
        System.arraycopy(ola, hop, ola, 0, n - hop)
        java.util.Arrays.fill(ola, n - hop, n, 0f)
        pos = 0
        if (!want && fadeGain <= 0f) {
            // 关掉伴唱：淡完了切回直通，从下一帧开始零延迟
            armed = false
            fadeGain = 0f
            accMix = 0f
            playing = null
            removal = 0f
        }
    }

    private fun holdStem(): Boolean {
        if (stemHold && Karaoke.slotGeneration(source) != holdGeneration) stemHold = false
        return stemHold
    }

    /** 估一帧的中置成分，合成后叠进 [ola]。 */
    private fun analyzeCenter() {
        val extractor = extractor ?: return
        extractor.analyze(frameL, frameR, ola)
        detectMono(extractor.mid, extractor.side)
    }

    private fun detectMono(mid: Double, side: Double) {
        if (liveDecided) return
        if (mid < 1e-6) return
        midEnergy += mid
        sideEnergy += side
        analyzedFrames++
        if (analyzedFrames * hop < MONO_DECIDE_SECONDS * rate) return
        val ok = sideEnergy > midEnergy * MONO_SIDE_RATIO
        liveDecided = true
        liveOk = ok
        Karaoke.reportLive(source, ok)
    }

    private fun ensureOut(frames: Int) {
        val need = frames * 2
        if (out.size < need) out = FloatArray(need)
    }

    private fun emit(l: Float, r: Float, index: Long) {
        if (outCount == 0) outFirstIndex = index
        val i = outCount * 2
        if (i + 1 >= out.size) out = out.copyOf(out.size * 2)
        out[i] = l
        out[i + 1] = r
        outCount++
    }

    private fun writeOutput() {
        val frames = outCount
        val samples = frames * channels
        val bytes = samples * bytesPerSample
        val output = replaceOutputBuffer(bytes)
        output.order(ByteOrder.LITTLE_ENDIAN)
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> {
                val floats = output.asFloatBuffer()
                if (channels == 2) {
                    floats.put(out, 0, frames * 2)
                } else {
                    for (i in 0 until frames) floats.put(out[i * 2])
                }
            }
            C.ENCODING_PCM_24BIT -> {
                if (channels == 2) {
                    for (i in 0 until frames) {
                        val j = i * 2
                        putPcm24(output, out[j])
                        putPcm24(output, out[j + 1])
                    }
                } else {
                    for (i in 0 until frames) putPcm24(output, out[i * 2])
                }
            }
            C.ENCODING_PCM_32BIT -> {
                if (pcm32Out.size < samples) pcm32Out = IntArray(samples)
                if (channels == 2) {
                    for (i in 0 until frames) {
                        val j = i * 2
                        pcm32Out[j] = toPcm32(out[j])
                        pcm32Out[j + 1] = toPcm32(out[j + 1])
                    }
                } else {
                    for (i in 0 until frames) pcm32Out[i] = toPcm32(out[i * 2])
                }
                output.asIntBuffer().put(pcm32Out, 0, samples)
            }
            else -> {
                if (pcmOut.size < samples) pcmOut = ShortArray(samples)
                if (channels == 2) {
                    for (i in 0 until frames) {
                        val j = i * 2
                        pcmOut[j] = toPcm16(out[j])
                        pcmOut[j + 1] = toPcm16(out[j + 1])
                    }
                } else {
                    for (i in 0 until frames) pcmOut[i] = toPcm16(out[i * 2])
                }
                output.asShortBuffer().put(pcmOut, 0, samples)
            }
        }
        output.position(bytes)
        output.flip()
        if (frames > 0 && rate > 0) {
            val time = songTimeUs(outFirstIndex)
            Karaoke.tapOutput(source, out, frames, rate, if (time == C.TIME_UNSET) Long.MIN_VALUE else time)
        }
    }

    private fun readPcm24(buffer: ByteBuffer, offset: Int): Float {
        val b0 = buffer.get(offset).toInt() and 0xff
        val b1 = buffer.get(offset + 1).toInt() and 0xff
        val b2 = buffer.get(offset + 2).toInt()
        val value = (b2 shl 16) or (b1 shl 8) or b0
        return value / 8388608f
    }

    private fun putPcm24(buffer: ByteBuffer, value: Float) {
        val v = (value.coerceIn(-1f, 1f) * 8388608f).roundToInt().coerceIn(-8388608, 8388607)
        buffer.put((v and 0xff).toByte())
        buffer.put(((v shr 8) and 0xff).toByte())
        buffer.put(((v shr 16) and 0xff).toByte())
    }

    private fun toPcm16(value: Float): Short =
        (value * 32768f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    private fun toPcm32(value: Float): Int =
        Math.round(value.coerceIn(-1f, 1f) * 2147483648.0)
            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    private fun pcmBytes(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_32BIT -> 4
        C.ENCODING_PCM_24BIT -> 3
        else -> 2
    }

    internal companion object {
        const val FADE_SECONDS = 0.008f
        const val STEM_FADE_SECONDS = 0.3f
        const val REMOVAL_SMOOTH_SECONDS = 0.08
        // pts 是按采样数推出来的，正常只差取整的几微秒；超过 2ms 就是跳转或断流，按新的重新对
        const val RESYNC_US = 2_000L
        const val STEM_HOLD_GRACE_MS = 2_000L
        const val MONO_DECIDE_SECONDS = 2L
        const val MONO_SIDE_RATIO = 1e-4
    }
}
