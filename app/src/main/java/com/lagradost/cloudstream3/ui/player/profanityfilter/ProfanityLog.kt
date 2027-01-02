package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Append-only diagnostic log for profanity filter testing. */
object ProfanityLog {
    private const val MAX_BYTES = 2 * 1024 * 1024

    fun file(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "profanity-filter.log")

    @Synchronized
    fun log(context: Context, message: String) {
        try {
            val f = file(context)
            if (f.exists() && f.length() > MAX_BYTES) f.writeText("")
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("[$stamp] $message\n")
            Log.i("ProfanityFilter", message)
        } catch (e: Exception) {
            // Diagnostics must never break playback.
        }
    }
}
