package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Base64
import android.util.Log
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.random.Random

/**
 * Plays a random pre-recorded clean replacement word ("Fudge!", "Shoot!",
 * "Son of a biscuit!", ...) over a muted profanity window, TV-edit style.
 * Clips are bundled in assets (base64 zip, extracted once to cache) and
 * drawn at random without repeating the previous one, with slight pitch
 * variation, so the same word does not get old.
 */
private val SINGLE_WORD_MAP = mapOf(
    "shit" to "shoot", "shitty" to "crappy".let { "crap" }, "fuck" to "fudge",
    "bitch" to "witch", "damn" to "darn", "hell" to "heck", "ass" to "butt",
    "asshole" to "jerk", "bastard" to "jerk", "dick" to "jerk", "cock" to "jerk",
    "pussy" to "sugar", "cunt" to "sugar", "whore" to "witch", "slut" to "witch",
    "piss" to "shoot", "crap" to "shoot"
)

class DubPlayer(context: Context) {

    private val appContext = context.applicationContext
    private var soundPool: SoundPool? = null
    private val soundIds = ArrayList<Int>()
    private val soundForms = ArrayList<String>()
    private val soundNames = ArrayList<String>()
    private val soundDurationsMs = ArrayList<Long>()
    private var lastPlayedIndex = -1
    private var prepared = false

    fun prepare() {
        if (prepared) return
        prepared = true
        try {
            val dir = File(appContext.cacheDir, "profanity-filter-dubs-v5")
            if (!dir.exists() || (dir.listFiles()?.isEmpty() != false)) {
                dir.mkdirs()
                val encoded = appContext.assets.open(ASSET_NAME)
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                val zipBytes = Base64.decode(encoded, Base64.DEFAULT)
                ZipInputStream(zipBytes.inputStream()).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val outFile = File(dir, File(entry.name).name)
                            outFile.outputStream().use { zip.copyTo(it) }
                        }
                        entry = zip.nextEntry
                    }
                }
            }
            val pool = SoundPool.Builder()
                .setMaxStreams(2)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            soundPool = pool
            dir.listFiles { f -> f.extension == "mp3" }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    soundIds.add(pool.load(file.absolutePath, 1))
                    soundNames.add(file.name)
                    soundDurationsMs.add(durationOf(file))
                    soundForms.add(
                        when {
                            "_longing" in file.name -> "longing"
                            "_long" in file.name -> "long"
                            "_ing" in file.name -> "ing"
                            "_ed" in file.name -> "ed"
                            "_er" in file.name -> "er"
                            else -> "base"
                        }
                    )
                }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prepare dub clips", e)
        }
    }

    fun playRandom(form: String = "base", windowMs: Long = 0L, word: String = "") {
        prepare()
        val pool = soundPool ?: return
        if (soundIds.isEmpty()) return
        // Prefer clips matching the flagged word's grammatical form
        // ("fucking" -> "fudging"), falling back to base exclamations.
        // Curated single-word mapping: shit -> shoot, never a phrase.
        val mapped = SINGLE_WORD_MAP[word.lowercase().trimEnd('s')]
        val single = if (mapped != null) {
            soundIds.indices.filter { soundNames[it] == "orig_single_$mapped.mp3" }
        } else emptyList()
        val candidates = single.ifEmpty { soundIds.indices.filter { soundForms[it] == form } }
            .ifEmpty { soundIds.indices.filter { soundForms[it] == "base" } }
            .ifEmpty { soundIds.indices.toList() }
        // Deterministic: same original word always gets same replacement
        // voice/word, so dubbing reads as consistent censorship, not random.
        val seed = (word.lowercase() + "|" + form).hashCode()
        val index = candidates[Math.floorMod(seed, candidates.size)]
        lastPlayedIndex = index
        // Time-warp the dub to roughly fill the mute window (lip-sync lock),
        // clamped so it never sounds chipmunk/slow-motion, plus slight
        // random pitch wobble for variety.
        val clipMs = soundDurationsMs.getOrElse(index) { 0L }
        val warp = if (windowMs > 0L && clipMs > 0L) {
            (clipMs.toFloat() / windowMs.toFloat()).coerceIn(0.7f, 1.6f)
        } else {
            1f
        }
        val rate = warp.coerceIn(0.5f, 2f)
        pool.play(soundIds[index], 0.7f, 0.7f, 1, 0, rate)
    }

    fun release() {
        soundPool?.release()
        soundPool = null
        soundIds.clear()
        soundForms.clear()
        soundNames.clear()
        soundDurationsMs.clear()
        prepared = false
    }

    private fun durationOf(file: File): Long = try {
        val retriever = android.media.MediaMetadataRetriever()
        retriever.setDataSource(file.absolutePath)
        val duration = retriever
            .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
        retriever.release()
        duration
    } catch (e: Exception) {
        0L
    }

    companion object {
        private const val TAG = "ProfanityFilterDub"
        private const val ASSET_NAME = "profanity_filter_dubs.zip.b64"
    }
}
