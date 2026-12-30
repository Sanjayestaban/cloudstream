package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.content.Context
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType

/**
 * Strip NSFW content completely and prescreen media before playback, so a
 * mislabeled/wrong-title pull from a repo cannot slip adult content in.
 * Layers: NSFW providers never load (enableAdult forced off), search
 * results filtered, playback blocked when metadata carries adult markers.
 */
object NsfwGuard {

    const val PREF_KEY = "profanity_filter_block_nsfw"

    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_KEY, true)

    // Whole-word adult markers; deliberately specific to avoid false
    // positives on normal titles (e.g. "Sex Education" is a real show -
    // bare "sex" is NOT in this list).
    private val markers = listOf(
        "porn", "pornhub", "xxx", "hentai", "nsfw", "erotic", "erotica",
        "adult film", "adult movie", "adult video", "18+", "xvideos",
        "xnxx", "onlyfans", "camgirl", "webcam girl", "hardcore",
        "softcore", "jav", "uncensored adult", "sex tape", "pornstar",
        "striptease", "burlesque show", "adult anime", "h-anime"
    )

    fun looksAdult(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = " ${text.lowercase()} "
        return markers.any { marker ->
            lower.contains(" $marker ") || lower.contains(" $marker:") ||
                lower.contains("[$marker]") || lower.contains("($marker)")
        }
    }

    fun filterSearch(items: List<SearchResponse>): List<SearchResponse> {
        if (com.lagradost.cloudstream3.MainAPI.settingsForProvider.enableAdult) return items
        return items.filter { it.type != TvType.NSFW && !looksAdult(it.name) }
    }

    /** Returns a block reason, or null if playback may proceed. */
    fun prescreen(context: Context, response: LoadResponse?, metaName: String?): String? {
        if (!isEnabled(context)) return null
        if (response?.type == TvType.NSFW) return "NSFW type"
        if (looksAdult(response?.name) || looksAdult(metaName)) return "adult title marker"
        if (response?.tags?.any { looksAdult(it) } == true) return "adult tag"
        if (looksAdult(response?.plot)) return "adult plot marker"
        return null
    }
}
