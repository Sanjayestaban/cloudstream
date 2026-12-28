package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import org.json.JSONObject
import java.util.Locale

/**
 * Loads the bundled 3-tier profanity dictionary from `app/src/main/assets/profanity_words.json`
 * and merges user-defined custom blocked words from SharedPreferences.
 *
 * Uses Android's built-in `org.json` parser so no extra Gradle dependencies are required.
 */
object ProfanityDictionary {

    const val ASSET_FILE_NAME = "profanity_words.json"

    // Preference keys (matched verbatim in res/xml/settings_profanity_filter.xml)
    const val PREF_ENABLED = "profanity_filter_enabled"
    const val PREF_TIER1_STRONG = "profanity_filter_tier1_strong"
    const val PREF_TIER2_MODERATE = "profanity_filter_tier2_moderate"
    const val PREF_TIER3_MILD = "profanity_filter_tier3_mild"
    const val PREF_HIDE_SUBTITLES = "profanity_filter_hide_subtitles"
    const val PREF_PRECISE_MUTING = "profanity_filter_precise_muting"
    const val PREF_KEEP_BACKGROUND = "profanity_filter_keep_background"
    const val PREF_DUB_REPLACEMENTS = "profanity_filter_dub_replacements"
    const val PREF_CUSTOM_WORDS = "profanity_filter_custom_words"

    // Safe suffix matching for common English inflections while keeping strict \b word boundaries
    // so innocent substrings like "classic", "analysis", "assistant", or "scunthorpe" never match.
    // Note: no bare "in" suffix, it would flag innocent words like "muffin" (muff + in).
    // Dropped-g forms that matter ("fuckin") are listed explicitly in the dictionary.
    private const val WORD_SUFFIX_PATTERN = "(?:s|es|ing|ed|er|ers|d)?"

    data class FilterConfig(
        val enabled: Boolean = true,
        val muteStrong: Boolean = true,
        val muteModerate: Boolean = true,
        val muteMild: Boolean = false,
        val hideSubtitles: Boolean = false,
        val preciseMuting: Boolean = true,
        val keepBackground: Boolean = true,
        val dubReplacements: Boolean = false,
        val customWords: List<String> = emptyList()
    )

    data class TieredWords(
        val tier1Strong: List<String>,
        val tier2Moderate: List<String>,
        val tier3Mild: List<String>
    )

    @Volatile
    private var cachedTiers: TieredWords? = null

    /**
     * Reads the current filter configuration from default SharedPreferences.
     */
    fun loadConfig(context: Context): FilterConfig {
        val prefs: SharedPreferences =
            PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        return FilterConfig(
            enabled = prefs.getBoolean(PREF_ENABLED, true),
            muteStrong = prefs.getBoolean(PREF_TIER1_STRONG, true),
            muteModerate = prefs.getBoolean(PREF_TIER2_MODERATE, true),
            muteMild = prefs.getBoolean(PREF_TIER3_MILD, false),
            hideSubtitles = prefs.getBoolean(PREF_HIDE_SUBTITLES, false),
            preciseMuting = prefs.getBoolean(PREF_PRECISE_MUTING, true),
            keepBackground = prefs.getBoolean(PREF_KEEP_BACKGROUND, true),
            dubReplacements = prefs.getBoolean(PREF_DUB_REPLACEMENTS, false),
            customWords = parseCustomWords(prefs.getString(PREF_CUSTOM_WORDS, "") ?: "")
        )
    }

    /**
     * Parses a comma-separated custom word string into normalized, deduplicated entries.
     */
    fun parseCustomWords(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(",")
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * Loads and caches the 3-tier dictionary from app assets.
     */
    fun loadTieredWords(context: Context): TieredWords {
        cachedTiers?.let { return it }
        synchronized(this) {
            cachedTiers?.let { return it }
            val jsonText = context.applicationContext.assets
                .open(ASSET_FILE_NAME)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val parsed = parseDictionaryJson(jsonText)
            cachedTiers = parsed
            return parsed
        }
    }

    /**
     * Parses the JSON dictionary string. Separated for easy JVM unit testing.
     */
    internal fun parseDictionaryJson(jsonText: String): TieredWords {
        val root = JSONObject(jsonText)
        fun readArray(key: String): List<String> {
            val arr = root.optJSONArray(key) ?: return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val word = arr.optString(i).trim().lowercase(Locale.ROOT)
                if (word.isNotEmpty()) out.add(word)
            }
            return out.distinct()
        }
        return TieredWords(
            tier1Strong = readArray("tier1_strong"),
            tier2Moderate = readArray("tier2_moderate"),
            tier3Mild = readArray("tier3_mild")
        )
    }

    /**
     * Returns the combined, deduplicated list of active blocked words/phrases for the given config.
     * Longer phrases are sorted first so regex alternation prefers full phrase matches.
     */
    fun getActiveTerms(context: Context, config: FilterConfig = loadConfig(context)): List<String> {
        if (!config.enabled) return emptyList()
        val tiers = loadTieredWords(context)
        return buildActiveTerms(tiers, config)
    }

    internal fun buildActiveTerms(tiers: TieredWords, config: FilterConfig): List<String> {
        if (!config.enabled) return emptyList()
        val combined = LinkedHashSet<String>()
        if (config.muteStrong) combined.addAll(tiers.tier1Strong)
        if (config.muteModerate) combined.addAll(tiers.tier2Moderate)
        if (config.muteMild) combined.addAll(tiers.tier3Mild)
        combined.addAll(config.customWords)
        return combined.sortedByDescending { it.length }
    }

    /**
     * Builds a single compiled case-insensitive whole-word/root regex matching any active term.
     * Returns null when the term list is empty.
     */
    fun compileRegex(terms: List<String>): Regex? {
        if (terms.isEmpty()) return null
        val alternatives = terms.mapNotNull { rawTerm ->
            val term = rawTerm.trim().lowercase(Locale.ROOT)
            if (term.isEmpty()) return@mapNotNull null
            if (term.contains(' ')) {
                // Multi-word phrase: allow flexible whitespace between words, strict word boundaries.
                val phrasePattern = term.split(Regex("\\s+"))
                    .joinToString("\\s+") { Regex.escape(it) }
                phrasePattern
            } else {
                // Single word/root: match optional common English suffixes only within word boundaries.
                // Also handle hyphenated/apostrophe variants safely via \b.
                "${Regex.escape(term)}$WORD_SUFFIX_PATTERN"
            }
        }
        if (alternatives.isEmpty()) return null
        val pattern = "\\b(?:${alternatives.joinToString("|")})\\b"
        return Regex(pattern, setOf(RegexOption.IGNORE_CASE))
    }

    /**
     * Convenience helper that loads settings + dictionary and returns a compiled regex (or null).
     */
    fun buildActiveRegex(context: Context): Regex? {
        val config = loadConfig(context)
        val terms = getActiveTerms(context, config)
        return compileRegex(terms)
    }
}
