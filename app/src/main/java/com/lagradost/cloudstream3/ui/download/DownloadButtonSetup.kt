package com.lagradost.cloudstream3.ui.download

import android.content.DialogInterface
import android.net.Uri
import androidx.appcompat.app.AlertDialog
import com.google.android.material.snackbar.Snackbar
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.player.DownloadFileGenerator
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.utils.AppContextUtils.getNameFull
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.SnackbarHelper.showSnackbar
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.MainScope

object DownloadButtonSetup {
    /** Native download flow choice: original vs scrubbed copy. */
    fun showDownloadChoice(activity: android.app.Activity, onOriginal: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Download")
            .setItems(arrayOf("Download original", "Download scrubbed copy")) { _, which ->
                if (which == 0) {
                    onOriginal()
                } else {
                    android.widget.Toast.makeText(activity, "Preparing scrubbed copy (play it once first so mute windows are recorded)...", android.widget.Toast.LENGTH_LONG).show()
                    Thread {
                        val result = com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader
                            .downloadScrubbed(activity) { msg ->
                                activity.runOnUiThread {
                                    android.widget.Toast.makeText(activity, msg, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        activity.runOnUiThread {
                            val msg = when (result) {
                                is com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader.Result.Done ->
                                    "Scrubbed copy saved: ${result.file.name} (${result.mutes} mutes)"
                                is com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader.Result.Unsupported -> result.reason
                                is com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader.Result.Failed ->
                                    "Scrubbed download failed: ${result.reason}"
                            }
                            android.widget.Toast.makeText(activity, msg, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }.start()
                }
            }
            .show()
    }

    fun handleDownloadClick(click: DownloadClickEvent) {
        val id = click.data.id
        when (click.action) {
            DOWNLOAD_ACTION_DELETE_FILE -> {
                activity?.let { ctx ->
                    val builder: AlertDialog.Builder = AlertDialog.Builder(ctx)
                    val dialogClickListener =
                        DialogInterface.OnClickListener { _, which ->
                            when (which) {
                                DialogInterface.BUTTON_POSITIVE -> {
                                    VideoDownloadManager.deleteFilesAndUpdateSettings(
                                        ctx,
                                        setOf(id),
                                        MainScope()
                                    )
                                }

                                DialogInterface.BUTTON_NEGATIVE -> {
                                    // Do nothing on cancel
                                }
                            }
                        }

                    try {
                        builder.setTitle(R.string.delete_file)
                            .setMessage(
                                ctx.getString(R.string.delete_message).format(
                                    ctx.getNameFull(
                                        click.data.name,
                                        click.data.episode,
                                        click.data.season
                                    )
                                )
                            )
                            .setPositiveButton(R.string.delete, dialogClickListener)
                            .setNegativeButton(R.string.cancel, dialogClickListener)
                            .show().setDefaultFocus()
                    } catch (e: Exception) {
                        logError(e)
                        // ye you somehow fucked up formatting did you?
                    }
                }
            }

            DOWNLOAD_ACTION_PAUSE_DOWNLOAD -> {
                VideoDownloadManager.downloadEvent.invoke(
                    Pair(click.data.id, VideoDownloadManager.DownloadActionType.Pause)
                )
            }

            DOWNLOAD_ACTION_RESUME_DOWNLOAD -> {
                activity?.let { ctx ->
                    if (VideoDownloadManager.downloadStatus.containsKey(id) && VideoDownloadManager.downloadStatus[id] == VideoDownloadManager.DownloadType.IsPaused) {
                        VideoDownloadManager.downloadEvent.invoke(
                            Pair(click.data.id, VideoDownloadManager.DownloadActionType.Resume)
                        )
                    } else {
                        val pkg = VideoDownloadManager.getDownloadResumePackage(ctx, id)
                        if (pkg != null) {
                            DownloadQueueManager.addToQueue(pkg.toWrapper())
                        } else {
                            VideoDownloadManager.downloadEvent.invoke(
                                Pair(click.data.id, VideoDownloadManager.DownloadActionType.Resume)
                            )
                        }
                    }
                }
            }

            DOWNLOAD_ACTION_LONG_CLICK -> {
                activity?.let { act ->
                    val length =
                        VideoDownloadManager.getDownloadFileInfo(
                            act,
                            click.data.id
                        )?.fileLength
                            ?: 0
                    if (length > 0) {
                        // Long-press a downloaded file: scrubbed copy with
                        // mutes/dubs baked in (family-friendly fork).
                        val info = VideoDownloadManager.getDownloadFileInfo(act, click.data.id)
                        val path = info?.path?.path
                        if (path != null) {
                            android.widget.Toast.makeText(act, "Scrubbing downloaded file...", android.widget.Toast.LENGTH_SHORT).show()
                            Thread {
                                val result = com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader
                                    .scrubFile(act, java.io.File(path))
                                act.runOnUiThread {
                                    val msg = when (result) {
                                        is com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader.Result.Done ->
                                            "Scrubbed copy saved: ${result.file.name} (${result.mutes} mutes)"
                                        is com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader.Result.Unsupported -> result.reason
                                        is com.lagradost.cloudstream3.ui.player.profanityfilter.ScrubbedDownloader.Result.Failed ->
                                            "Scrub failed: ${result.reason}"
                                    }
                                    android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_LONG).show()
                                }
                            }.start()
                        } else {
                            showSnackbar(act, R.string.offline_file, Snackbar.LENGTH_LONG)
                        }
                    }
                }
            }

            DOWNLOAD_ACTION_CANCEL_PENDING -> {
                DownloadQueueManager.cancelDownload(id)
            }

            DOWNLOAD_ACTION_PLAY_FILE -> {
                activity?.let { act ->
                    val parent = getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE,
                        click.data.parentId.toString()
                    ) ?: return

                    val episodes = getKeys(DOWNLOAD_EPISODE_CACHE)
                        ?.mapNotNull {
                            getKey<DownloadObjects.DownloadEpisodeCached>(it)
                        }
                        ?.filter { it.parentId == click.data.parentId }

                    val items = mutableListOf<ExtractorUri>()
                    val allRelevantEpisodes =
                        episodes?.sortedWith(compareBy<DownloadObjects.DownloadEpisodeCached> {
                            it.season ?: 0
                        }.thenBy { it.episode })

                    allRelevantEpisodes?.forEach {
                        val keyInfo = getKey<DownloadObjects.DownloadedFileInfo>(
                            VideoDownloadManager.KEY_DOWNLOAD_INFO,
                            it.id.toString()
                        ) ?: return@forEach

                        items.add(
                            ExtractorUri(
                                // We just use a temporary placeholder for the URI,
                                // it will be updated in generateLinks().
                                // We just do this for performance since getting
                                // all paths at once can be quite expensive.
                                uri = Uri.EMPTY,
                                id = it.id,
                                parentId = it.parentId,
                                name = it.name ?: act.getString(R.string.downloaded_file),
                                season = it.season,
                                episode = it.episode,
                                headerName = parent.name,
                                tvType = parent.type,
                                basePath = keyInfo.basePath,
                                displayName = keyInfo.displayName,
                                relativePath = keyInfo.relativePath,
                            )
                        )
                    }
                    act.navigate(
                        R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                            DownloadFileGenerator(items),
                            items.indexOfFirst { it.id == click.data.id }
                        )
                    )
                }
            }
        }
    }
}