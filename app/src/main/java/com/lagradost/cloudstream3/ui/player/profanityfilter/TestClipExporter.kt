package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Renders the bundled test clip's audio with the current filter settings
 * applied (mute windows + dub clips mixed in) to a WAV file for sharing.
 * Diagnostic/testing aid; remove before final release.
 */
object TestClipExporter {

    fun export(context: Context): File? {
        val dir = File(context.cacheDir, "profanity-filter-test").apply { mkdirs() }
        val video = File(dir, "profanity_filter_test.mp4")
        if (!video.exists()) {
            val encoded = context.assets.open("profanity_filter_test.mp4.b64")
                .bufferedReader().use { it.readText() }
            video.writeBytes(Base64.decode(encoded, Base64.DEFAULT))
        }
        val srt = context.assets.open("profanity_filter_test.srt")
            .bufferedReader().use { it.readText() }
        val config = ProfanityDictionary.loadConfig(context)
        val regex = ProfanityDictionary.buildActiveRegex(context) ?: return null
        val intervals = SubtitleProfanityParser.parseAndFindMuteIntervals(
            srt, regex, SubtitleProfanityParser.SubtitleFormat.SRT,
            precise = config.preciseMuting
        )
        val (pcm, sampleRate, channels) = decodeToPcm(video) ?: return null
        // Apply mute windows (full silence in export; background-audio
        // suppression is a playback effect not reproduced here).
        for (interval in intervals) {
            val startFrame = (interval.startMs * sampleRate / 1000).toInt()
            val endFrame = (interval.endMs * sampleRate / 1000).toInt()
            val fadeFrames = sampleRate * 40 / 1000
            for (frame in startFrame until endFrame) {
                val edge = minOf(frame - startFrame, endFrame - 1 - frame)
                val gain = if (edge >= fadeFrames) 0f else 1f - edge.toFloat() / fadeFrames
                for (ch in 0 until channels) {
                    val idx = frame * channels + ch
                    if (idx in pcm.indices) pcm[idx] = (pcm[idx] * gain).toInt().toShort()
                }
            }
            if (config.dubReplacements) {
                mixDub(context, pcm, sampleRate, channels, interval)
            }
        }
        val out = File(
            context.getExternalFilesDir(null) ?: context.filesDir,
            "profanity-filter-test-edited.wav"
        )
        writeWav(out, pcm, sampleRate, channels)
        ProfanityLog.log(context, "exported edited test clip: ${intervals.size} mutes -> ${out.name}")
        // Also exercise the scrubbed-download transcode path on the bundled
        // clip so emulator CI proves it end to end.
        ScrubbedDownloader.recordIntervals(context, intervals)
        when (val scrubbed = ScrubbedDownloader.scrubFile(context, video)) {
            is ScrubbedDownloader.Result.Done ->
                ProfanityLog.log(context, "scrubbed test mp4: ${scrubbed.mutes} mutes -> ${scrubbed.file.name} ${scrubbed.file.length()} bytes")
            is ScrubbedDownloader.Result.Unsupported ->
                ProfanityLog.log(context, "scrubbed test mp4 unsupported: ${scrubbed.reason}")
            is ScrubbedDownloader.Result.Failed ->
                ProfanityLog.log(context, "scrubbed test mp4 failed: ${scrubbed.reason}")
        }
        return out
    }

    private fun mixDub(
        context: Context,
        pcm: ShortArray,
        sampleRate: Int,
        channels: Int,
        interval: SubtitleProfanityParser.MuteInterval
    ) {
        try {
            DubPlayer(context).prepare()
            val dubDir = File(context.cacheDir, "profanity-filter-dubs-v6")
            val root = dubRoot(interval.dubWord)
            val poolWords = DUB_POOLS[root] ?: listOfNotNull(SINGLE_WORD_MAP[root])
            val single = poolWords.map { File(dubDir, "orig_single_$it.mp3") }.filter { it.exists() }
            val candidates = single.ifEmpty {
                dubDir.listFiles { f ->
                    f.name.endsWith("_${interval.dubForm}.mp3") ||
                        (interval.dubForm == "base" && !f.name.contains("_"))
                }?.toList().orEmpty()
            }
            val clip = candidates.getOrNull(kotlin.math.abs(root.hashCode()) % maxOf(1, candidates.size)) ?: return
            val (dubPcm, dubRate, dubChannels) = decodeToPcm(clip) ?: return
            val dubFrames = dubPcm.size / dubChannels
            val windowFrames = ((interval.endMs - interval.startMs) * sampleRate / 1000).toInt()
            val dubOutFrames = dubFrames * sampleRate / dubRate
            // Center the dub on the estimated word position when known;
            // a whole-cue window would otherwise dub seconds late.
            val anchorMs = if (interval.dubAtMs in interval.startMs..interval.endMs) {
                interval.dubAtMs
            } else {
                (interval.startMs + interval.endMs) / 2
            }
            val startFrame = maxOf(
                (interval.startMs * sampleRate / 1000).toInt(),
                (anchorMs * sampleRate / 1000).toInt() - dubOutFrames / 2
            )
            // Normalize dub loudness toward dialogue level, fade edges.
            var sumSq = 0.0
            for (v in dubPcm) sumSq += v.toDouble() * v
            val rms = kotlin.math.sqrt(sumSq / maxOf(1, dubPcm.size))
            val dubGain = if (rms > 0) (1800.0 / rms).coerceIn(0.1, 0.6).toFloat() else 0.4f
            val fade = sampleRate * 25 / 1000
            // Clamp to frames remaining until interval end: an anchor near
            // the window end must not mix dub past it into clean speech
            // (peer review residual B).
            val framesToIntervalEnd =
                ((interval.endMs * sampleRate / 1000).toInt() - startFrame).coerceAtLeast(0)
            for (i in 0 until minOf(dubOutFrames, windowFrames, framesToIntervalEnd)) {
                val srcFrame = i * dubRate / sampleRate
                if (srcFrame >= dubFrames) break
                for (ch in 0 until channels) {
                    val srcCh = if (dubChannels == 1) 0 else minOf(ch, dubChannels - 1)
                    val idx = (startFrame + i) * channels + ch
                    if (idx !in pcm.indices) continue
                    val env = minOf(1f, minOf(i, dubOutFrames - 1 - i).toFloat() / fade)
                    val mixed = pcm[idx] + (dubPcm[srcFrame * dubChannels + srcCh] * dubGain * env).toInt()
                    pcm[idx] = mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
        } catch (e: Exception) {
            ProfanityLog.log(context, "dub mix failed: ${e.message}")
        }
    }

    private fun decodeToPcm(file: File): Triple<ShortArray, Int, Int>? {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        var track = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                track = i; format = f; break
            }
        }
        if (track < 0 || format == null) return null
        extractor.selectTrack(track)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()
        val out = ArrayList<Short>(sampleRate * channels * 45)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                val buf = codec.getOutputBuffer(outIdx)!!
                buf.order(ByteOrder.LITTLE_ENDIAN)
                val shorts = buf.asShortBuffer()
                while (shorts.hasRemaining()) out.add(shorts.get())
                codec.releaseOutputBuffer(outIdx, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
        codec.stop(); codec.release(); extractor.release()
        return Triple(out.toShortArray(), sampleRate, channels)
    }

    private fun writeWav(file: File, pcm: ShortArray, sampleRate: Int, channels: Int) {
        val dataSize = pcm.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + dataSize)
            put("WAVE".toByteArray()); put("fmt ".toByteArray())
            putInt(16); putShort(1); putShort(channels.toShort())
            putInt(sampleRate); putInt(sampleRate * channels * 2)
            putShort((channels * 2).toShort()); putShort(16)
            put("data".toByteArray()); putInt(dataSize)
        }
        file.outputStream().use { stream ->
            stream.write(header.array())
            val buf = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            buf.asShortBuffer().put(pcm)
            stream.write(buf.array())
        }
    }
}
