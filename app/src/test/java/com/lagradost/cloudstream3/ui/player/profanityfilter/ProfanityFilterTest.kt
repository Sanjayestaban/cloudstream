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
            listOf(SubtitleProfanityParser.MuteInterval(750L, 4250L)),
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
            listOf(SubtitleProfanityParser.MuteInterval(750L, 2750L)),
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
            listOf(SubtitleProfanityParser.MuteInterval(4750L, 6750L)),
            assIntervals
        )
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
}
