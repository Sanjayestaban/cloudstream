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
internal val SINGLE_WORD_MAP = mapOf(
    // Every dictionary root mapped; slurs -> neutral jerk/sugar, intensity preserved by tier fallback words.
    "shit" to "crap", "shitty" to "crap", "bullshit" to "crap", "horseshit" to "crap",
    "dipshit" to "jerk", "shitface" to "jerk", "shithead" to "jerk", "shitload" to "crap",
    "shitshow" to "crap", "turd" to "crap", "piece of shit" to "crap",
    "fuck" to "fudge", "fuckin" to "fudge", "motherfuck" to "fudge", "motherfucker" to "fudge",
    "fuckface" to "jerk", "fuckhead" to "jerk", "fucknut" to "jerk", "fucktard" to "jerk",
    "fuckwit" to "jerk", "fuck-up" to "fudge", "feck" to "fudge",
    "bitch" to "witch", "son of a bitch" to "witch", "whore" to "witch", "slut" to "witch",
    "hoe" to "witch", "skank" to "witch", "slag" to "witch", "whorehouse" to "sugar",
    "ass" to "butt", "arse" to "butt", "asshole" to "jerk", "arsehole" to "jerk",
    "asswipe" to "jerk", "dumbass" to "jerk", "jackass" to "jerk", "smartass" to "jerk",
    "badass" to "dang", "kickass" to "dang", "bum" to "butt",
    "bastard" to "jerk", "dick" to "jerk", "dickhead" to "jerk", "cock" to "jerk",
    "cocksucker" to "jerk", "prick" to "jerk", "pecker" to "jerk", "knobhead" to "jerk",
    "pussy" to "sugar", "cunt" to "sugar", "twat" to "sugar", "muff" to "sugar",
    "clit" to "sugar", "clitoris" to "sugar", "vagina" to "sugar", "punani" to "sugar",
    "minge" to "sugar", "tit" to "sugar", "titty" to "sugar",
    "damn" to "darn", "dammit" to "darn", "goddamn" to "darn", "goddammit" to "darn",
    "hell" to "heck", "crap" to "shoot", "piss" to "shoot", "pissed" to "darn",
    "piss off" to "shoot", "bloody" to "darn", "bugger" to "darn", "darn" to "dang",
    "frick" to "fudge", "fricking" to "fudge", "freaking" to "fudge", "git" to "jerk",
    "jesus christ" to "gosh", "screw you" to "shoot", "screwed" to "darn",
    "sucks" to "darn", "wtf" to "heck",
    "bollocks" to "biscuits", "boner" to "biscuits", "nutsack" to "biscuits",
    "testicle" to "biscuits", "scrotum" to "biscuits", "penis" to "biscuits",
    "dildo" to "sugar", "blowjob" to "sugar", "handjob" to "sugar", "rimjob" to "sugar",
    "jizz" to "sugar", "cum" to "sugar", "cumming" to "sugar", "spunk" to "sugar",
    "orgasm" to "sugar", "queef" to "sugar", "felching" to "sugar", "fellate" to "sugar",
    "fap" to "sugar", "jerkoff" to "jerk", "wank" to "sugar", "wanker" to "jerk",
    "tosser" to "jerk", "shag" to "sugar", "douche" to "jerk", "douchebag" to "jerk",
    "douchey" to "jerk", "nutjob" to "jerk", "retard" to "jerk"
)
// Bounded randomization: each root draws from a small pool of replacements
// that all make sense for it (shit -> crap/shoot/dang), never a phrase and
// never a nonsense word. Random within the pool, no immediate repeat.
internal val DUB_POOLS = mapOf(
    // Phonetic pools: same onset/rhyme as the original so lips match.
    "shit" to listOf("shoot", "ship", "shucks"),
    "bullshit" to listOf("shoot", "ship", "shucks"),
    "fuck" to listOf("fudge", "frick", "funk"),
    "motherfucker" to listOf("fudge", "frick", "funk"),
    "bitch" to listOf("witch", "batch"),
    "damn" to listOf("darn", "dang"),
    "goddamn" to listOf("darn", "dang"),
    "hell" to listOf("heck"),
    "ass" to listOf("grass", "butt"),
    "asshole" to listOf("grass", "jerk"),
    "bastard" to listOf("biscuits", "batch"),
    "dick" to listOf("brick", "dang"),
    "cock" to listOf("sock", "brick"),
    "prick" to listOf("brick"),
    "piss" to listOf("shoot", "ship"),
    "crap" to listOf("shoot", "ship")
)
internal fun dubRoot(word: String): String {
    var w = word.lowercase().trim()
    for (suffix in listOf("ing", "ers", "er", "ed", "es", "s")) {
        if (w.endsWith(suffix) && w.length > suffix.length + 2) {
            val stem = w.dropLast(suffix.length)
            val undoubled = if (stem.length > 2 && stem.last() == stem[stem.length - 2]) stem.dropLast(1) else stem
            for (candidate in listOf(stem, stem + "e", undoubled, undoubled + "e")) {
                if (candidate in SINGLE_WORD_MAP || candidate in DUB_POOLS) return candidate
            }
        }
    }
    return w
}

class DubPlayer(context: Context) {

    private val appContext = context.applicationContext
    private var soundPool: SoundPool? = null
    private val soundIds = ArrayList<Int>()
    private val soundForms = ArrayList<String>()
    private val soundNames = ArrayList<String>()
    private val soundDurationsMs = ArrayList<Long>()
    private var lastPlayedIndex = -1
    // Session lock: one replacement per root per playback session, chosen
    // randomly from the phonetic pool once, then consistent (TV-edit style).
    private val sessionChoice = mutableMapOf<String, String>()
    private var prepared = false

    fun prepare() {
        if (prepared) return
        prepared = true
        try {
            val dir = File(appContext.cacheDir, "profanity-filter-dubs-v6")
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
            prepared = false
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
        val root = dubRoot(word)
        val allPoolWords = DUB_POOLS[root] ?: listOfNotNull(
            SINGLE_WORD_MAP[root] ?: SINGLE_WORD_MAP[word.lowercase()]
        )
        val chosen = sessionChoice.getOrPut(root) {
            if (allPoolWords.isEmpty()) "" else allPoolWords[Random.nextInt(allPoolWords.size)]
        }
        val poolWords = if (chosen.isEmpty()) allPoolWords else listOf(chosen)
        val single = soundIds.indices.filter { idx ->
            poolWords.any { soundNames[idx] == "orig_single_$it.mp3" }
        }
        // Curated fallback only: any single-word clip, never arbitrary phrases.
        val candidates = single.ifEmpty {
            soundIds.indices.filter { soundNames[it].startsWith("orig_single_") }
        }.ifEmpty { return }
        // Random within the sensible pool, never repeating the last clip.
        var index = candidates[Random.nextInt(candidates.size)]
        if (candidates.size > 1 && index == lastPlayedIndex) {
            index = candidates[(candidates.indexOf(index) + 1) % candidates.size]
        }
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
        pool.play(soundIds[index], 0.5f, 0.5f, 1, 0, rate)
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
