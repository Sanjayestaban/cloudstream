package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Download a scrubbed copy of the last played repo stream: video track
 * copied as-is, audio decoded, mute windows silenced with dub clips mixed
 * in, re-encoded to AAC and muxed into MP4.
 * v1: direct-file (VIDEO) streams only. HLS/DASH/torrent need segment
 * assembly and are reported unsupported instead of silently failing.
 */
object ScrubbedDownloader {

    private fun recordFile(context: Context) =
        File(context.filesDir, "profanity-filter-last-stream.json")

    fun recordStream(context: Context, name: String, url: String, type: String, headers: Map<String, String>) {
        try {
            val old = readRecord(context)
            val json = JSONObject()
                .put("name", name).put("url", url).put("type", type)
                .put("headers", JSONObject(headers))
                .put("intervals", old?.optJSONArray("intervals") ?: JSONArray())
            recordFile(context).writeText(json.toString())
        } catch (e: Exception) {
            ProfanityLog.log(context, "record stream failed: ${e.message}")
        }
    }

    fun recordIntervals(context: Context, intervals: List<SubtitleProfanityParser.MuteInterval>) {
        try {
            val json = readRecord(context) ?: JSONObject()
            val arr = JSONArray()
            for (i in intervals) arr.put(
                JSONObject().put("s", i.startMs).put("e", i.endMs)
                    .put("w", i.dubWord).put("f", i.dubForm).put("d", i.dubAtMs)
            )
            json.put("intervals", arr)
            recordFile(context).writeText(json.toString())
        } catch (e: Exception) {
            ProfanityLog.log(context, "record intervals failed: ${e.message}")
        }
    }

    private fun readRecord(context: Context): JSONObject? = try {
        val f = recordFile(context)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) { null }

    sealed class Result {
        data class Done(val file: File, val mutes: Int) : Result()
        data class Unsupported(val reason: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    fun downloadScrubbed(context: Context, onProgress: (String) -> Unit): Result {
        val record = readRecord(context)
            ?: return Result.Failed("No stream recorded yet - play something first")
        val url = record.optString("url")
        val type = record.optString("type")
        if (url.isBlank()) return Result.Failed("No stream recorded yet - play something first")
        if (type != "VIDEO") return Result.Unsupported(
            "Scrubbed download v1 supports direct-file streams only; this was $type (HLS/DASH/torrent coming later)"
        )
        val intervals = ArrayList<SubtitleProfanityParser.MuteInterval>()
        val arr = record.optJSONArray("intervals") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            intervals.add(
                SubtitleProfanityParser.MuteInterval(
                    o.optLong("s"), o.optLong("e"), o.optString("f", "base"), o.optString("w"), o.optLong("d", -1L)
                )
            )
        }
        return try {
            onProgress("Downloading stream...")
            val headers = HashMap<String, String>()
            record.optJSONObject("headers")?.let { h ->
                h.keys().forEach { headers[it] = h.optString(it) }
            }
            val source = File(context.cacheDir, "scrubbed-source.mp4")
            download(url, headers, source)
            onProgress("Scrubbing audio (${intervals.size} mutes)...")
            val out = File(
                context.getExternalFilesDir(null) ?: context.filesDir,
                "scrubbed-${System.currentTimeMillis() / 1000}.mp4"
            )
            transcode(context, source, out, intervals)
            source.delete()
            ProfanityLog.log(context, "scrubbed download done: ${intervals.size} mutes -> ${out.name}")
            Result.Done(out, intervals.size)
        } catch (e: Exception) {
            ProfanityLog.log(context, "scrubbed download failed: ${e.message}")
            Result.Failed(e.message ?: "download failed")
        }
    }

    /** Scrub an already-downloaded file (existing Download button flow). */
    fun scrubFile(context: Context, source: File): Result {
        val record = readRecord(context)
        val intervals = ArrayList<SubtitleProfanityParser.MuteInterval>()
        val arr = record?.optJSONArray("intervals") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            intervals.add(SubtitleProfanityParser.MuteInterval(
                o.optLong("s"), o.optLong("e"), o.optString("f", "base"), o.optString("w"), o.optLong("d", -1L)))
        }
        if (intervals.isEmpty()) return Result.Failed("No mute windows recorded - play it once with subtitles first")
        return try {
            val out = File(context.getExternalFilesDir(null) ?: context.filesDir,
                "scrubbed-" + source.nameWithoutExtension + ".mp4")
            transcode(context, source, out, intervals)
            Result.Done(out, intervals.size)
        } catch (e: Exception) { Result.Failed(e.message ?: "scrub failed") }
    }

    private fun download(url: String, headers: Map<String, String>, dest: File) {
        var current = url
        repeat(6) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            val code = conn.responseCode
            if (code in 300..399) {
                current = conn.getHeaderField("Location") ?: throw Exception("redirect without location")
                conn.disconnect()
                return@repeat
            }
            if (code !in 200..299) throw Exception("HTTP $code downloading stream")
            conn.inputStream.use { input ->
                dest.outputStream().use { input.copyTo(it, 256 * 1024) }
            }
            conn.disconnect()
            return
        }
        throw Exception("too many redirects")
    }

    private fun transcode(
        context: Context,
        source: File,
        out: File,
        intervals: List<SubtitleProfanityParser.MuteInterval>
    ) {
        val extractor = MediaExtractor()
        extractor.setDataSource(source.absolutePath)
        var videoTrack = -1
        var audioTrack = -1
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrack < 0) { videoTrack = i; videoFormat = f }
            if (mime.startsWith("audio/") && audioTrack < 0) { audioTrack = i; audioFormat = f }
        }
        require(audioTrack >= 0 && audioFormat != null) { "no audio track in stream" }
        val sampleRate = audioFormat!!.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)

        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxVideo = -1
        if (videoTrack >= 0 && videoFormat != null) muxVideo = muxer.addTrack(videoFormat)
        val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()

        val decoder = MediaCodec.createDecoderByType(audioFormat.getString(MediaFormat.KEY_MIME)!!)
        decoder.configure(audioFormat, null, null, 0)
        decoder.start()

        var muxAudio = -1
        var muxStarted = false
        val info = MediaCodec.BufferInfo()
        val dubCache = HashMap<String, Triple<ShortArray, Int, Int>?>()
        var framePos = 0L // PCM frames written so far

        fun startMuxerIfReady() {
            if (!muxStarted && muxAudio >= 0) { muxer.start(); muxStarted = true }
        }
        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) {
                val idx = encoder.dequeueInputBuffer(10_000)
                if (idx >= 0) encoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            while (true) {
                val idx = encoder.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxAudio = muxer.addTrack(encoder.outputFormat)
                        startMuxerIfReady()
                    }
                    idx >= 0 -> {
                        val buf = encoder.getOutputBuffer(idx)!!
                        if (info.size > 0 && muxStarted) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            muxer.writeSampleData(muxAudio, buf, info)
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        encoder.releaseOutputBuffer(idx, false)
                        if (eos) return
                    }
                    else -> return
                }
            }
        }

        // Pass 1: copy video samples.
        if (videoTrack >= 0) {
            // Muxer cannot start until encoder format known; feed a silent
            // audio chunk first to force format, then copy video, then audio.
            feedPcm(encoder, ShortArray(sampleRate / 10 * channels), sampleRate, channels, 0)
            drainEncoder(false)
            extractor.selectTrack(videoTrack)
            val buf = ByteBuffer.allocate(1024 * 1024)
            while (true) {
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                val sampleInfo = MediaCodec.BufferInfo().apply {
                    offset = 0; this.size = size
                    presentationTimeUs = extractor.sampleTime
                    flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                        MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                }
                if (muxStarted && muxVideo >= 0) muxer.writeSampleData(muxVideo, buf, sampleInfo)
                extractor.advance()
            }
            extractor.unselectTrack(videoTrack)
        }

        // Pass 2: decode audio, scrub, encode.
        extractor.selectTrack(audioTrack)
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val idx = decoder.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val buf = decoder.getInputBuffer(idx)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                val buf = decoder.getOutputBuffer(outIdx)!!
                buf.order(ByteOrder.LITTLE_ENDIAN)
                val shorts = ShortArray(info.size / 2)
                buf.asShortBuffer().get(shorts)
                scrubChunk(context, shorts, channels, sampleRate, framePos, intervals, dubCache)
                framePos += shorts.size / channels
                feedPcm(encoder, shorts, sampleRate, channels, framePos - shorts.size / channels)
                drainEncoder(false)
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                decoder.releaseOutputBuffer(outIdx, false)
                if (eos) outputDone = true
            }
        }
        drainEncoder(true)
        decoder.stop(); decoder.release()
        encoder.stop(); encoder.release()
        if (muxStarted) muxer.stop()
        muxer.release()
        extractor.release()
    }

    private fun feedPcm(encoder: MediaCodec, pcm: ShortArray, sampleRate: Int, channels: Int, startFrame: Long) {
        var offset = 0
        while (offset < pcm.size) {
            val idx = encoder.dequeueInputBuffer(10_000)
            if (idx < 0) continue
            val buf = encoder.getInputBuffer(idx)!!
            buf.clear()
            val maxShorts = buf.capacity() / 2
            val count = minOf(maxShorts, pcm.size - offset)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            buf.asShortBuffer().put(pcm, offset, count)
            val ptsUs = (startFrame + offset / channels) * 1_000_000L / sampleRate
            encoder.queueInputBuffer(idx, 0, count * 2, ptsUs, 0)
            offset += count
        }
    }

    private fun scrubChunk(
        context: Context,
        pcm: ShortArray,
        channels: Int,
        sampleRate: Int,
        startFrame: Long,
        intervals: List<SubtitleProfanityParser.MuteInterval>,
        dubCache: HashMap<String, Triple<ShortArray, Int, Int>?>
    ) {
        val frames = pcm.size / channels
        val chunkStartMs = startFrame * 1000 / sampleRate
        val chunkEndMs = (startFrame + frames) * 1000 / sampleRate
        for (interval in intervals) {
            if (interval.endMs < chunkStartMs || interval.startMs > chunkEndMs) continue
            val from = maxOf(0L, interval.startMs * sampleRate / 1000 - startFrame).toInt()
            val to = minOf(frames.toLong(), interval.endMs * sampleRate / 1000 - startFrame).toInt()
            for (f in from until to) for (ch in 0 until channels) pcm[f * channels + ch] = 0
            // Mix dub clip centered on the estimated word position when
            // known, else aligned to interval start — same centering as
            // the exporter (peer review residual C). The from..to loop
            // below only touches interval frames, so a centered dub never
            // spills into clean speech.
            val dub = dubCache.getOrPut(interval.dubWord) { loadDub(context, interval) } ?: continue
            val (dubPcm, dubRate, dubChannels) = dub
            val dubFrames = dubPcm.size / dubChannels
            val dubAnchorMs = if (interval.dubAtMs in interval.startMs..interval.endMs) {
                interval.dubAtMs
            } else interval.startMs
            val dubOutFrames = dubFrames.toLong() * sampleRate / dubRate
            val intervalStartFrame = dubAnchorMs * sampleRate / 1000 - dubOutFrames / 2
            for (f in from until to) {
                val posInInterval = (startFrame + f - intervalStartFrame).toInt()
                val srcFrame = posInInterval * dubRate / sampleRate
                if (srcFrame < 0 || srcFrame >= dubFrames) continue
                for (ch in 0 until channels) {
                    val srcCh = if (dubChannels == 1) 0 else minOf(ch, dubChannels - 1)
                    val mixed = pcm[f * channels + ch] + (dubPcm[srcFrame * dubChannels + srcCh] * 0.4f).toInt()
                    pcm[f * channels + ch] =
                        mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
        }
    }

    private fun loadDub(
        context: Context,
        interval: SubtitleProfanityParser.MuteInterval
    ): Triple<ShortArray, Int, Int>? {
        return try {
            DubPlayer(context).prepare()
            val dubDir = File(context.cacheDir, "profanity-filter-dubs-v6")
            val root = dubRoot(interval.dubWord)
            val poolWords = DUB_POOLS[root] ?: listOfNotNull(SINGLE_WORD_MAP[root])
            val clip = poolWords.map { File(dubDir, "orig_single_$it.mp3") }
                .firstOrNull { it.exists() } ?: return null
            decodeClip(clip)
        } catch (e: Exception) { null }
    }

    private fun decodeClip(file: File): Triple<ShortArray, Int, Int>? {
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
        if (track < 0 || format == null) { extractor.release(); return null }
        extractor.selectTrack(track)
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        val out = ArrayList<Short>()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val buf = codec.getInputBuffer(idx)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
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
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(outIdx, false)
                if (eos) outputDone = true
            }
        }
        codec.stop(); codec.release(); extractor.release()
        return Triple(out.toShortArray(), sampleRate, channels)
    }
}
