package com.lagradost.cloudstream3.ui.player.profanityfilter

/**
 * Parses `.srt`, `.vtt`, and `.ass`/`.ssa` subtitles into timed cues, strips HTML/ASS formatting
 * tags, detects profanity with whole-word/root regex matching, applies configurable padding,
 * and merges overlapping mute windows.
 */
object SubtitleProfanityParser {

    enum class SubtitleFormat {
        AUTO,
        SRT,
        VTT,
        ASS
    }

    data class SubtitleCue(
        val startMs: Long,
        val endMs: Long,
        val text: String
    )

    data class MuteInterval(
        val startMs: Long,
        val endMs: Long
    )

    private val HTML_TAG_REGEX = Regex("<[^>]*>")
    private val ASS_TAG_REGEX = Regex("\\{[^}]*\\}")
    private val ASS_NEWLINE_REGEX = Regex("\\\\[Nnh]")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SRT_VTT_TIME_REGEX =
        Regex("""(?:(\d{1,2}):)?(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[,.](\d{1,3})""")
    private val ASS_TIME_REGEX = Regex("""(\d+):(\d{2}):(\d{2})[.:](\d{1,3})""")

    /**
     * Parses raw subtitle content into normalized [SubtitleCue] items.
     */
    fun parse(
        rawContent: String,
        formatHint: SubtitleFormat = SubtitleFormat.AUTO
    ): List<SubtitleCue> {
        val cleanedInput = rawContent.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        if (cleanedInput.isBlank()) return emptyList()

        val format = when (formatHint) {
            SubtitleFormat.AUTO -> detectFormat(cleanedInput)
            else -> formatHint
        }

        return when (format) {
            SubtitleFormat.ASS -> parseAss(cleanedInput)
            SubtitleFormat.VTT, SubtitleFormat.SRT, SubtitleFormat.AUTO -> parseSrtOrVtt(cleanedInput)
        }
    }

    /**
     * Infers [SubtitleFormat] from a filename, URL, or MIME type string.
     */
    fun formatFromHint(urlOrMime: String?): SubtitleFormat {
        // Match MIME types and file extensions only. A plain contains("ass") would
        // misfire on URLs/names containing that substring ("password", "asset", ...).
        val lower = urlOrMime?.lowercase()?.substringBefore('?')?.substringBefore('#')
            ?: return SubtitleFormat.AUTO
        return when {
            lower.contains("text/vtt") || lower.endsWith(".vtt") -> SubtitleFormat.VTT
            lower.contains("x-ssa") || lower.contains("x-ass") ||
                lower.contains("substation") ||
                lower.endsWith(".ass") || lower.endsWith(".ssa") -> SubtitleFormat.ASS
            lower.contains("subrip") || lower.endsWith(".srt") -> SubtitleFormat.SRT
            else -> SubtitleFormat.AUTO
        }
    }

    /**
     * Detects subtitle format directly from file header/content.
     */
    fun detectFormat(content: String): SubtitleFormat {
        val sample = content.take(1024)
        return when {
            sample.startsWith("WEBVTT", ignoreCase = true) -> SubtitleFormat.VTT
            sample.contains("[Script Info]", ignoreCase = true) ||
                sample.contains("Dialogue:", ignoreCase = true) -> SubtitleFormat.ASS
            else -> SubtitleFormat.SRT
        }
    }

    /**
     * Strips HTML tags (`<i>`, `<b>`, `<font>`), ASS override tags (`{\an8}`), ASS line breaks,
     * and common HTML entities, collapsing repeated whitespace.
     */
    fun stripFormattingTags(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw
            .replace(ASS_TAG_REGEX, " ")
            .replace(HTML_TAG_REGEX, " ")
            .replace(ASS_NEWLINE_REGEX, " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    /**
     * Scans parsed [cues] using [profanityRegex], adds [bufferMs] padding before start and after
     * end, and merges overlapping or adjacent mute intervals.
     */
    fun findMuteIntervals(
        cues: List<SubtitleCue>,
        profanityRegex: Regex?,
        bufferMs: Long = DEFAULT_BUFFER_MS
    ): List<MuteInterval> {
        if (profanityRegex == null || cues.isEmpty()) return emptyList()
        val safeBuffer = bufferMs.coerceAtLeast(0L)

        val rawMatches = ArrayList<MuteInterval>()
        for (cue in cues) {
            if (cue.endMs <= cue.startMs) continue
            val cleanText = stripFormattingTags(cue.text)
            if (cleanText.isEmpty()) continue
            if (profanityRegex.containsMatchIn(cleanText)) {
                rawMatches.add(
                    MuteInterval(
                        startMs = (cue.startMs - safeBuffer).coerceAtLeast(0L),
                        endMs = cue.endMs + safeBuffer
                    )
                )
            }
        }
        return mergeIntervals(rawMatches)
    }

    /**
     * Convenience method combining parsing + profanity matching + interval merging.
     */
    fun parseAndFindMuteIntervals(
        rawContent: String,
        profanityRegex: Regex?,
        formatHint: SubtitleFormat = SubtitleFormat.AUTO,
        bufferMs: Long = DEFAULT_BUFFER_MS
    ): List<MuteInterval> {
        if (profanityRegex == null || rawContent.isBlank()) return emptyList()
        val cues = parse(rawContent, formatHint)
        return findMuteIntervals(cues, profanityRegex, bufferMs)
    }

    /**
     * Sorts intervals by startMs and merges overlapping or contiguous ranges.
     */
    fun mergeIntervals(intervals: List<MuteInterval>): List<MuteInterval> {
        if (intervals.size <= 1) return intervals
        val sorted = intervals.sortedBy { it.startMs }
        val merged = ArrayList<MuteInterval>(sorted.size)
        var current = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.startMs <= current.endMs) {
                current = MuteInterval(
                    startMs = current.startMs,
                    endMs = maxOf(current.endMs, next.endMs)
                )
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    private fun parseSrtOrVtt(content: String): List<SubtitleCue> {
        val lines = content.split("\n")
        val cues = ArrayList<SubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val timeMatch = SRT_VTT_TIME_REGEX.find(line)
            if (timeMatch != null) {
                val startMs = toMillis(
                    hours = timeMatch.groupValues[1],
                    minutes = timeMatch.groupValues[2],
                    seconds = timeMatch.groupValues[3],
                    millis = timeMatch.groupValues[4]
                )
                val endMs = toMillis(
                    hours = timeMatch.groupValues[5],
                    minutes = timeMatch.groupValues[6],
                    seconds = timeMatch.groupValues[7],
                    millis = timeMatch.groupValues[8]
                )
                i++
                val textBuilder = StringBuilder()
                while (i < lines.size && lines[i].isNotBlank()) {
                    if (textBuilder.isNotEmpty()) textBuilder.append(' ')
                    textBuilder.append(lines[i].trim())
                    i++
                }
                val text = stripFormattingTags(textBuilder.toString())
                if (endMs > startMs && text.isNotEmpty()) {
                    cues.add(SubtitleCue(startMs, endMs, text))
                }
            } else {
                i++
            }
        }
        return cues
    }

    private fun parseAss(content: String): List<SubtitleCue> {
        val lines = content.split("\n")
        val cues = ArrayList<SubtitleCue>()
        var inEvents = false
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        var columnCount = 10

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.equals("[Events]", ignoreCase = true)) {
                inEvents = true
                continue
            }
            if (inEvents && line.startsWith("[") && line.endsWith("]")) {
                break
            }
            if (line.startsWith("Format:", ignoreCase = true) && (inEvents || line.contains("Text", true))) {
                val cols = line.substringAfter(":").split(",").map { it.trim().lowercase() }
                startIdx = cols.indexOf("start").takeIf { it >= 0 } ?: 1
                endIdx = cols.indexOf("end").takeIf { it >= 0 } ?: 2
                textIdx = cols.indexOf("text").takeIf { it >= 0 } ?: (cols.size - 1)
                columnCount = cols.size
                continue
            }
            if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val payload = line.substringAfter(":").trimStart()
                // Limit split to columnCount so commas inside dialogue text remain intact.
                val parts = payload.split(",", limit = columnCount)
                if (parts.size > maxOf(startIdx, endIdx, textIdx)) {
                    val startMs = parseAssTimestamp(parts[startIdx].trim())
                    val endMs = parseAssTimestamp(parts[endIdx].trim())
                    val text = stripFormattingTags(parts[textIdx])
                    if (startMs >= 0L && endMs > startMs && text.isNotEmpty()) {
                        cues.add(SubtitleCue(startMs, endMs, text))
                    }
                }
            }
        }
        return cues
    }

    private fun parseAssTimestamp(raw: String): Long {
        val match = ASS_TIME_REGEX.find(raw) ?: return -1L
        val h = match.groupValues[1].toLongOrNull() ?: return -1L
        val m = match.groupValues[2].toLongOrNull() ?: return -1L
        val s = match.groupValues[3].toLongOrNull() ?: return -1L
        val fracStr = match.groupValues[4]
        val ms = when (fracStr.length) {
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> fracStr.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms
    }

    private fun toMillis(hours: String, minutes: String, seconds: String, millis: String): Long {
        val h = hours.toLongOrNull() ?: 0L
        val m = minutes.toLongOrNull() ?: 0L
        val s = seconds.toLongOrNull() ?: 0L
        val ms = when (millis.length) {
            1 -> (millis.toLongOrNull() ?: 0L) * 100L
            2 -> (millis.toLongOrNull() ?: 0L) * 10L
            else -> millis.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms
    }

    const val DEFAULT_BUFFER_MS = 250L
}
