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
class DubPlayer(context: Context) {

    private val appContext = context.applicationContext
    private var soundPool: SoundPool? = null
    private val soundIds = ArrayList<Int>()
    private var lastPlayedIndex = -1
    private var prepared = false

    fun prepare() {
        if (prepared) return
        prepared = true
        try {
            val dir = File(appContext.cacheDir, "profanity-filter-dubs-v2")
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
                ?.forEach { file -> soundIds.add(pool.load(file.absolutePath, 1)) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prepare dub clips", e)
        }
    }

    fun playRandom() {
        prepare()
        val pool = soundPool ?: return
        if (soundIds.isEmpty()) return
        var index = Random.nextInt(soundIds.size)
        if (soundIds.size > 1 && index == lastPlayedIndex) {
            index = (index + 1) % soundIds.size
        }
        lastPlayedIndex = index
        val rate = 0.92f + Random.nextFloat() * 0.16f
        pool.play(soundIds[index], 1f, 1f, 1, 0, rate)
    }

    fun release() {
        soundPool?.release()
        soundPool = null
        soundIds.clear()
        prepared = false
    }

    companion object {
        private const val TAG = "ProfanityFilterDub"
        private const val ASSET_NAME = "profanity_filter_dubs.zip.b64"
    }
}
