package com.lagradost.cloudstream3.ui.player.profanityfilter

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Keeps background music/effects audible while dialogue is muted.
 *
 * Movie/TV mixes put dialogue in the center: a dedicated center channel in
 * 5.1, or equally in left+right ("phantom center") in stereo. So instead of
 * silencing everything during a flagged window:
 * - 5.1 (6ch): the center channel is zeroed, everything else passes.
 * - Stereo (2ch): mid/side extraction — outputting (L-R) cancels anything
 *   mixed equally into both channels (dialogue) while stereo music/effects
 *   survive. Centered music content (bass, lead vocal) is reduced too;
 *   that is inherent to the trick.
 * - Mono (1ch): nothing to separate, output is silenced.
 *
 * [active] is flipped by [ProfanityMuteController] at mute-window edges.
 * A short per-frame ramp avoids clicks at the transitions.
 */
object DialogueSuppressor {
    @Volatile
    var active: Boolean = false
}

@OptIn(UnstableApi::class)
class DialogueSuppressorProcessor : AudioProcessor {

    private var format = AudioFormat.NOT_SET
    private var isFloat = false
    private var channelCount = 2
    private var sampleRate = 44100

    // 0 = passthrough, 1 = fully suppressed; ramped per frame.
    private var mix = 0f

    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return inputAudioFormat
        }
        format = inputAudioFormat
        isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        channelCount = inputAudioFormat.channelCount
        sampleRate = inputAudioFormat.sampleRate
        mix = 0f
        return inputAudioFormat
    }

    override fun isActive(): Boolean =
        format != AudioFormat.NOT_SET &&
            (format.encoding == C.ENCODING_PCM_16BIT || format.encoding == C.ENCODING_PCM_FLOAT)

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val remaining = inputBuffer.remaining()
        val out = replaceOutputBuffer(remaining)
        val target = if (DialogueSuppressor.active) 1f else 0f
        if (mix == 0f && target == 0f) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        val bytesPerSample = if (isFloat) 4 else 2
        val frameCount = remaining / (channelCount * bytesPerSample)
        // ~80 ms ramp to avoid clicks/abrupt breaks.
        val step = 1f / (sampleRate * 0.08f).coerceAtLeast(1f)
        repeat(frameCount) {
            mix = when {
                mix < target -> minOf(target, mix + step)
                mix > target -> maxOf(target, mix - step)
                else -> mix
            }
            val frame = FloatArray(channelCount)
            for (ch in 0 until channelCount) {
                frame[ch] = if (isFloat) inputBuffer.getFloat() else inputBuffer.getShort() / 32768f
            }
            val suppressed = suppress(frame)
            for (ch in 0 until channelCount) {
                val sample = frame[ch] + (suppressed[ch] - frame[ch]) * mix
                if (isFloat) {
                    out.putFloat(sample.coerceIn(-1f, 1f))
                } else {
                    out.putShort((sample.coerceIn(-1f, 1f) * 32768f).toInt().toShort())
                }
            }
        }
        out.flip()
    }

    private fun suppress(frame: FloatArray): FloatArray {
        return when {
            channelCount == 1 -> floatArrayOf(0f)
            channelCount == 2 -> {
                val side = (frame[0] - frame[1]) * 0.75f
                floatArrayOf(side, -side)
            }
            else -> {
                // Multichannel: dialogue lives in the center channel (index 2
                // in 5.1/7.1 layouts). Zero it, keep the rest.
                val out = frame.copyOf()
                if (out.size > 2) out[2] = 0f
                out
            }
        }
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val out = outputBuffer
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        return out
    }

    override fun isEnded(): Boolean =
        inputEnded && outputBuffer === AudioProcessor.EMPTY_BUFFER

    @Suppress("OVERRIDE_DEPRECATION")
    override fun flush() {
        mix = if (DialogueSuppressor.active) 1f else 0f
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
    }

    override fun reset() {
        flush()
        format = AudioFormat.NOT_SET
        isFloat = false
    }

    private fun replaceOutputBuffer(size: Int): ByteBuffer {
        if (outputBuffer.capacity() < size) {
            outputBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        } else {
            outputBuffer.clear()
        }
        return outputBuffer
    }
}
