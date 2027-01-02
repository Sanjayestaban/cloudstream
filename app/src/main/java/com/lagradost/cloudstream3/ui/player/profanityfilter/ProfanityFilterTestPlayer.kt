package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.app.Activity
import android.net.Uri
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.BasicLink
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.LinkGenerator
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.NoVideoGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import java.io.File

/**
 * Built-in self-test for the profanity filter: plays a short bundled clip
 * whose subtitles contain one line per tier, so the user can verify their
 * settings before starting a movie. No network or external file needed.
 *
 * Expected with default settings (Strong ON, Moderate ON, Mild OFF):
 * line 1 audible, lines 2-3 muted, line 4 audible, line 5 audible
 * (false-positive check), line 6 audible.
 */
object ProfanityFilterTestPlayer {
    // Stored base64-encoded so the asset stays a text file in the repo.
    private const val VIDEO_ASSET = "profanity_filter_test.mp4.b64"
    private const val SUBTITLE_ASSET = "profanity_filter_test.srt"

    fun play(activity: Activity) {
        val dir = File(activity.cacheDir, "profanity-filter-test").apply { mkdirs() }
        val video = extractBase64Asset(activity, VIDEO_ASSET, File(dir, "profanity_filter_test.mp4"))
        val subtitles = extractAsset(activity, SUBTITLE_ASSET, File(dir, SUBTITLE_ASSET))

        activity.navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(
                TestGenerator(video, subtitles),
                0
            )
        )
    }

    /**
     * Plays a user-supplied video link (YouTube, direct MP4/HLS, or any site
     * an installed extractor handles) as the litmus test instead of the
     * bundled clip. Filtering depends on the extractor providing a subtitle
     * track for the link.
     */
    fun playLink(activity: Activity, url: String) {
        val normalized = normalizeVideoUrl(url)
        // NSFW guard is always on, pasted test links included.
        if (NsfwGuard.looksAdultUrl(normalized)) {
            ProfanityLog.log(activity, "custom test link blocked by NSFW guard")
            android.widget.Toast.makeText(
                activity,
                "Blocked by the NSFW guard",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        // Preflight: never open the player for a link we already know
        // cannot play. The player would flash open, find no links, pop
        // back to settings and leave only an easily missed short toast,
        // which reads as a silent no-op (Revyl 2027-01-01, fresh install
        // with no YouTube provider). Stay in settings and say why.
        val blockReason = customTestLinkBlockReason(normalized, hasYouTubeProvider())
        if (blockReason != null) {
            ProfanityLog.log(activity, "custom test link blocked: $blockReason url=$normalized")
            android.widget.Toast.makeText(
                activity,
                blockReason,
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        // YouTube is a provider, not an extractor: LinkGenerator cannot
        // resolve watch URLs. Route those through the installed provider.
        val generator = if ("youtube.com/watch" in normalized) {
            YouTubeProviderGenerator(activity.applicationContext, normalized)
        } else {
            LinkGenerator(listOf(BasicLink(normalized)), id = TEST_ID)
        }
        activity.navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(generator, 0)
        )
    }

    internal fun hasYouTubeProvider(): Boolean =
        com.lagradost.cloudstream3.APIHolder.allProviders.any {
            it.name.contains("youtube", ignoreCase = true) ||
                it.name.contains("invidious", ignoreCase = true)
        }

    /**
     * Why a custom test link cannot play right now, or null if it can be
     * attempted. Pure so the average-user failure modes are unit-tested:
     * blank link, and a YouTube link with no YouTube provider installed
     * (the fresh-install default state).
     */
    internal fun customTestLinkBlockReason(
        normalizedUrl: String,
        hasYouTubeProvider: Boolean
    ): String? = when {
        normalizedUrl.isBlank() ->
            "Paste a custom test link first"
        "youtube.com/watch" in normalizedUrl && !hasYouTubeProvider ->
            "No YouTube provider installed yet. Tap Add Official Extensions " +
                "Repo, install Youtube, then try again."
        else -> null
    }

    /**
     * Normalizes share links into the form extractors expect:
     * youtu.be/ID?si=... -> youtube.com/watch?v=ID
     */
    internal fun normalizeVideoUrl(raw: String): String {
        var url = raw.trim()
        // CloudStream share links: csredirect?redirectto=csshare:BASE64?BASE64
        // where the second part decodes to the real video URL.
        if ("csshare" in url) {
            try {
                val decoded = java.net.URLDecoder.decode(url, "UTF-8")
                val payload = decoded.substringAfter("csshare:", "")
                val encodedUrl = payload.substringAfter("?", "")
                if (encodedUrl.isNotEmpty()) {
                    url = String(
                        android.util.Base64.decode(encodedUrl, android.util.Base64.DEFAULT),
                        Charsets.UTF_8
                    )
                }
            } catch (e: Exception) {
                // Fall through with the original URL.
            }
        }
        val patterns = listOf(
            // youtu.be/ID share links
            Regex("""(?:https?://)?(?:www\.)?youtu\.be/([A-Za-z0-9_-]{6,})"""),
            // youtube.com/shorts/ID, /live/ID, /embed/ID, /v/ID
            Regex("""youtube\.com/(?:shorts|live|embed|v)/([A-Za-z0-9_-]{6,})"""),
            // youtube.com/watch?v=ID (also music.youtube.com, m.youtube.com)
            Regex("""youtube\.com/watch\?[^#]*v=([A-Za-z0-9_-]{6,})""")
        )
        for (pattern in patterns) {
            val match = pattern.find(url)
            if (match != null) {
                return "https://www.youtube.com/watch?v=${match.groupValues[1]}"
            }
        }
        return url
    }

    private fun extractBase64Asset(activity: Activity, assetName: String, target: File): File {
        val encoded = activity.assets.open(assetName).bufferedReader().use { it.readText() }
        target.writeBytes(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT))
        return target
    }

    private fun extractAsset(activity: Activity, assetName: String, target: File): File {
        activity.assets.open(assetName).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return target
    }

    private class YouTubeProviderGenerator(
        private val context: android.content.Context,
        private val url: String
    ) : NoVideoGenerator(TEST_ID) {
        private fun fail(reason: String): Boolean {
            // Never fail silently (Thomas/Revyl 2026-12-31: tap did
            // nothing, no toast). Log + tell the user why.
            ProfanityLog.log(context, "custom test link failed: $reason url=$url")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(
                    context,
                    "Custom test link failed: $reason",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            return false
        }
        override suspend fun generateLinks(
            clearCache: Boolean,
            sourceTypes: Set<ExtractorLinkType>,
            callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
            subtitleCallback: (SubtitleData) -> Unit,
            offset: Int,
            isCasting: Boolean
        ): Boolean {
            // Built-in extractor first: needs no installed provider.
            var links = 0
            var subs = 0
            try {
                com.lagradost.cloudstream3.utils.loadExtractor(
                    url,
                    null,
                    {
                        subs++
                        subtitleCallback(com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper.getSubtitleData(it))
                    },
                    {
                        links++
                        callback(it to null)
                    }
                )
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                ProfanityLog.log(context, "built-in YouTube extractor failed: ${e.javaClass.simpleName}: ${e.message}")
            }
            ProfanityLog.log(context, "built-in YouTube extractor: links=$links subtitles=$subs")
            if (links > 0) return true

            val apis = com.lagradost.cloudstream3.APIHolder.allProviders.filter {
                it.name.contains("youtube", ignoreCase = true) ||
                    it.name.contains("invidious", ignoreCase = true)
            }
            if (apis.isEmpty()) {
                return fail("no YouTube provider installed (add Official Extensions Repo, install Youtube)")
            }
            var lastError = "provider returned no links"
            for (api in apis) {
                val response = try {
                    api.load(url)
                } catch (e: Exception) {
                    lastError = "${api.name} load failed: ${e.message}"
                    null
                } ?: continue
                val candidates = listOfNotNull(
                    (response as? com.lagradost.cloudstream3.MovieLoadResponse)?.dataUrl,
                    response.url,
                    url
                ).distinct()
                for (data in candidates) {
                    var gotLink = false
                    val ok = try {
                        api.loadLinks(
                            data,
                            isCasting,
                            { subtitleCallback(com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper.getSubtitleData(it)) },
                            { gotLink = true; callback(it to null) }
                        )
                    } catch (e: Exception) {
                        lastError = "${api.name} links failed: ${e.message}"
                        false
                    }
                    if (ok && gotLink) return true
                    if (!gotLink) lastError = "${api.name} returned no links (YouTube extractor may be broken upstream)"
                }
            }
            return fail(lastError)
        }
    }

    private class TestGenerator(
        private val video: File,
        private val subtitles: File
    ) : NoVideoGenerator(TEST_ID) {
        override suspend fun generateLinks(
            clearCache: Boolean,
            sourceTypes: Set<ExtractorLinkType>,
            callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
            subtitleCallback: (SubtitleData) -> Unit,
            offset: Int,
            isCasting: Boolean
        ): Boolean {
            callback(
                null to ExtractorUri(
                    uri = Uri.fromFile(video),
                    name = "Profanity Filter Test",
                    id = TEST_ID
                )
            )
            subtitleCallback(
                SubtitleData(
                    originalName = "English",
                    nameSuffix = "test",
                    url = Uri.fromFile(subtitles).toString(),
                    // URL origin (not DOWNLOADED_FILE) so the player
                    // auto-selects this track like a streamed subtitle.
                    origin = SubtitleOrigin.URL,
                    mimeType = "application/x-subrip",
                    headers = emptyMap(),
                    languageCode = "en"
                )
            )
            return true
        }
    }

    private const val TEST_ID = 0x50524654 // "PRFT"
}
