package com.lagradost.cloudstream3.ui.player.profanityfilter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfanityFilterTest {

    private val tiers = ProfanityDictionary.TieredWords(
        tier1Strong = listOf("fuck", "fuckin"),
        tier2Moderate = listOf("shit", "shitting", "son of a bitch"),
        tier3Mild = listOf("damn", "hell")
    )

    private fun regex(
        config: ProfanityDictionary.FilterConfig = ProfanityDictionary.FilterConfig()
    ) = ProfanityDictionary.compileRegex(ProfanityDictionary.buildActiveTerms(tiers, config))!!

    @Test
    fun `whole word matching avoids innocent substrings`() {
        val regex = regex()
        assertFalse(regex.containsMatchIn("classic analysis assistant scunthorpe night grape hello title"))
        assertFalse(regex.containsMatchIn("muffin japan hello title"))
        assertTrue(regex.containsMatchIn("What the fuck is that"))
        assertTrue(regex.containsMatchIn("fucking hell")) // tier1 root + -ing
        assertTrue(regex.containsMatchIn("fuckin right"))
        assertTrue(regex.containsMatchIn("shitting bricks"))
        assertTrue(regex.containsMatchIn("son of a bitch"))
    }

    @Test
    fun `mild tier is off by default and on when enabled`() {
        assertFalse(regex().containsMatchIn("damn it all to hell"))
        val mild = regex(ProfanityDictionary.FilterConfig(muteMild = true))
        assertTrue(mild.containsMatchIn("damn it"))
    }

    @Test
    fun `disabled filter and custom words`() {
        val off = ProfanityDictionary.buildActiveTerms(
            tiers,
            ProfanityDictionary.FilterConfig(enabled = false)
        )
        assertTrue(off.isEmpty())
        val custom = regex(
            ProfanityDictionary.FilterConfig(customWords = listOf("dang"))
        )
        assertTrue(custom.containsMatchIn("oh dang it"))
    }

    @Test
    fun `dictionary json parses into tiers`() {
        val parsed = ProfanityDictionary.parseDictionaryJson(
            """{"tier1_strong":["Fuck"],"tier2_moderate":["shit"],"tier3_mild":[]}"""
        )
        assertEquals(listOf("fuck"), parsed.tier1Strong)
        assertEquals(listOf("shit"), parsed.tier2Moderate)
        assertTrue(parsed.tier3Mild.isEmpty())
    }

    @Test
    fun `srt cues become padded merged mute intervals`() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,000
            <i>What the fuck</i> was that

            2
            00:00:03,200 --> 00:00:04,000
            more shit here

            3
            00:00:10,000 --> 00:00:11,000
            perfectly clean line
        """.trimIndent()
        val intervals = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex())
        // Cue 1 padded to 750..3250, cue 2 padded to 2950..4250, they merge.
        assertEquals(
            listOf(SubtitleProfanityParser.MuteInterval(750L, 4250L, dubWord = "fuck", dubAtMs = 1818L)),
            intervals
        )
    }

    @Test
    fun `vtt and ass parsing strip formatting tags`() {
        val vtt = """
            WEBVTT

            00:01.000 --> 00:02.500
            <b>shit</b> happens
        """.trimIndent()
        val vttIntervals = SubtitleProfanityParser.parseAndFindMuteIntervals(vtt, regex())
        assertEquals(
            listOf(SubtitleProfanityParser.MuteInterval(750L, 2750L, dubWord = "shit", dubAtMs = 1000L)),
            vttIntervals
        )

        val ass = """
            [Script Info]
            Title: test

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:05.00,0:00:06.50,Default,,0,0,0,,{\an8}oh shit\Nreally
        """.trimIndent()
        val assIntervals = SubtitleProfanityParser.parseAndFindMuteIntervals(ass, regex())
        assertEquals(
            listOf(SubtitleProfanityParser.MuteInterval(4750L, 6750L, dubWord = "shit", dubAtMs = 5321L)),
            assIntervals
        )
    }

    @Test
    fun `sdh descriptions do not trigger muting`() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,000
            [cursing] [door slams]

            2
            00:00:04,000 --> 00:00:06,000
            (laughs) that was funny

            3
            00:00:07,000 --> 00:00:09,000
            [gunshot] what the fuck was that
        """.trimIndent()
        val intervals = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex())
        assertEquals(
            listOf(SubtitleProfanityParser.MuteInterval(6750L, 9250L, dubWord = "fuck", dubAtMs = 7818L)),
            intervals
        )
    }

    @Test
    fun `precise muting narrows to estimated word position`() {
        val srt = """
            1
            00:00:00,000 --> 00:00:02,800
            I really do not give a fuck about any of that nonsense at all
        """.trimIndent()
        val whole = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex())
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(1, whole.size)
        assertEquals(1, precise.size)
        // Precise window is much narrower than the whole cue and sits inside it.
        assertTrue(precise[0].endMs - precise[0].startMs < (whole[0].endMs - whole[0].startMs) / 2)
        // Lead pad is asymmetric (extra-early start, see lead-pad test),
        // so the window may start near the cue start but stays narrow.
        assertTrue(precise[0].startMs >= 0L)
        assertTrue(precise[0].endMs < 2800L)
    }

    @Test
    fun `precise muting falls back to whole cue on long cues`() {
        // Character-position estimates leak on long cues, so cues over 3s
        // mute whole even in precise mode.
        val srt = """
            1
            00:00:00,000 --> 00:00:10,000
            I really do not give a fuck about any of that nonsense at all
        """.trimIndent()
        val whole = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex())
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(whole, precise)
        // Mute is whole-cue, but the dub anchor sits at the estimated word
        // position (~1/3 in), not at the window start.
        assertEquals(1, precise.size)
        assertTrue(precise[0].dubAtMs in 2500L..4500L)
    }

    @Test
    fun `precise threshold edge 3000ms precise 3001ms segment precise`() {
        fun srt(end: String) = """
            1
            00:00:00,000 --> $end
            I really do not give a fuck about any of that nonsense at all
        """.trimIndent()
        val at3000 = SubtitleProfanityParser.parseAndFindMuteIntervals(
            srt("00:00:03,000"), regex(), precise = true)
        val at3001 = SubtitleProfanityParser.parseAndFindMuteIntervals(
            srt("00:00:03,001"), regex(), precise = true)
        val whole3001 = SubtitleProfanityParser.parseAndFindMuteIntervals(
            srt("00:00:03,001"), regex())
        assertEquals(1, at3000.size)
        // 3000ms is still precise: window narrower than the cue.
        assertTrue(at3000[0].endMs - at3000[0].startMs < 3000L)
        // 3001ms uses long-cue segment logic: this cue is a single
        // segment, so the window is estimated with a larger pad but
        // still narrower than muting the whole cue.
        assertEquals(1, at3001.size)
        assertTrue(at3001[0].endMs - at3001[0].startMs <
            whole3001[0].endMs - whole3001[0].startMs)
        assertTrue(at3001[0].dubAtMs in at3001[0].startMs..at3001[0].endMs)
    }

    @Test
    fun `long cue mutes only the segment containing the swear`() {
        // Clean first sentence must survive; only the second segment mutes.
        val srt = """
            1
            00:00:00,000 --> 00:00:08,000
            We need to get out of here right now. I really do not give a fuck about any of that nonsense at all today
        """.trimIndent()
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(1, precise.size)
        assertTrue(precise[0].startMs > 2000L)
        assertTrue(precise[0].endMs - precise[0].startMs < 4000L)
        // Segment windows obey the same 700ms total-lead cap.
        assertTrue(precise[0].dubAtMs - precise[0].startMs <= 700L)
        // Trail pad capped at 400ms past the estimated word end
        // (word itself ~290ms here), so following dialogue survives.
        assertTrue(precise[0].endMs - precise[0].dubAtMs <= 750L)
        assertTrue(precise[0].dubAtMs in precise[0].startMs..precise[0].endMs)
    }

    @Test
    fun `long cue preserves clean segment after the swear`() {
        val srt = """
            1
            00:00:00,000 --> 00:00:08,000
            I really do not give a fuck about any of that nonsense at all today. We need to get out of here right now please
        """.trimIndent()
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(1, precise.size)
        assertTrue(precise[0].endMs < 6000L)
    }

    @Test
    fun `long cue with swears in two segments gets two windows`() {
        val srt = """
            1
            00:00:00,000 --> 00:00:10,000
            Fuck this whole stupid plan right now today. And shit, we still have to drive all the way home tonight
        """.trimIndent()
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(2, precise.size)
        assertTrue(precise[0].endMs < precise[1].startMs)
    }

    @Test
    fun `tiny comma segments merge instead of fragmenting`() {
        val srt = """
            1
            00:00:00,000 --> 00:00:06,000
            Well, fuck, really now we have to go home tonight
        """.trimIndent()
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(1, precise.size)
        assertTrue(precise[0].dubAtMs in precise[0].startMs..precise[0].endMs)
        assertTrue(precise[0].endMs < 6000L)
    }

    @Test
    fun `dub anchor inside precise window`() {
        val srt = """
            1
            00:00:00,000 --> 00:00:02,800
            I really do not give a fuck about any of that nonsense at all
        """.trimIndent()
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(1, precise.size)
        assertTrue(precise[0].dubAtMs in precise[0].startMs..precise[0].endMs)
    }

    @Test
    fun `precise window lead pad exceeds trail pad`() {
        // Revyl Superbad 2026-12-31: original audible immediately before
        // the dub, so estimated windows start extra-early (asymmetric
        // lead pad) while the trail pad and dub anchor stay put.
        val srt = """
            1
            00:00:10,000 --> 00:00:12,800
            I really do not give a fuck about any of that nonsense at all
        """.trimIndent()
        val precise = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex(), precise = true)
        assertEquals(1, precise.size)
        val leadMs = precise[0].dubAtMs - precise[0].startMs
        // Asymmetric (well over the trail pad) but capped at 700ms total:
        // uncapped pad+extra clipped clean lead-in words on the litmus.
        assertTrue(leadMs in 600L..700L)
        assertTrue(precise[0].startMs >= 10000L - 700L)
        // Trail capped at 400ms past estimated word end (~184ms word).
        assertTrue(precise[0].endMs - precise[0].dubAtMs <= 600L)
    }

    @Test
    fun `format hint does not misfire on substrings`() {
        assertEquals(
            SubtitleProfanityParser.SubtitleFormat.AUTO,
            SubtitleProfanityParser.formatFromHint("https://example.com/password/asset")
        )
        assertEquals(
            SubtitleProfanityParser.SubtitleFormat.ASS,
            SubtitleProfanityParser.formatFromHint("text/x-ssa")
        )
        assertEquals(
            SubtitleProfanityParser.SubtitleFormat.SRT,
            SubtitleProfanityParser.formatFromHint("application/x-subrip")
        )
        assertEquals(
            SubtitleProfanityParser.SubtitleFormat.VTT,
            SubtitleProfanityParser.formatFromHint("https://example.com/sub.vtt?token=1")
        )
    }

    @Test
    fun `cue fallback mute covers late swear in long cue`() {
        // Revyl Deadpool leak: fixed 1.8s mute from cue render expired
        // before a late-cue swear was spoken, dub fired early instead.
        val text = "I did not order the pizza, so just order the fucking pie already"
        val start = text.indexOf("fucking")
        val window = SubtitleProfanityParser.cueFallbackWindow(
            text, listOf(start until start + "fucking".length)
        )
        assertTrue("mute ${window.muteForMs} must outlast fixed 1800ms", window.muteForMs > 1800L)
        assertTrue("dub delayed to word, was ${window.dubDelayMs}", window.dubDelayMs > 350L)
        assertTrue(window.dubDelayMs < window.muteForMs)
    }

    @Test
    fun `cue fallback short early swear keeps minimum mute and immediate dub`() {
        val text = "Fuck off."
        val window = SubtitleProfanityParser.cueFallbackWindow(text, listOf(0 until 4))
        assertEquals(1800L, window.muteForMs)
        assertEquals(0L, window.dubDelayMs)
    }

    @Test
    fun `cue fallback mute covers last of multiple swears`() {
        val text = "Fuck this, and seriously fuck that whole ridiculous plan of yours too"
        val first = text.indexOf("Fuck")
        val second = text.indexOf("fuck", first + 1)
        val window = SubtitleProfanityParser.cueFallbackWindow(
            text, listOf(first until first + 4, second until second + 4)
        )
        val single = SubtitleProfanityParser.cueFallbackWindow(
            text, listOf(first until first + 4)
        )
        assertTrue(window.muteForMs > single.muteForMs)
        assertEquals(0L, window.dubDelayMs)
    }

    @Test
    fun `late interval does not suppress cue fallback`() {
        // Revyl Superbad 2026-12-31 (7797ac4a): original-then-dub across
        // word pairs — the loaded interval arrived after the word was
        // spoken, but "starts within 1200ms" counted it as covering and
        // suppressed the rendered-cue fallback.
        val now = 100_000L
        val estimatedWord = now + 400L
        fun interval(start: Long, end: Long, dubAt: Long, word: String = "fucking") =
            SubtitleProfanityParser.MuteInterval(start, end, "ing", word, dubAt)
        // Late/mis-synced: starts 1s after render, anchor 1.5s after estimate.
        assertFalse(
            SubtitleProfanityParser.cueFallbackCovered(
                listOf(interval(now + 1000, now + 2200, estimatedWord + 1500)),
                now, estimatedWord, "fucking"
            )
        )
        // Well-synced precise window for a late-in-cue swear: starts well
        // after render but anchor matches the estimate — still covers, so
        // clean dialogue before the word is not muted by the fallback.
        assertTrue(
            SubtitleProfanityParser.cueFallbackCovered(
                listOf(interval(now + 1800, now + 3000, now + 2400)),
                now, now + 2400, "fucking"
            )
        )
        // Overlapping now covers regardless of anchor.
        assertTrue(
            SubtitleProfanityParser.cueFallbackCovered(
                listOf(interval(now - 200, now + 800, now + 300)),
                now, estimatedWord, "fucking"
            )
        )
        // A different word's interval never covers this cue.
        assertFalse(
            SubtitleProfanityParser.cueFallbackCovered(
                listOf(interval(now - 200, now + 800, now + 300, word = "shit")),
                now, estimatedWord, "fucking"
            )
        )
    }

    @Test
    fun `censored caption markers count as profanity`() {
        for (marker in listOf("[ __]", "[ _ _ ]", "____", "f***", "[expletive]")) {
            val srt = "1\n00:00:01,000 --> 00:00:03,000\nWhat the $marker was that\n"
            val intervals = SubtitleProfanityParser.parseAndFindMuteIntervals(srt, regex())
            assertEquals("marker $marker", 1, intervals.size)
        }
    }

    @Test
    fun `release tagged subtitle track ranks ahead of generic english`() {
        fun candidate(name: String) =
            ProfanityMuteController.SubtitleCandidate(url = name, name = name)
        val ranked = ProfanityMuteController.rankSubtitleCandidates(
            listOf(
                candidate("English"),
                candidate("English SDH"),
                candidate("English BLU-RAY"),
                candidate("English WEB-DL")
            )
        ).map { it.name }
        assertEquals(
            listOf("English BLU-RAY", "English WEB-DL", "English", "English SDH"),
            ranked
        )
    }

    @Test
    fun `custom test link preflight explains fresh install failure`() {
        val youtube = "https://www.youtube.com/watch?v=2fJ9ySJYFVo"
        // Fresh install: no YouTube provider, must explain instead of
        // silently doing nothing.
        val blocked = ProfanityFilterTestPlayer.customTestLinkBlockReason(youtube, false)
        assertTrue(blocked != null && "No YouTube provider" in blocked)
        // Provider installed: attempt playback.
        assertEquals(
            null,
            ProfanityFilterTestPlayer.customTestLinkBlockReason(youtube, true)
        )
        // Blank link explains itself either way.
        assertTrue(
            ProfanityFilterTestPlayer.customTestLinkBlockReason("", true) != null
        )
        // Direct links need no YouTube provider.
        assertEquals(
            null,
            ProfanityFilterTestPlayer.customTestLinkBlockReason(
                "https://example.com/clip.mp4", false
            )
        )
    }
}
