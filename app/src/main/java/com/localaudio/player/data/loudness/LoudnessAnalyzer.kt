package com.localaudio.player.data.loudness

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Decodes one audio source to PCM and computes BS.1770-style integrated loudness and a
 * conservative true-peak estimate.
 * The work is deliberately performed by LoudnessRepository's low-priority serial worker.
 */
class LoudnessAnalyzer(private val context: Context) {
    fun analyze(uri: Uri): Measurement? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        return try {
            checkInterrupted()
            extractor.setDataSource(context, uri, emptyMap())
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/", ignoreCase = true) == true
            } ?: return null
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(trackIndex)
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            decode(extractor, decoder, inputFormat)
        } catch (error: InterruptedException) {
            throw error
        } catch (_: Exception) {
            null
        } finally {
            decoder?.let { codec ->
                runCatching { codec.stop() }
                codec.release()
            }
            extractor.release()
        }
    }

    private fun decode(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        inputFormat: MediaFormat,
    ): Measurement? {
        val stats = PcmStats()
        stats.updateFormat(inputFormat)
        val bufferInfo = MediaCodec.BufferInfo()
        var inputEnded = false
        var outputEnded = false
        var outputFormat = inputFormat

        while (!outputEnded) {
            checkInterrupted()
            if (!inputEnded) {
                val inputIndex = decoder.dequeueInputBuffer(BUFFER_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val input = decoder.getInputBuffer(inputIndex)
                        ?: throw IllegalStateException("解码器输入缓冲区不可用")
                    input.clear()
                    val sampleSize = extractor.readSampleData(input, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputEnded = true
                    } else {
                        val presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                        decoder.queueInputBuffer(
                            inputIndex,
                            0,
                            sampleSize,
                            presentationTimeUs,
                            0,
                        )
                        extractor.advance()
                    }
                }
            }

            when (val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, BUFFER_TIMEOUT_US)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    outputFormat = decoder.outputFormat
                    stats.updateFormat(outputFormat)
                }
                else -> if (outputIndex >= 0) {
                    if (bufferInfo.size > 0 &&
                        bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    ) {
                        decoder.getOutputBuffer(outputIndex)?.let { output ->
                            consumeOutput(output, bufferInfo, outputFormat, stats)
                        }
                    }
                    decoder.releaseOutputBuffer(outputIndex, false)
                    outputEnded = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
        }
        return stats.finish()
    }

    private fun consumeOutput(
        output: ByteBuffer,
        info: MediaCodec.BufferInfo,
        format: MediaFormat,
        stats: PcmStats,
    ) {
        val start = info.offset.coerceIn(0, output.capacity())
        val end = (info.offset + info.size).coerceIn(start, output.capacity())
        if (end <= start) return
        val pcm = output.duplicate()
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                position(start)
                limit(end)
            }
        stats.consume(pcm, format)
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    data class Measurement(
        val integratedLufs: Float,
        val peak: Float,
    )

    private class PcmStats {
        private var sampleRate = DEFAULT_SAMPLE_RATE
        private var channelCount = DEFAULT_CHANNEL_COUNT
        private var encoding = AudioFormat.ENCODING_PCM_16BIT
        private var weightingFilters = Array(channelCount) { KWeightingFilter(sampleRate) }
        private var previousSamples = FloatArray(channelCount)
        private var hasPreviousSample = BooleanArray(channelCount)
        private var windowEnergies = DoubleArray(blockSizeFrames().toInt())
        private var windowStartIndex = 0
        private var windowFrameCount = 0
        private var windowEnergy = 0.0
        private var framesSinceWindow = 0
        private var hasRecordedWindow = false
        private val blockEnergies = ArrayList<Double>()
        private var observedFrames = 0L
        private var peak = 0f

        fun updateFormat(format: MediaFormat) {
            val newSampleRate = format.integerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
            val newChannelCount = format.integerOrDefault(
                MediaFormat.KEY_CHANNEL_COUNT,
                channelCount,
            ).coerceIn(1, MAX_CHANNELS)
            val newEncoding = format.integerOrDefault(
                MediaFormat.KEY_PCM_ENCODING,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (newSampleRate == sampleRate &&
                newChannelCount == channelCount &&
                newEncoding == encoding
            ) return
            sampleRate = newSampleRate.coerceAtLeast(1)
            channelCount = newChannelCount
            encoding = newEncoding
            weightingFilters = Array(channelCount) { KWeightingFilter(sampleRate) }
            previousSamples = FloatArray(channelCount)
            hasPreviousSample = BooleanArray(channelCount)
            resetWindow()
        }

        fun consume(buffer: ByteBuffer, format: MediaFormat) {
            updateFormat(format)
            val bytesPerSample = bytesPerSample(encoding)
            val frameBytes = bytesPerSample * channelCount
            if (frameBytes <= 0) return
            while (buffer.remaining() >= frameBytes) {
                var frameEnergy = 0.0
                repeat(channelCount) { channel ->
                    val sample = readSample(buffer, encoding)
                    updatePeak(sample, channel)
                    val weighted = weightingFilters[channel].process(sample.toDouble())
                    frameEnergy += weighted.toDouble() * weighted.toDouble()
                }
                addFrameEnergy(frameEnergy)
                observedFrames++
            }
        }

        fun finish(): Measurement? {
            if (observedFrames == 0L) return null
            finishPendingWindow()
            val absoluteGatedBlocks = blockEnergies.filter { it > ABSOLUTE_GATE_POWER }
            if (absoluteGatedBlocks.isEmpty()) {
                return Measurement(integratedLufs = SILENCE_LUFS, peak = peak.coerceIn(0f, 1f))
            }
            val absoluteGatedMeanSquare = absoluteGatedBlocks.average()
            val relativeGatePower = absoluteGatedMeanSquare * RELATIVE_GATE_RATIO
            val gatedBlocks = absoluteGatedBlocks.filter { it > relativeGatePower }
            val meanSquare = gatedBlocks.ifEmpty { absoluteGatedBlocks }.average()
            val lufs = if (meanSquare <= 0.0) {
                SILENCE_LUFS
            } else {
                (-0.691 + 10.0 * log10(meanSquare)).toFloat().coerceAtLeast(SILENCE_LUFS)
            }
            return Measurement(integratedLufs = lufs, peak = peak.coerceIn(0f, 1f))
        }

        private fun updatePeak(sample: Float, channel: Int) {
            peak = max(peak, abs(sample))
            if (hasPreviousSample[channel]) {
                val previous = previousSamples[channel]
                val difference = sample - previous
                repeat(TRUE_PEAK_OVERSAMPLE_FACTOR - 1) { step ->
                    val interpolated = previous + difference * (step + 1) / TRUE_PEAK_OVERSAMPLE_FACTOR
                    peak = max(peak, abs(interpolated))
                }
            } else {
                hasPreviousSample[channel] = true
            }
            previousSamples[channel] = sample
        }

        private fun addFrameEnergy(frameEnergy: Double) {
            if (windowFrameCount < windowEnergies.size) {
                val index = (windowStartIndex + windowFrameCount) % windowEnergies.size
                windowEnergies[index] = frameEnergy
                windowFrameCount++
                windowEnergy += frameEnergy
            } else {
                windowEnergy -= windowEnergies[windowStartIndex]
                windowEnergies[windowStartIndex] = frameEnergy
                windowEnergy += frameEnergy
                windowStartIndex = (windowStartIndex + 1) % windowEnergies.size
            }

            if (windowFrameCount == windowEnergies.size) {
                if (!hasRecordedWindow) {
                    recordWindow()
                    hasRecordedWindow = true
                } else {
                    framesSinceWindow++
                    if (framesSinceWindow >= hopSizeFrames()) recordWindow()
                }
            }
        }

        private fun recordWindow() {
            blockEnergies += windowEnergy / windowEnergies.size
            framesSinceWindow = 0
        }

        private fun finishPendingWindow() {
            if (windowFrameCount == 0 ||
                (windowFrameCount == windowEnergies.size && hasRecordedWindow)
            ) return
            blockEnergies += windowEnergy / windowFrameCount
        }

        private fun resetWindow() {
            windowEnergies = DoubleArray(blockSizeFrames().toInt())
            windowStartIndex = 0
            windowFrameCount = 0
            windowEnergy = 0.0
            framesSinceWindow = 0
            hasRecordedWindow = false
        }

        private fun blockSizeFrames(): Long = max(1L, sampleRate * BLOCK_DURATION_MS / 1_000L)

        private fun hopSizeFrames(): Int = max(1L, sampleRate * BLOCK_HOP_MS / 1_000L).toInt()

        private fun bytesPerSample(encoding: Int): Int = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            ENCODING_PCM_24BIT_PACKED -> 3
            ENCODING_PCM_32BIT -> 4
            else -> 2
        }

        private fun readSample(buffer: ByteBuffer, encoding: Int): Float = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT ->
                ((buffer.get().toInt() and 0xff) - 128) / 128f
            AudioFormat.ENCODING_PCM_FLOAT -> buffer.float.coerceIn(-1f, 1f)
            ENCODING_PCM_24BIT_PACKED -> {
                val value = (buffer.get().toInt() and 0xff) or
                    ((buffer.get().toInt() and 0xff) shl 8) or
                    (buffer.get().toInt() shl 16)
                value / 8_388_608f
            }
            ENCODING_PCM_32BIT -> buffer.int / 2_147_483_648f
            else -> buffer.short / 32_768f
        }

        private fun MediaFormat.integerOrDefault(key: String, default: Int): Int =
            if (containsKey(key)) getInteger(key) else default

        private class KWeightingFilter(sampleRate: Int) {
            private val highShelf = Biquad.highShelf(sampleRate)
            private val highPass = Biquad.highPass(sampleRate)

            fun process(sample: Double): Double = highPass.process(highShelf.process(sample))
        }

        private class Biquad(
            private val b0: Double,
            private val b1: Double,
            private val b2: Double,
            private val a1: Double,
            private val a2: Double,
        ) {
            private var input1 = 0.0
            private var input2 = 0.0
            private var output1 = 0.0
            private var output2 = 0.0

            fun process(input: Double): Double {
                val output = b0 * input +
                    b1 * input1 +
                    b2 * input2 -
                    a1 * output1 -
                    a2 * output2
                input2 = input1
                input1 = input
                output2 = output1
                output1 = output
                return output
            }

            companion object {
                fun highShelf(sampleRate: Int): Biquad {
                    val rate = sampleRate.toDouble().coerceAtLeast(MIN_SAMPLE_RATE.toDouble())
                    val frequency = minOf(HIGH_SHELF_FREQUENCY_HZ, rate * 0.45)
                    val k = tan(PI * frequency / rate)
                    val highGain = 10.0.pow(HIGH_SHELF_GAIN_DB / 20.0)
                    val bandGain = sqrt(highGain)
                    val a0 = 1.0 + k / HIGH_SHELF_Q + k * k
                    return Biquad(
                        b0 = (highGain + bandGain * k / HIGH_SHELF_Q + k * k) / a0,
                        b1 = 2.0 * (k * k - highGain) / a0,
                        b2 = (highGain - bandGain * k / HIGH_SHELF_Q + k * k) / a0,
                        a1 = 2.0 * (k * k - 1.0) / a0,
                        a2 = (1.0 - k / HIGH_SHELF_Q + k * k) / a0,
                    )
                }

                fun highPass(sampleRate: Int): Biquad {
                    val rate = sampleRate.toDouble().coerceAtLeast(MIN_SAMPLE_RATE.toDouble())
                    val frequency = minOf(RLB_HIGH_PASS_FREQUENCY_HZ, rate * 0.45)
                    val k = tan(PI * frequency / rate)
                    val a0 = 1.0 + k / RLB_HIGH_PASS_Q + k * k
                    return Biquad(
                        b0 = 1.0 / a0,
                        b1 = -2.0 / a0,
                        b2 = 1.0 / a0,
                        a1 = 2.0 * (k * k - 1.0) / a0,
                        a2 = (1.0 - k / RLB_HIGH_PASS_Q + k * k) / a0,
                    )
                }
            }
        }

        private companion object {
            const val DEFAULT_SAMPLE_RATE = 44_100
            const val DEFAULT_CHANNEL_COUNT = 2
            const val MAX_CHANNELS = 8
            const val BLOCK_DURATION_MS = 400L
            const val BLOCK_HOP_MS = 100L
            const val MIN_SAMPLE_RATE = 4_000
            const val HIGH_SHELF_FREQUENCY_HZ = 1_681.974450955533
            const val HIGH_SHELF_GAIN_DB = 3.999843853973347
            const val HIGH_SHELF_Q = 0.7071752369554196
            const val RLB_HIGH_PASS_FREQUENCY_HZ = 38.13547087602444
            const val RLB_HIGH_PASS_Q = 0.5003270373253953
            const val ABSOLUTE_GATE_POWER = 1.1724653e-7
            const val RELATIVE_GATE_RATIO = 0.1
            const val TRUE_PEAK_OVERSAMPLE_FACTOR = 4
            const val SILENCE_LUFS = -70f
            // AudioFormat.ENCODING_PCM_24BIT_PACKED (introduced in API 31) is 21.
            // Keep the literal here so the analyzer remains safe on the min SDK.
            const val ENCODING_PCM_24BIT_PACKED = 21
            const val ENCODING_PCM_32BIT = 22
        }
    }

    private companion object {
        const val BUFFER_TIMEOUT_US = 10_000L
    }
}
