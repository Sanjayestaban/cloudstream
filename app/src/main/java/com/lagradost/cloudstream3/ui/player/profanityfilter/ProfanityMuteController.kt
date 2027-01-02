package com.lagradost.cloudstream3.ui.player.profanityfilter

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Monitors Media3 [ExoPlayer] playback position and smoothly mutes audio during flagged
 * subtitle intervals with configurable lead/trail padding (`bufferMs = 250L`).
 *
 * Guarantees:
 * - Saves exact `player.volume` before muting and restores it immediately after each window,
 *   when paused/stopped/ended, when disabled, or on [detach]/[release].
 * - Never overwrites the saved volume with `0f` when seeking between muted intervals.
 * - Supports silent background subtitle loading even when visual captions are hidden.
 */
class ProfanityMuteController(
    private val context: Context,
    var bufferMs: Long = SubtitleProfanityParser.DEFAULT_BUFFER_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var subtitleLoadJob: Job? = null
    private var loadingUrl: String? = null
    private var loadedUrl: String? = null
    private var loadGeneration = 0
    private var loadedKey: String? = null

    private var player: ExoPlayer? = null

    @Volatile
    private var muteIntervals: List<SubtitleProfanityParser.MuteInterval> = emptyList()

    @Volatile
    private var isCurrentlyMuted: Boolean = false

    @Volatile
    private var savedVolume: Float = 1f

    @Volatile
    private var isFilterEnabled: Boolean = true

    @Volatile
    private var hideSubtitles: Boolean = false
    private var keepBackground: Boolean = true
    private var dubReplacements: Boolean = false
    private var dubPlayer: DubPlayer? = null
    private var pendingDub: Runnable? = null
    private val pendingCueDubs = mutableListOf<Runnable>()
    private var mutedViaVolume: Boolean = false
    // Live cue fallback for embedded subtitle tracks (no fetchable file):
    // when a rendered cue contains profanity, mute briefly from that moment.
    @Volatile private var cueMuteUntilMs: Long = 0L
    @Volatile private var lastCueText: String = ""
    @Volatile private var lastCueAtMs: Long = -10_000L
    @Volatile private var cueDubForm: String = "base"
    @Volatile private var cueDubWord: String = ""
    @Volatile private var activeRegex: Regex? = null
    // Last fallback dub (media position + word), to suppress a second
    // dub when a misplaced interval for the same word arrives late.
    @Volatile private var lastFallbackDubAtMs: Long = -1L
    @Volatile private var lastFallbackDubWord: String = ""

    /**
     * CloudStream's subtitle offset: cues are displayed at (cueTime - offset), so a
     * playback position p shows the cue whose original time is p + offset.
     */
    @Volatile
    var subtitleOffsetMs: Long = 0L
        set(value) {
            field = value
            evaluateNow()
        }

    /** True while this controller is holding the player volume at 0. */
    val isMuting: Boolean
        get() = isCurrentlyMuted

    /** Volume to restore after the current mute window (the user's pre-mute volume). */
    val volumeBeforeMute: Float
        get() = savedVolume

    /**
     * Sets the user's volume without fighting an active mute window: while muting,
     * only the volume that will be restored afterwards is changed.
     */
    fun setUserVolume(volume: Float) {
        if (isCurrentlyMuted) {
            savedVolume = volume
        } else {
            player?.volume = volume
        }
    }

    // Fail-closed gate: while the filter is on and no mute times are loaded,
    // playback is held. Every play path ends in playWhenReady, so gate that.
    private var gateClosed = false
    private var resumeWhenReady = false

    /** True while playback is held and will start by itself once filtering is ready. */
    val isHoldingPlayback: Boolean
        get() = gateClosed && resumeWhenReady

    /** Call when the app is paused or stopped, so a late subtitle cannot start playback. */
    fun cancelAutoResume() {
        resumeWhenReady = false
    }

    private val gateTimeout = Runnable {
        if (gateClosed) showBlockedMessage()
    }

    private fun showBlockedMessage() {
        ProfanityLog.log(context, "gate: still closed, no usable subtitles")
        Toast.makeText(
            context,
            "Can't filter this video yet (no usable English subtitles). " +
                "Try another source, or turn the filter off in Settings.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun closeGate() {
        val activePlayer = player ?: return
        if (!isFilterEnabled || activeRegex == null || gateClosed) return
        gateClosed = true
        resumeWhenReady = activePlayer.playWhenReady
        // A stale "ok" from the previous video would stop the forced subtitle pull.
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean("profanity_filter_last_subtitle_ok", false).apply()
        activePlayer.playWhenReady = false
        mainHandler.postDelayed(gateTimeout, GATE_MESSAGE_DELAY_MS)
        ProfanityLog.log(context, "gate: closed")
    }

    private fun openGate() {
        if (!gateClosed) return
        gateClosed = false
        mainHandler.removeCallbacks(gateTimeout)
        ProfanityLog.log(context, "gate: open")
        if (resumeWhenReady) player?.playWhenReady = true
        resumeWhenReady = false
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady && gateClosed) {
                resumeWhenReady = true
                player?.playWhenReady = false
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                evaluateNow()
                scheduleNextTick()
            } else {
                stopPolling()
                restoreVolumeIfMuted()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                stopPolling()
                restoreVolumeIfMuted()
            } else if (playbackState == Player.STATE_READY && player?.isPlaying == true) {
                evaluateNow()
                scheduleNextTick()
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            onRenderedCueText(cueGroup.cues.joinToString(" ") { it.text?.toString() ?: "" })
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            // Peer review: absolute cueMuteUntilMs would mute unrelated
            // earlier content after a seek back / source switch.
            cueMuteUntilMs = 0L
            cancelPendingCueDubs()
            evaluateNow()
        }
    }

    /**
     * Rendered-cue safety net. CloudStream replaces ExoPlayer's text
     * output with a custom TextOutput, so Player.Listener.onCues may
     * never fire in real playback (Revyl Deadpool 2026-12-31: English
     * subtitles visible, subtitle fetch failed, profanity audible).
     * CS3IPlayer's customTextOutput calls this with every rendered cue.
     */
    fun onRenderedCueText(text: String) {
        if (!isFilterEnabled) return
        val regex = activeRegex ?: return
        if (text.isBlank()) return
        // onCues + customTextOutput can both fire for the same cue.
        val cueNow = player?.currentPosition ?: return
        if (text == lastCueText && cueNow - lastCueAtMs in 0..2000L) return
        lastCueText = text
        lastCueAtMs = cueNow
            val uncensored = text.replace(Regex("""\[\s*(?:_[\s_]*|expletive|profanity|censored)\s*\]|\b\w\*{2,}\w*|(?<!\w)_{3,}(?!\w)""", RegexOption.IGNORE_CASE), " fuck ")
            val clean = SubtitleProfanityParser.stripSdhDescriptions(
                SubtitleProfanityParser.stripFormattingTags(uncensored), regex
            )
            val matches = regex.findAll(clean).toList()
            val match = matches.firstOrNull() ?: return
            val activePlayer = player ?: return
            // Safety net (Revyl Deadpool ~14:43 leak): intervals loaded from
            // the subtitle file can still miss a rendered cue (timing/text
            // mismatch in the fetched file). Mute from the rendered cue
            // itself unless a loaded interval genuinely covers this word:
            // overlapping now, or anchored near the word's estimated
            // position in this cue. A late interval (anchor far after the
            // estimate) does NOT cover — Revyl Superbad 2026-12-31 showed
            // original-then-dub because such an interval suppressed this
            // fallback, then muted/dubbed after the word was spoken. The
            // late interval's own dub is suppressed as a duplicate below.
            val nowMs = activePlayer.currentPosition + subtitleOffsetMs
            val window = SubtitleProfanityParser.cueFallbackWindow(
                clean, matches.map { it.range }
            )
            val covered = SubtitleProfanityParser.cueFallbackCovered(
                muteIntervals, nowMs, nowMs + window.dubDelayMs,
                match.value.lowercase()
            )
            if (covered) return
            cueDubWord = match.value.lowercase()
            cueDubForm = when {
                match.value.length >= 10 && match.value.endsWith("ing", true) -> "longing"
                match.value.length >= 10 -> "long"
                match.value.endsWith("ing", true) -> "ing"
                match.value.endsWith("ed", true) -> "ed"
                match.value.endsWith("er", true) -> "er"
                else -> "base"
            }
            // Fixed 1.8s from render leaked late-cue swears (dub early,
            // swear audible after expiry). window (above) estimates word
            // positions from cue length: mute until the last match's
            // estimated end, dub at the first match's estimated position.
            val cueStartMs = activePlayer.currentPosition
            cueMuteUntilMs = maxOf(cueMuteUntilMs, cueStartMs + window.muteForMs)
            ProfanityLog.log(context, "cue fallback mute at ${cueStartMs}ms for ${window.muteForMs}ms dubDelay=${window.dubDelayMs}ms matches=${matches.size} form=$cueDubForm intervals=${muteIntervals.size} text=${clean.take(120)}")
            evaluateNow()
            scheduleNextTick()
            scheduleCueFallbackDub(cueStartMs + window.dubDelayMs, window.dubDelayMs)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val activePlayer = player ?: return
            if (!isFilterEnabled || !activePlayer.isPlaying) {
                restoreVolumeIfMuted()
                return
            }
            evaluatePosition(activePlayer, activePlayer.currentPosition + subtitleOffsetMs)
            mainHandler.postDelayed(this, pollIntervalMs)
        }
    }

    /**
     * Attaches this controller to an active Media3 [ExoPlayer] instance and refreshes preferences.
     */
    fun attach(exoPlayer: ExoPlayer) {
        if (player === exoPlayer) {
            refreshSettings()
            return
        }
        detach()
        player = exoPlayer
        refreshSettings()
        exoPlayer.addListener(playerListener)
        closeGate()
        // Preload dub clips so the first mute is not silent while
        // SoundPool decodes 139 MP3s.
        if (dubPlayer == null) {
            dubPlayer = DubPlayer(context).also { Thread { it.prepare() }.start() }
        }
        if (exoPlayer.isPlaying) {
            evaluateNow()
            scheduleNextTick()
        }
    }

    /**
     * Detaches from the current [ExoPlayer], stops polling, cancels in-flight subtitle fetches,
     * and restores original volume if muted.
     */
    fun detach() {
        cueMuteUntilMs = 0L
        cancelPendingCueDubs()
        stopPolling()
        subtitleLoadJob?.cancel()
        subtitleLoadJob = null
        player?.removeListener(playerListener)
        mainHandler.removeCallbacks(gateTimeout)
        gateClosed = false
        resumeWhenReady = false
        restoreVolumeIfMuted()
        player = null
    }

    /**
     * Releases all resources. Call from `CS3IPlayer.releasePlayer()` or fragment `onDestroyView()`.
     */
    fun release() {
        dubPlayer?.release()
        dubPlayer = null
        detach()
        muteIntervals = emptyList()
        scope.cancel()
    }

    /**
     * Re-reads user preferences from SharedPreferences.
     */
    fun refreshSettings(): ProfanityDictionary.FilterConfig {
        val config = ProfanityDictionary.loadConfig(context)
        activeRegex = ProfanityDictionary.buildActiveRegex(context)
        isFilterEnabled = config.enabled
        hideSubtitles = config.enabled && config.hideSubtitles
        keepBackground = config.keepBackground
        dubReplacements = config.dubReplacements
        if (!isFilterEnabled || activeRegex == null) {
            openGate()
        }
        if (!isFilterEnabled) {
            stopPolling()
            restoreVolumeIfMuted()
        } else if (player?.isPlaying == true && muteIntervals.isNotEmpty()) {
            scheduleNextTick()
        }
        return config
    }

    /**
     * Returns true when visual subtitles should be suppressed while audio filtering stays active.
     */
    fun shouldHideVisualSubtitles(): Boolean = hideSubtitles

    /**
     * Clears currently loaded mute intervals and restores volume immediately.
     */
    fun clearIntervals() {
        // Do not cancel in-flight subtitle load: player reloads call this repeatedly
        // and were killing applyIntervals before mutes ever loaded (Revyl Deadpool).
        loadedUrl = null
        // Intervals are gone, so the same URL must be loadable again;
        // otherwise a reload clears mutes and dedupe blocks re-fetch
        // until the user manually re-selects a different track.
        loadedKey = null
        muteIntervals = emptyList()
        stopPolling()
        restoreVolumeIfMuted()
        closeGate()
    }

    /**
     * Loads and parses a subtitle file in the background from an `http(s)://` or `file://` URL.
     * Safe to call even when ExoPlayer's visual subtitle rendering is disabled.
     */
    data class SubtitleCandidate(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val mimeTypeOrName: String? = null,
        val name: String? = null
    )

    fun loadSubtitleFromUrl(
        url: String,
        headers: Map<String, String> = emptyMap(),
        mimeTypeOrName: String? = null,
        fallbacks: List<SubtitleCandidate> = emptyList(),
        name: String? = null
    ) {
        val config = refreshSettings()
        if (!config.enabled || url.isBlank()) {
            clearIntervals()
            return
        }

        val regex = ProfanityDictionary.buildActiveRegex(context)
        if (regex == null) {
            clearIntervals()
            return
        }

        // Ordered candidates: selected/first English track first, then the
        // other external English tracks. Revyl Deadpool: the plain
        // "English" track fetch-failed while "English BLU-RAY" worked, but
        // only after manual re-select. Try each until one yields cues.
        // Rank release-tagged tracks (BLU-RAY/WEB-DL/...) ahead of a generic
        // "English" track: on c6b99008 the generic track fetched fine but
        // its timing ran late, so the original word was audible right
        // before each dub, while the BLU-RAY track muted cleanly.
        val candidates = rankSubtitleCandidates(
            (listOf(SubtitleCandidate(url, headers, mimeTypeOrName, name)) + fallbacks)
                .filter { it.url.isNotBlank() }
                .distinctBy { it.url }
        )
        val key = candidates.joinToString(",") { it.url } + "|" + config.toString()
        if (key == loadingUrl || key == loadedKey) return
        closeGate()
        loadingUrl = key
        val gen = ++loadGeneration
        subtitleLoadJob?.cancel()
        subtitleLoadJob = scope.launch {
            var chosen: SubtitleCandidate? = null
            var rawText: String? = null
            var formatHint = SubtitleProfanityParser.SubtitleFormat.AUTO
            for ((index, candidate) in candidates.withIndex()) {
                val hint = SubtitleProfanityParser.formatFromHint(candidate.mimeTypeOrName ?: candidate.url)
                val text = runCatching { fetchSubtitleText(candidate.url, candidate.headers) }
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        Log.w(TAG, "Failed to load subtitle for profanity filter: ${candidate.url}", it)
                        ProfanityLog.log(context, "subtitle fetch failed: ${candidate.url} (${it.message})")
                    }
                    .getOrNull()
                val cues = text?.let { SubtitleProfanityParser.parse(it, hint).size } ?: 0
                if (text != null && cues > 0) {
                    chosen = candidate; rawText = text; formatHint = hint
                    if (index > 0) ProfanityLog.log(context, "subtitle fallback candidate ${index + 1}/${candidates.size} worked: ${candidate.url}")
                    break
                }
                ProfanityLog.log(context, "subtitle candidate ${index + 1}/${candidates.size} unusable (cues=$cues): ${candidate.url}")
            }
            if (chosen == null || rawText == null) {
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
                    .putBoolean("profanity_filter_last_subtitle_ok", false).apply()
                mainHandler.post {
                    Toast.makeText(
                        context,
                        "Profanity filter: subtitle fetch failed",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                withContext(Dispatchers.Main.immediate) { if (gen == loadGeneration) { loadingUrl = null; clearIntervals() } }
                return@launch
            }
            val cueCount = SubtitleProfanityParser.parse(rawText, formatHint).size
            ProfanityLog.log(context, "subtitle fetched: bytes=${rawText.length} cues=$cueCount format=$formatHint precise=${config.preciseMuting} mild=${config.muteMild} name=${chosen.name} url=${chosen.url}")

            val intervals = SubtitleProfanityParser.parseAndFindMuteIntervals(
                rawContent = rawText,
                profanityRegex = regex,
                formatHint = formatHint,
                bufferMs = bufferMs,
                precise = config.preciseMuting
            )
            withContext(Dispatchers.Main.immediate) {
                if (gen != loadGeneration) return@withContext
                loadedUrl = chosen.url
                loadedKey = key
                loadingUrl = null
                applyIntervals(intervals)
            }
        }
    }

    /**
     * Directly parses raw subtitle text (e.g., from an in-memory cache or local resource).
     */
    fun loadSubtitleFromString(
        rawContent: String,
        mimeTypeOrName: String? = null
    ) {
        val config = refreshSettings()
        if (!config.enabled || rawContent.isBlank()) {
            clearIntervals()
            return
        }
        val regex = ProfanityDictionary.buildActiveRegex(context)
        if (regex == null) {
            clearIntervals()
            return
        }
        val formatHint = SubtitleProfanityParser.formatFromHint(mimeTypeOrName)
        subtitleLoadJob?.cancel()
        subtitleLoadJob = scope.launch {
            val intervals = SubtitleProfanityParser.parseAndFindMuteIntervals(
                rawContent = rawContent,
                profanityRegex = regex,
                formatHint = formatHint,
                bufferMs = bufferMs,
                precise = config.preciseMuting
            )
            withContext(Dispatchers.Main.immediate) {
                applyIntervals(intervals)
            }
        }
    }

    private fun applyIntervals(intervals: List<SubtitleProfanityParser.MuteInterval>) {
        muteIntervals = intervals
        openGate()
        ScrubbedDownloader.recordIntervals(context, intervals)
        Log.d(TAG, "Loaded ${intervals.size} profanity mute interval(s) (buffer=${bufferMs}ms)")
        Toast.makeText(
            context,
            "Profanity filter: ${intervals.size} mute(s) loaded",
            Toast.LENGTH_SHORT
        ).show()
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean("profanity_filter_last_subtitle_ok", true).apply()
        val build = runCatching {
            context.assets.open("git-hash.txt").bufferedReader().use { it.readText().trim() }
        }.getOrDefault("unknown")
        ProfanityLog.log(context, "intervals loaded: ${intervals.size} build=$build offsetMs=$subtitleOffsetMs")
        intervals.withIndex().chunked(10).forEach { chunk ->
            ProfanityLog.log(context, chunk.joinToString(" ") { (i, v) ->
                "#$i ${v.startMs}-${v.endMs} dubAt=${v.dubAtMs} word=${v.dubWord}"
            })
        }
        val activePlayer = player ?: return
        if (isFilterEnabled && intervals.isNotEmpty() && activePlayer.isPlaying) {
            evaluateNow()
            scheduleNextTick()
        } else {
            restoreVolumeIfMuted()
        }
    }

    private fun evaluateNow() {
        val activePlayer = player ?: return
        evaluatePosition(activePlayer, activePlayer.currentPosition + subtitleOffsetMs)
    }

    private fun evaluatePosition(activePlayer: ExoPlayer, positionMs: Long) {
        if (!isFilterEnabled) {
            restoreVolumeIfMuted()
            return
        }
        val activeInterval = muteIntervals.firstOrNull { positionMs in it.startMs..it.endMs }
        val cueMuting = activePlayer.currentPosition < cueMuteUntilMs
        val shouldMute = activeInterval != null || cueMuting
        if (shouldMute && !isCurrentlyMuted) {
            if (keepBackground) {
                DialogueSuppressor.active = true
                // Belt: suppressor alone leaked dialogue in Revyl (dub over swear).
                // Duck volume hard too; background returns after window.
                savedVolume = activePlayer.volume
                activePlayer.volume = 0f
                mutedViaVolume = true
            } else {
                // Capture the exact pre-mute volume only when transitioning unmuted -> muted.
                savedVolume = activePlayer.volume
                activePlayer.volume = 0f
                mutedViaVolume = true
            }
            isCurrentlyMuted = true
            ProfanityLog.log(context, "mute ON pos=${activePlayer.currentPosition} offsetMs=$subtitleOffsetMs " +
                (activeInterval?.let { "interval=${it.startMs}-${it.endMs} word=${it.dubWord}" }
                    ?: "cueFallback until=$cueMuteUntilMs"))
            val duplicateFallbackDub = activeInterval != null &&
                activeInterval.dubWord.isNotEmpty() &&
                activeInterval.dubWord == lastFallbackDubWord &&
                lastFallbackDubAtMs >= 0L &&
                positionMs - lastFallbackDubAtMs in 0..FALLBACK_DUB_SUPPRESS_MS
            // Cue-fallback mutes (no interval) dub via scheduleCueFallbackDub
            // at the estimated word position; dubbing here too would fire
            // at cue start over clean dialogue and double the replacement.
            if (dubReplacements && !duplicateFallbackDub && activeInterval != null) {
                // Mute may cover the whole cue, but the dub lands at the
                // estimated word position inside it, not the window start.
                val dubAt = activeInterval?.dubAtMs ?: -1L
                // dubAt-position is media time; postDelayed is wall-clock.
                // At 2x the dub would fire late by half the delay, so divide
                // by playback speed (peer review residual A).
                val speed = activePlayer.playbackParameters.speed.takeIf { it > 0f } ?: 1f
                val delayMs = if (activeInterval != null && dubAt > positionMs) {
                    ((dubAt - positionMs) / speed).toLong()
                } else 0L
                if (delayMs > 0L && activeInterval != null && dubAt <= activeInterval.endMs) {
                    scheduleDub(activeInterval, delayMs)
                } else {
                    playDubNow(activeInterval)
                }
            }
        } else if (!shouldMute && isCurrentlyMuted) {
            cancelPendingDub()
            DialogueSuppressor.active = false
            if (mutedViaVolume) {
                activePlayer.volume = savedVolume
                mutedViaVolume = false
            }
            isCurrentlyMuted = false
            ProfanityLog.log(context, "mute OFF pos=${activePlayer.currentPosition}")
        }
    }

    private fun playDubNow(interval: SubtitleProfanityParser.MuteInterval?) {
        if (interval == null) {
            lastFallbackDubAtMs = (player?.currentPosition ?: 0L) + subtitleOffsetMs
            lastFallbackDubWord = cueDubWord
        }
        val player = dubPlayer ?: DubPlayer(context).also { dubPlayer = it; Thread { it.prepare() }.start() }
        player.playRandom(
            interval?.dubForm ?: cueDubForm,
            // Warp to the word, not a whole long cue: cap the window so the
            // clip does not slow-motion across a multi-second mute.
            interval?.let { minOf(it.endMs - it.startMs, MAX_DUB_WARP_WINDOW_MS) } ?: 1200L,
            interval?.dubWord ?: cueDubWord
        )
    }

    private fun scheduleDub(interval: SubtitleProfanityParser.MuteInterval, delayMs: Long) {
        cancelPendingDub()
        val runnable = Runnable {
            pendingDub = null
            if (!isCurrentlyMuted || !dubReplacements) return@Runnable
            val pos = (player?.currentPosition ?: return@Runnable) + subtitleOffsetMs
            when {
                pos > interval.endMs -> Unit // seeked past it; stay silent
                pos < interval.dubAtMs - DUB_EARLY_TOLERANCE_MS -> {
                    val speed = player?.playbackParameters?.speed?.takeIf { it > 0f } ?: 1f
                    scheduleDub(interval, ((interval.dubAtMs - pos) / speed).toLong()) // seeked back
                }
                interval.dubWord.isNotEmpty() &&
                    interval.dubWord == lastFallbackDubWord &&
                    lastFallbackDubAtMs >= 0L &&
                    pos - lastFallbackDubAtMs in 0..FALLBACK_DUB_SUPPRESS_MS -> Unit
                else -> playDubNow(interval)
            }
        }
        pendingDub = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingDub() {
        pendingDub?.let { mainHandler.removeCallbacks(it) }
        pendingDub = null
    }

    /**
     * Dub for a rendered-cue fallback mute, delayed to the flagged word's
     * estimated position in the cue. Independent of the mute transition so
     * a cue arriving while already muted still gets its replacement, and
     * several close cues each keep theirs. Seek guard: if playback is no
     * longer near the target position when it fires, stay silent.
     */
    private fun scheduleCueFallbackDub(targetPositionMs: Long, delayMs: Long) {
        if (!dubReplacements) return
        val word = cueDubWord
        val form = cueDubForm
        lateinit var runnable: Runnable
        runnable = Runnable {
            pendingCueDubs.remove(runnable)
            val activePlayer = player ?: return@Runnable
            if (!isFilterEnabled || !dubReplacements || !activePlayer.isPlaying) return@Runnable
            if (kotlin.math.abs(activePlayer.currentPosition - targetPositionMs) > CUE_DUB_SEEK_TOLERANCE_MS) {
                return@Runnable
            }
            lastFallbackDubAtMs = activePlayer.currentPosition + subtitleOffsetMs
            lastFallbackDubWord = word
            val dub = dubPlayer ?: DubPlayer(context).also { dubPlayer = it; Thread { it.prepare() }.start() }
            dub.playRandom(form, 1200L, word)
        }
        pendingCueDubs.add(runnable)
        // delayMs is media time; postDelayed is wall-clock (see residual A).
        val speed = player?.playbackParameters?.speed?.takeIf { it > 0f } ?: 1f
        mainHandler.postDelayed(runnable, (delayMs / speed).toLong())
    }

    private fun cancelPendingCueDubs() {
        pendingCueDubs.forEach { mainHandler.removeCallbacks(it) }
        pendingCueDubs.clear()
    }

    private fun restoreVolumeIfMuted() {
        cancelPendingDub()
        cancelPendingCueDubs()
        DialogueSuppressor.active = false
        val activePlayer = player
        if (isCurrentlyMuted) {
            ProfanityLog.log(context, "mute OFF (reset) pos=${activePlayer?.currentPosition}")
            if (activePlayer != null && mutedViaVolume) {
                activePlayer.volume = savedVolume
            }
            mutedViaVolume = false
            isCurrentlyMuted = false
        }
    }

    private fun scheduleNextTick() {
        mainHandler.removeCallbacks(pollRunnable)
        if (player != null && isFilterEnabled) {
            mainHandler.postDelayed(pollRunnable, pollIntervalMs)
        }
    }

    private fun stopPolling() {
        mainHandler.removeCallbacks(pollRunnable)
    }

    /**
     * Binary search over sorted, merged [intervals] in O(log n).
     */
    private fun isInMuteInterval(
        positionMs: Long,
        intervals: List<SubtitleProfanityParser.MuteInterval>
    ): Boolean {
        var low = 0
        var high = intervals.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val interval = intervals[mid]
            when {
                positionMs < interval.startMs -> high = mid - 1
                positionMs > interval.endMs -> low = mid + 1
                else -> return true
            }
        }
        return false
    }

    private fun fetchSubtitleText(url: String, headers: Map<String, String>): String {
        if (url.startsWith("file://", ignoreCase = true)) {
            val path = Uri.parse(url).path ?: return ""
            return File(path).readText(Charsets.UTF_8)
        }
        if (url.startsWith("content://", ignoreCase = true)) {
            return context.contentResolver.openInputStream(Uri.parse(url))
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        }
        // Manual redirect loop: HttpURLConnection will not follow http -> https.
        var currentUrl = url
        repeat(MAX_REDIRECTS + 1) { attempt ->
            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
                // Many subtitle hosts 403 the default Java user agent.
                setRequestProperty("User-Agent", DEFAULT_USER_AGENT)
                setRequestProperty("Accept-Encoding", "gzip")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                    if (!location.isNullOrBlank() && attempt < MAX_REDIRECTS) {
                        currentUrl = URL(URL(currentUrl), location).toString()
                        return@repeat
                    }
                    throw IllegalStateException("HTTP $code fetching subtitle (no Location)")
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code fetching subtitle")
                }
                val textCharset = connection.contentType
                    ?.substringAfter("charset=", "")
                    ?.trim()?.trim('"')
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { runCatching { charset(it) }.getOrNull() }
                    ?: Charsets.UTF_8
                val stream = if (connection.contentEncoding?.contains("gzip", true) == true) {
                    java.util.zip.GZIPInputStream(connection.inputStream)
                } else {
                    connection.inputStream
                }
                return stream.bufferedReader(textCharset).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }
        throw IllegalStateException("Too many redirects fetching subtitle")
    }

    companion object {
        private val RELEASE_TAG = Regex(
            """(?i)\b(blu-?ray|bdrip|brrip|web-?dl|webrip|hdrip|dvdrip|hdtv)\b""")
        private val SDH_TAG = Regex("""(?i)\b(sdh|hi|hearing impaired|cc)\b""")

        /**
         * Stable ranking of English subtitle candidates for mute timing:
         * release-tagged tracks first (synced to a specific release),
         * then other named tracks, then a bare generic "English" track;
         * SDH/HI tracks last within their tier. Original order is kept
         * inside each tier.
         */
        internal fun rankSubtitleCandidates(
            candidates: List<SubtitleCandidate>
        ): List<SubtitleCandidate> = candidates.sortedBy { candidate ->
            val name = candidate.name.orEmpty()
            val tier = when {
                RELEASE_TAG.containsMatchIn(name) -> 0
                name.isBlank() ||
                    name.equals("english", ignoreCase = true) -> 2
                else -> 1
            }
            if (tier > 0 && SDH_TAG.containsMatchIn(name)) 3 else tier
        }

        private const val TAG = "ProfanityMuteController"
        private const val GATE_MESSAGE_DELAY_MS = 30_000L
        private const val DEFAULT_POLL_INTERVAL_MS = 50L
        private const val MAX_DUB_WARP_WINDOW_MS = 1500L
        private const val DUB_EARLY_TOLERANCE_MS = 300L
        // After a fallback dub, suppress a second dub for the same word
        // from a late-arriving interval within this span.
        private const val FALLBACK_DUB_SUPPRESS_MS = 4000L
        // A delayed cue-fallback dub only fires near its target position.
        private const val CUE_DUB_SEEK_TOLERANCE_MS = 1500L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_REDIRECTS = 5
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
