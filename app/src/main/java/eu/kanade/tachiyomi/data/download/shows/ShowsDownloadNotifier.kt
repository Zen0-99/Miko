package eu.kanade.tachiyomi.data.download.shows

import android.app.PendingIntent
import android.content.Context
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.download.DownloadNotificationBatch
import eu.kanade.tachiyomi.data.download.shows.model.ShowsDownload
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.lang.chop
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notificationManager
import eu.kanade.tachiyomi.util.system.notify
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import java.util.regex.Pattern
import kotlin.time.Duration.Companion.minutes

/**
 * DownloadNotifier is used to show notifications when downloading one or multiple chapters.
 *
 * @param context context of application
 */
internal class ShowsDownloadNotifier(private val context: Context) {

    private val preferences: SecurityPreferences by injectLazy()

    private val batch = DownloadNotificationBatch()

    /** Downloads still waiting, including the current one. Set by the downloader. */
    @Volatile
    var remaining: () -> Int = { 1 }

    private val progressNotificationBuilder by lazy {
        context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            setAutoCancel(false)
            setOnlyAlertOnce(true)
        }
    }

    private val errorNotificationBuilder by lazy {
        context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_ERROR) {
            setAutoCancel(false)
        }
    }

    /**
     * Status of download. Used for correct notification icon.
     */
    private var isDownloading = false

    /**
     * Shows a notification from this builder.
     *
     * @param id the id of the notification.
     */
    private fun NotificationCompat.Builder.show(id: Int) {
        context.notify(id, build())
    }

    /**
     * Dismiss the downloader's notification. Downloader error notifications use a different id, so
     * those can only be dismissed by the user.
     */
    fun dismissProgress() {
        context.notificationManager.cancel(Notifications.ID_DOWNLOAD_EPISODE_PROGRESS)
    }

    /**
     * Called when download progress changes.
     *
     * @param download download object containing download information.
     */
    fun onProgressChange(download: ShowsDownload) {
        if (batch.isNew) context.cancelNotification(Notifications.ID_DOWNLOAD_EPISODE_ERROR)
        val (position, total) = batch.position("${download.anime.title}:${download.episode.name}", remaining())
        // The progress arrives every 50 ms; two updates a second are enough.
        if (isDownloading && !batch.shouldPost(force = download.progress >= 100)) return

        with(progressNotificationBuilder) {
            if (!isDownloading) {
                setSmallIcon(android.R.drawable.stat_sys_download)
                clearActions()
                // Open download manager when clicked
                setContentIntent(
                    NotificationHandler.openAnimeDownloadManagerPendingActivity(context),
                )
                isDownloading = true
                // Pause action
                addAction(
                    R.drawable.ic_pause_24dp,
                    context.stringResource(AYMR.strings.action_stop),
                    NotificationReceiver.pauseAnimeDownloadsPendingBroadcast(context),
                )
                addAction(
                    R.drawable.ic_book_24dp,
                    context.stringResource(AYMR.strings.action_show_anime),
                    NotificationReceiver.openAnimeEntryPendingActivity(context, download.anime.id),
                )
            }

            setSubText(
                if (total > 1) {
                    context.stringResource(AYMR.strings.download_notification_position, position, total)
                } else {
                    null
                },
            )
            val downloadingProgressText = if (download.progress == 0) {
                context.stringResource(MR.strings.update_check_notification_download_in_progress)
            } else {
                context.stringResource(AYMR.strings.episode_downloading_progress, download.progress)
            }

            if (preferences.hideNotificationContent().get()) {
                setContentTitle(downloadingProgressText)
                setContentText(null)
            } else {
                val title = download.anime.title.chop(15)
                val quotedTitle = Pattern.quote(title)
                val episode = download.episode.name.replaceFirst(
                    "$quotedTitle[\\s]*[-]*[\\s]*".toRegex(RegexOption.IGNORE_CASE),
                    "",
                )
                setContentTitle("$title - $episode".chop(30))
                setContentText(downloadingProgressText)
            }
            if (download.progress == 0) {
                setProgress(100, download.progress, true)
            } else {
                setProgress(100, download.progress, false)
            }
            setOngoing(true)

            show(Notifications.ID_DOWNLOAD_EPISODE_PROGRESS)
        }
    }

    /**
     * Show notification when download is paused.
     */
    fun onPaused() {
        with(progressNotificationBuilder) {
            setContentTitle(context.stringResource(AYMR.strings.download_paused))
            setContentText(context.stringResource(AYMR.strings.download_notifier_download_paused_episodes))
            setSmallIcon(R.drawable.ic_pause_24dp)
            setProgress(0, 0, false)
            setOngoing(false)
            clearActions()
            // Open download manager when clicked
            setContentIntent(NotificationHandler.openAnimeDownloadManagerPendingActivity(context))
            // Resume action
            addAction(
                R.drawable.ic_play_arrow_24dp,
                context.stringResource(MR.strings.action_resume),
                NotificationReceiver.resumeAnimeDownloadsPendingBroadcast(context),
            )
            // Clear action
            addAction(
                R.drawable.ic_close_24dp,
                context.stringResource(MR.strings.action_cancel_all),
                NotificationReceiver.clearAnimeDownloadsPendingBroadcast(context),
            )

            show(Notifications.ID_DOWNLOAD_EPISODE_PROGRESS)
        }

        // Reset initial values
        isDownloading = false
    }

    /**
     *  Resets the state once downloads are completed.
     */
    fun onComplete() {
        dismissProgress()

        // Reset states to default
        isDownloading = false

        val done = batch.succeededCount
        if (done > 0) {
            val failed = batch.failedCount
            with(progressNotificationBuilder) {
                setContentTitle(context.stringResource(AYMR.strings.download_notification_finished))
                setContentText(
                    if (failed > 0) {
                        context.stringResource(AYMR.strings.download_notification_finished_failed, done, failed)
                    } else {
                        context.stringResource(AYMR.strings.download_notification_finished_count, done)
                    },
                )
                setSubText(null)
                setSmallIcon(android.R.drawable.stat_sys_download_done)
                setProgress(0, 0, false)
                setOngoing(false)
                setAutoCancel(true)
                setTimeoutAfter(10.minutes.inWholeMilliseconds)
                clearActions()
                setContentIntent(NotificationHandler.openAnimeDownloadManagerPendingActivity(context))

                show(Notifications.ID_DOWNLOAD_EPISODE_COMPLETE)
            }
        }
        batch.reset()
    }

    /**
     * Called when the downloader receives a warning.
     *
     * @param reason the text to show.
     * @param timeout duration after which to automatically dismiss the notification.
     * @param animeId the id of the entry being warned about
     */
    fun onWarning(reason: String, timeout: Long? = null, contentIntent: PendingIntent? = null, animeId: Long? = null) {
        with(errorNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.download_notifier_downloader_title))
            setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            setAutoCancel(true)
            clearActions()
            setContentIntent(NotificationHandler.openAnimeDownloadManagerPendingActivity(context))
            if (animeId != null) {
                addAction(
                    R.drawable.ic_book_24dp,
                    context.stringResource(AYMR.strings.action_show_anime),
                    NotificationReceiver.openAnimeEntryPendingActivity(context, animeId),
                )
            }
            setProgress(0, 0, false)
            timeout?.let { setTimeoutAfter(it) }
            contentIntent?.let { setContentIntent(it) }

            show(Notifications.ID_DOWNLOAD_EPISODE_ERROR)
        }

        // Reset download information
        isDownloading = false
    }

    /**
     * Called when the downloader receives an error. It's shown as a separate notification to avoid
     * being overwritten.
     *
     * @param error string containing error information.
     * @param episode string containing episode title.
     * @param animeId the id of the entry that the error occurred on
     */
    fun onError(error: String? = null, episode: String? = null, animeTitle: String? = null, animeId: Long? = null) {
        val key = if (animeTitle != null && episode != null) "$animeTitle:$episode" else null
        val count = batch.fail(key)
        // One notification for all failures of the run; Retry puts them back in line.
        with(errorNotificationBuilder) {
            setContentTitle(
                when {
                    count > 1 -> context.stringResource(AYMR.strings.download_notification_failed_title, count)
                    animeTitle != null -> "$animeTitle: $episode"
                    else -> context.stringResource(MR.strings.download_notifier_downloader_title)
                },
            )
            setContentText(error ?: context.stringResource(MR.strings.download_notifier_unknown_error))
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            clearActions()
            setContentIntent(NotificationHandler.openAnimeDownloadManagerPendingActivity(context))
            addAction(
                R.drawable.ic_refresh_24dp,
                context.stringResource(MR.strings.action_retry),
                NotificationReceiver.resumeAnimeDownloadsPendingBroadcast(context),
            )
            if (animeId != null && count == 1) {
                addAction(
                    R.drawable.ic_book_24dp,
                    context.stringResource(AYMR.strings.action_show_anime),
                    NotificationReceiver.openAnimeEntryPendingActivity(context, animeId),
                )
            }
            setProgress(0, 0, false)

            show(Notifications.ID_DOWNLOAD_EPISODE_ERROR)
        }

        // Reset download information
        isDownloading = false
    }
}
