package eu.kanade.tachiyomi.data.download.novel

import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.download.DownloadNotificationBatch
import eu.kanade.tachiyomi.data.download.novel.model.NovelDownload
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.lang.chop
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import kotlin.time.Duration.Companion.minutes

/**
 * Notifications of the novel downloader. Own ids and actions, so they never
 * mix with the manga or show downloads.
 */
internal class NovelDownloadNotifier(private val context: Context) {

    private val preferences: SecurityPreferences by injectLazy()

    private val batch = DownloadNotificationBatch()

    /** Downloads still waiting, including the current one. Set by the downloader. */
    @Volatile
    var remaining: () -> Int = { 1 }

    private val progressNotificationBuilder by lazy {
        context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setAutoCancel(false)
            setOnlyAlertOnce(true)
        }
    }

    private val errorNotificationBuilder by lazy {
        context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_ERROR) {
            setAutoCancel(false)
        }
    }

    private var isDownloading = false

    private fun openDownloads() = NotificationHandler.openNovelDownloadManagerPendingActivity(context)

    private fun NotificationCompat.Builder.show(id: Int) {
        context.notify(id, build())
    }

    fun dismissProgress() {
        context.cancelNotification(Notifications.ID_DOWNLOAD_NOVEL_PROGRESS)
    }

    fun onProgressChange(download: NovelDownload) {
        if (batch.isNew) context.cancelNotification(Notifications.ID_DOWNLOAD_NOVEL_ERROR)
        val (position, total) = batch.position(download.key(), remaining())
        if (isDownloading && !batch.shouldPost()) return

        with(progressNotificationBuilder) {
            if (!isDownloading) {
                setSmallIcon(android.R.drawable.stat_sys_download)
                clearActions()
                setContentIntent(openDownloads())
                isDownloading = true
                addAction(
                    R.drawable.ic_pause_24dp,
                    context.stringResource(MR.strings.action_pause),
                    NotificationReceiver.pauseNovelDownloadsPendingBroadcast(context),
                )
            }

            if (preferences.hideNotificationContent().get()) {
                setContentTitle(context.stringResource(MR.strings.download_notifier_downloader_title))
                setContentText(null)
            } else {
                setContentTitle(download.novel.title.chop(30))
                setContentText(download.chapter.name.chop(40))
            }
            setSubText(position.ofTotal(total))

            // A chapter's text arrives in one request, so there is no progress to show.
            setProgress(0, 0, true)
            setOngoing(true)

            show(Notifications.ID_DOWNLOAD_NOVEL_PROGRESS)
        }
    }

    fun onPaused() {
        with(progressNotificationBuilder) {
            setContentTitle(context.stringResource(AYMR.strings.download_paused))
            setContentText(context.stringResource(MR.strings.download_notifier_download_paused))
            setSubText(null)
            setSmallIcon(R.drawable.ic_pause_24dp)
            setProgress(0, 0, false)
            setOngoing(false)
            clearActions()
            setContentIntent(openDownloads())
            addAction(
                R.drawable.ic_play_arrow_24dp,
                context.stringResource(MR.strings.action_resume),
                NotificationReceiver.resumeNovelDownloadsPendingBroadcast(context),
            )
            addAction(
                R.drawable.ic_close_24dp,
                context.stringResource(MR.strings.action_cancel_all),
                NotificationReceiver.clearNovelDownloadsPendingBroadcast(context),
            )

            show(Notifications.ID_DOWNLOAD_NOVEL_PROGRESS)
        }

        isDownloading = false
    }

    /** The queue is done: replaces the progress with a short summary. */
    fun onComplete() {
        dismissProgress()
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
                setContentIntent(openDownloads())

                show(Notifications.ID_DOWNLOAD_NOVEL_COMPLETE)
            }
        }
        batch.reset()
    }

    fun onWarning(reason: String, timeout: Long? = null, contentIntent: PendingIntent? = null) {
        with(errorNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.download_notifier_downloader_title))
            setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            setAutoCancel(true)
            clearActions()
            setContentIntent(openDownloads())
            setProgress(0, 0, false)
            timeout?.let { setTimeoutAfter(it) }
            contentIntent?.let { setContentIntent(it) }

            show(Notifications.ID_DOWNLOAD_NOVEL_ERROR)
        }

        isDownloading = false
    }

    /**
     * One notification for all failures of the run: the item itself when it is
     * the only one, otherwise a count. Retry puts the failed items back in line.
     */
    fun onError(error: String? = null, chapter: String? = null, novelTitle: String? = null, novelId: Long? = null) {
        val key = if (novelTitle != null && chapter != null) "$novelTitle:$chapter" else null
        val count = batch.fail(key)
        with(errorNotificationBuilder) {
            setContentTitle(
                if (count == 1 && novelTitle != null) {
                    "$novelTitle: $chapter"
                } else if (count > 1) {
                    context.stringResource(AYMR.strings.download_notification_failed_title, count)
                } else {
                    context.stringResource(MR.strings.download_notifier_downloader_title)
                },
            )
            setContentText(error ?: context.stringResource(MR.strings.download_notifier_unknown_error))
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            clearActions()
            setContentIntent(openDownloads())
            addAction(
                R.drawable.ic_refresh_24dp,
                context.stringResource(MR.strings.action_retry),
                NotificationReceiver.resumeNovelDownloadsPendingBroadcast(context),
            )
            setProgress(0, 0, false)

            show(Notifications.ID_DOWNLOAD_NOVEL_ERROR)
        }

        isDownloading = false
    }

    private fun NovelDownload.key() = "${novel.title}:${chapter.name}"

    private fun Int.ofTotal(total: Int): String? {
        return if (total > 1) context.stringResource(AYMR.strings.download_notification_position, this, total) else null
    }
}
