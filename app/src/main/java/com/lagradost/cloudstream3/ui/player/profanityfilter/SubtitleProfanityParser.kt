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
        val endMs: Long,
        /** Grammatical form of the flagged word: base, ing, ed, or er. */
        val dubForm: String = "base",
        /** Original flagged word, for deterministic dub selection. */
        val dubWord: String = "",
        /**
         * Estimated start of the flagged word itself. The mute window may be
         * the whole cue (long cues mute whole so estimates cannot leak), but
         * the dub should still land where the word was spoken, not at the
         * window start/center. -1 = unknown, fall back to window start.
         */
        val dubAtMs: Long = -1L
    )

    private fun dubFormOf(matchedText: String): String {
        val word = matchedText.lowercase().trim().split(Regex("\\s+")).last()
        return when {
            // Long words (motherfucker) get viseme-matched multi-syllable dubs.
            word.length >= 10 && word.endsWith("ing") -> "longing"
            word.length >= 10 -> "long"
            word.endsWith("ing") -> "ing"
            word.endsWith("ed") -> "ed"
            word.endsWith("ers") || word.endsWith("er") -> "er"
            else -> "base"
        }
    }

    private val HTML_TAG_REGEX = Regex("<[^>]*>")
    private val ASS_TAG_REGEX = Regex("\\{[^}]*\\}")
    private val ASS_NEWLINE_REGEX = Regex("\\\\[Nnh]")
    private val WHITESPACE_REGEX = Regex("\\s+")
    // SDH sound descriptions: [door slams], [cursing], (laughs), ♪ lyrics ♪ markers.
    // These describe audio, they are not spoken words at that moment.
    private val SDH_BRACKET_REGEX = Regex("\\[[^\\]]*\\]")
    private val SDH_PAREN_REGEX = Regex("\\([^)]*\\)")
    private val MUSIC_NOTE_REGEX = Regex("[♪♫]")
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
     * Removes SDH sound descriptions (`[door slams]`, `(laughs)`, music notes)
     * so descriptions like "[cursing]" never trigger a mute on their own.
     * Parenthesized text is only removed when it looks like a description
     * (short, no sentence punctuation), so real dialogue in parentheses
     * is still scanned.
     */
    fun stripSdhDescriptions(text: String, profanityRegex: Regex? = null): String {
        if (text.isEmpty()) return ""
        val withoutBrackets = SDH_BRACKET_REGEX.replace(text) { match ->
            val inner = match.value.removeSurrounding("[", "]").trim()
            // "[fuck]" is dialogue, not a description: keep it for matching.
            if (profanityRegex?.containsMatchIn(inner) == true) " $inner " else " "
        }
        val withoutParens = SDH_PAREN_REGEX.replace(withoutBrackets) { match ->
            val inner = match.value.removeSurrounding("(", ")").trim()
            val looksLikeDescription = inner.length <= 40 &&
                !inner.contains('.') && !inner.contains('!') && !inner.contains('?')
            if (looksLikeDescription) " " else match.value
        }
        return withoutParens
            .replace(MUSIC_NOTE_REGEX, " ")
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
        bufferMs: Long = DEFAULT_BUFFER_MS,
        precise: Boolean = false
    ): List<MuteInterval> {
        if (profanityRegex == null || cues.isEmpty()) return emptyList()
        val safeBuffer = bufferMs.coerceAtLeast(0L)

        val rawMatches = ArrayList<MuteInterval>()
        for (cue in cues) {
            if (cue.endMs <= cue.startMs) continue
            // YouTube auto-captions censor profanity as "[ __ ]"; turn that
            // marker into a matchable token before SDH stripping removes it.
            val uncensored = cue.text.replace(Regex("""\[\s*(?:_[\s_]*|expletive|profanity|censored)\s*\]|\b\w\*{2,}\w*|(?<!\w)_{3,}(?!\w)""", RegexOption.IGNORE_CASE), " fuck ")
            val cleanText = stripSdhDescriptions(stripFormattingTags(uncensored), profanityRegex)
            if (cleanText.isEmpty()) continue
            val matches = profanityRegex.findAll(cleanText).toList()
            if (matches.isEmpty()) continue
            val durationMs = cue.endMs - cue.startMs
            if (precise && durationMs > MAX_PRECISE_CUE_MS) {
                // Long cue: whole-cue muting cuts clean dialogue in the
                // other sentences of the cue. Split at sentence/clause
                // boundaries and mute only the segment containing each
                // flagged word, with a pad that grows with segment length
                // because position estimates drift more over longer spans.
                // A segment with no boundary to split at (one long run-on)
                // still mutes whole, and the live rendered-cue fallback
                // remains as a safety net if an estimate misses.
                val segments = segmentRanges(cleanText)
                val uncertaintyMs = minOf(SEGMENT_UNCERTAINTY_MAX_MS, durationMs / 10)
                for (match in matches) {
                    val segment = segments.firstOrNull { match.range.first in it }
                        ?: (0 until cleanText.length)
                    val segStartMs = cue.startMs +
                        (durationMs * segment.first.toDouble() / cleanText.length).toLong()
                    val segEndMs = cue.startMs +
                        (durationMs * (segment.last + 1).toDouble() / cleanText.length).toLong()
                    val segDurationMs = segEndMs - segStartMs
                    val estStart = cue.startMs +
                        (durationMs * match.range.first.toDouble() / cleanText.length).toLong()
                    val estEnd = cue.startMs +
                        (durationMs * (match.range.last + 1).toDouble() / cleanText.length).toLong()
                    val windowStart: Long
                    val windowEnd: Long
                    if (segDurationMs > MAX_PRECISE_SEGMENT_MS) {
                        windowStart = segStartMs - safeBuffer - uncertaintyMs - LEAD_PAD_EXTRA_MS
                        windowEnd = segEndMs + safeBuffer + uncertaintyMs
                    } else {
                        val padMs = maxOf(
                            safeBuffer,
                            minOf(SEGMENT_PAD_MAX_MS, (segDurationMs * SEGMENT_PAD_FRACTION).toLong())
                        )
                        // Asymmetric lead pad: Revyl Superbad 2026-12-31 showed
                        // original-then-dub (word onset before window start);
                        // estimation/sync error leaks at the front, so start
                        // earlier than the trail pad. Dub anchor unchanged.
                        // Total lead is capped: Revyl litmus 2026-12-31 showed
                        // pad+extra (~1078ms) swallowing clean lead-in words,
                        // and the rendered-cue fallback now covers a window
                        // that still starts after the word, so excess lead
                        // only cuts clean dialogue.
                        windowStart = maxOf(
                            estStart - padMs - LEAD_PAD_EXTRA_MS,
                            segStartMs - safeBuffer - uncertaintyMs - LEAD_PAD_EXTRA_MS,
                            estStart - TOTAL_LEAD_MAX_MS
                        )
                        // Trail pad capped too: Revyl litmus 2027-01-01
                        // (lead-cap build) showed the uncapped segment
                        // trail (~580-640ms) clipping the clean words
                        // after the dub; excess trail only cuts dialogue.
                        windowEnd = minOf(
                            estEnd + minOf(padMs, TOTAL_TRAIL_MAX_MS),
                            segEndMs + safeBuffer + uncertaintyMs
                        )
                    }
                    rawMatches.add(
                        MuteInterval(
                            startMs = windowStart.coerceAtLeast((cue.startMs - safeBuffer - LEAD_PAD_EXTRA_MS).coerceAtLeast(0L)),
                            endMs = minOf(windowEnd, cue.endMs + safeBuffer),
                            dubForm = dubFormOf(match.value),
                            dubWord = match.value.lowercase(),
                            dubAtMs = estStart
                        )
                    )
                }
            } else if (!precise || durationMs < MIN_PRECISE_CUE_MS) {
                // Mute whole cue, but estimate the word position for dub
                // placement so a long window does not dub at its start.
                val first = matches.first()
                val estDubAt = cue.startMs +
                    (durationMs * first.range.first.toDouble() / cleanText.length).toLong()
                rawMatches.add(
                    MuteInterval(
                        startMs = (cue.startMs - safeBuffer).coerceAtLeast(0L),
                        endMs = cue.endMs + safeBuffer,
                        dubForm = dubFormOf(first.value),
                        dubWord = first.value.lowercase(),
                        dubAtMs = estDubAt
                    )
                )
            } else {
                // Estimate where each flagged word falls inside the cue by its
                // character position, then pad generously. Subtitles carry no
                // word timing, so this is an estimate: padding errs on the
                // side of muting a little extra rather than leaking the word.
                val padMs = maxOf(safeBuffer, minOf(PRECISE_PAD_MAX_MS, (durationMs * PRECISE_PAD_FRACTION).toLong()))
                for (match in matches) {
                    val startFraction = match.range.first.toDouble() / cleanText.length
                    val endFraction = (match.range.last + 1).toDouble() / cleanText.length
                    val estStart = cue.startMs + (durationMs * startFraction).toLong()
                    val estEnd = cue.startMs + (durationMs * endFraction).toLong()
                    rawMatches.add(
                        MuteInterval(
                            startMs = maxOf(
                                estStart - padMs - LEAD_PAD_EXTRA_MS,
                                cue.startMs - safeBuffer - LEAD_PAD_EXTRA_MS,
                                estStart - TOTAL_LEAD_MAX_MS
                            ).coerceAtLeast(0L),
                            endMs = minOf(
                                estEnd + minOf(padMs, TOTAL_TRAIL_MAX_MS),
                                cue.endMs + safeBuffer
                            ),
                            dubForm = dubFormOf(match.value),
                            dubWord = match.value.lowercase(),
                            dubAtMs = estStart
                        )
                    )
                }
            }
        }
        return mergeIntervals(rawMatches)
    }

    /**
     * Splits cue text into sentence/clause segments at punctuation
     * boundaries (. ! ? ; : , … —), returning character ranges that
     * together cover the whole text. Speaker-change dashes at the start
     * of a line do not create empty segments.
     */
    private fun segmentRanges(text: String): List<IntRange> {
        val segments = ArrayList<IntRange>()
        var start = 0
        for (i in text.indices) {
            val c = text[i]
            val isBoundary = c in ".!?;:,…—" &&
                // Decimal points and abbreviations like "Mr." still split;
                // that only shrinks a segment, the pad covers the error.
                (i + 1 >= text.length || text[i + 1] == ' ')
            if (isBoundary && i + 1 > start) {
                segments.add(start..i)
                start = i + 1
                while (start < text.length && text[start] == ' ') start++
            }
        }
        if (start < text.length) segments.add(start until text.length)
        if (segments.isEmpty()) return listOf(0 until text.length)
        // Merge tiny fragments ("Well,", "fuck,") into a neighbor: a
        // segment that small fragments the mute and crowds the dub.
        val merged = ArrayList<IntRange>()
        for (segment in segments) {
            val prev = merged.lastOrNull()
            if (prev != null && (segment.last - segment.first + 1) < MIN_SEGMENT_CHARS) {
                merged[merged.lastIndex] = prev.first..segment.last
            } else if (prev != null && (prev.last - prev.first + 1) < MIN_SEGMENT_CHARS) {
                merged[merged.lastIndex] = prev.first..segment.last
            } else {
                merged.add(segment)
            }
        }
        return merged
    }

    /**
     * Convenience method combining parsing + profanity matching + interval merging.
     */
    fun parseAndFindMuteIntervals(
        rawContent: String,
        profanityRegex: Regex?,
        formatHint: SubtitleFormat = SubtitleFormat.AUTO,
        bufferMs: Long = DEFAULT_BUFFER_MS,
        precise: Boolean = false
    ): List<MuteInterval> {
        if (profanityRegex == null || rawContent.isBlank()) return emptyList()
        val cues = parse(rawContent, formatHint)
        return findMuteIntervals(cues, profanityRegex, bufferMs, precise)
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
                    endMs = maxOf(current.endMs, next.endMs),
                    dubForm = current.dubForm,
                    dubWord = current.dubWord,
                    dubAtMs = current.dubAtMs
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

    /** Mute length + dub delay (offsets from cue render) for the rendered-cue fallback. */
    data class CueFallbackWindow(val muteForMs: Long, val dubDelayMs: Long)

    /**
     * Rendered-cue fallback timing. The fallback only sees cue text at render
     * time, not its duration, so estimate duration from length (~18 chars/s
     * reading speed) and place the flagged words by character fraction, the
     * same estimation the precise/segment paths use. A fixed 1.8s mute from
     * render leaked swears spoken late in longer cues (Revyl Deadpool
     * 2026-12-31: early "Fudge" dub, then the actual swear audible after the
     * mute expired), so the mute now runs until the LAST match's estimated
     * end plus pad, and the dub is delayed to the FIRST match's estimated
     * position instead of firing over clean dialogue at cue start.
     */
    fun cueFallbackWindow(cleanText: String, matchRanges: List<IntRange>): CueFallbackWindow {
        if (cleanText.isEmpty() || matchRanges.isEmpty()) {
            return CueFallbackWindow(CUE_FALLBACK_MIN_MUTE_MS, 0L)
        }
        val estCueMs = (cleanText.length * CUE_FALLBACK_MS_PER_CHAR)
            .coerceIn(CUE_FALLBACK_MIN_CUE_MS, CUE_FALLBACK_MAX_CUE_MS)
        fun offsetOf(charIndex: Int): Long =
            estCueMs * charIndex.coerceIn(0, cleanText.length) / cleanText.length
        val firstStartMs = offsetOf(matchRanges.first().first)
        val lastEndMs = offsetOf(matchRanges.last().last + 1)
        val muteForMs = maxOf(CUE_FALLBACK_MIN_MUTE_MS, lastEndMs + CUE_FALLBACK_TAIL_PAD_MS)
            .coerceAtMost(CUE_FALLBACK_MAX_CUE_MS + CUE_FALLBACK_TAIL_PAD_MS)
        // Estimates on very early words are noise; dub immediately there.
        val dubDelayMs = if (firstStartMs < CUE_FALLBACK_MIN_DUB_DELAY_MS) 0L else firstStartMs
        return CueFallbackWindow(muteForMs, dubDelayMs)
    }

    /**
     * Does a loaded interval already cover a rendered cue's flagged word?
     * The rendered cue is timing ground truth for when the line is spoken;
     * [estimatedWordMs] is that word's estimated position (cue render +
     * [CueFallbackWindow.dubDelayMs]). An interval counts as covering only
     * if it overlaps now / starts almost immediately, or its dub anchor
     * lands near the estimated word (a well-synced precise window for a
     * late-in-cue swear legitimately starts well after cue render).
     * An interval whose anchor is far AFTER the estimate is a late /
     * mis-synced subtitle file: Revyl Superbad 2026-12-31 on 7797ac4a
     * showed original-then-dub across unrelated word pairs despite the
     * lead pad, i.e. the mute+dub arrived after the word was spoken and
     * the old "starts within 1200ms" check suppressed the fallback that
     * would have muted from cue render. Such intervals must NOT cover.
     */
    fun cueFallbackCovered(
        intervals: List<MuteInterval>,
        nowMs: Long,
        estimatedWordMs: Long,
        dubWord: String
    ): Boolean = intervals.any { interval ->
        (dubWord.isEmpty() || interval.dubWord.isEmpty() ||
            interval.dubWord.equals(dubWord, ignoreCase = true)) &&
            ((interval.endMs >= nowMs - CUE_FALLBACK_COVER_PAD_MS &&
                interval.startMs <= nowMs + CUE_FALLBACK_COVER_START_MS) ||
                (interval.dubAtMs >= 0L &&
                    kotlin.math.abs(interval.dubAtMs - estimatedWordMs) <=
                    CUE_FALLBACK_COVER_ANCHOR_TOLERANCE_MS))
    }

    const val DEFAULT_BUFFER_MS = 250L

    // Rendered-cue fallback estimation (see cueFallbackWindow).
    private const val CUE_FALLBACK_MS_PER_CHAR = 55L
    private const val CUE_FALLBACK_MIN_CUE_MS = 1000L
    private const val CUE_FALLBACK_MAX_CUE_MS = 7000L
    private const val CUE_FALLBACK_MIN_MUTE_MS = 1800L
    private const val CUE_FALLBACK_TAIL_PAD_MS = 500L
    private const val CUE_FALLBACK_MIN_DUB_DELAY_MS = 350L
    // Coverage check (see cueFallbackCovered): overlap/near-start grace,
    // and how far an interval's dub anchor may sit from the rendered
    // cue's estimated word position while still counting as synced.
    private const val CUE_FALLBACK_COVER_PAD_MS = 250L
    private const val CUE_FALLBACK_COVER_START_MS = 350L
    private const val CUE_FALLBACK_COVER_ANCHOR_TOLERANCE_MS = 700L

    // Precise (estimated word-level) muting only applies to cues at least this
    // long; shorter cues are muted whole because position estimates on them
    // are too unreliable.
    private const val MIN_PRECISE_CUE_MS = 1200L
    // Above this, a cue is split into sentence/clause segments and only
    // the segment containing the flagged word is muted (see above).
    private const val MAX_PRECISE_CUE_MS = 3000L
    private const val PRECISE_PAD_FRACTION = 0.15
    private const val PRECISE_PAD_MAX_MS = 500L
    // Extra lead (window-start) pad on estimated windows only; trail pad
    // unchanged so following clean dialogue is not clipped more.
    private const val LEAD_PAD_EXTRA_MS = 450L
    // Cap on total lead (pad + extra) before the estimated word start on
    // estimated windows; see segment window comment.
    private const val TOTAL_LEAD_MAX_MS = 700L
    // Cap on trail pad after the estimated word end on estimated windows;
    // uncapped segment trail clipped clean words after the dub (litmus).
    private const val TOTAL_TRAIL_MAX_MS = 400L
    // Long-cue segments up to this long still get an estimated word window
    // (with a larger pad); longer run-on segments mute whole-segment.
    private const val MAX_PRECISE_SEGMENT_MS = 6000L
    private const val SEGMENT_PAD_FRACTION = 0.18
    private const val SEGMENT_PAD_MAX_MS = 900L
    // Segment boundaries are estimated by character position too, so a
    // window may spill this far past its segment to avoid leaking a word
    // spoken slightly before/after the estimated boundary.
    private const val SEGMENT_UNCERTAINTY_MAX_MS = 600L
    private const val MIN_SEGMENT_CHARS = 8
}
