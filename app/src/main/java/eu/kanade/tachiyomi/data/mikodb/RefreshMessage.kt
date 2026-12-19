package eu.kanade.tachiyomi.data.mikodb

import android.content.Context
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.aniyomi.AYMR

/** User-facing line for a finished manual refresh. */
fun Context.refreshMessage(
    result: CanonicalPipelineRunner.RefreshResult,
    episodes: Boolean = false,
): String = when (result) {
    is CanonicalPipelineRunner.RefreshResult.NewItems -> pluralStringResource(
        if (episodes) AYMR.plurals.refresh_new_episodes else AYMR.plurals.refresh_new_chapters,
        result.count,
        result.count,
    )
    CanonicalPipelineRunner.RefreshResult.UpToDate -> stringResource(AYMR.strings.refresh_up_to_date)
    CanonicalPipelineRunner.RefreshResult.NoSource -> stringResource(AYMR.strings.refresh_no_source)
    is CanonicalPipelineRunner.RefreshResult.SourcesFailed -> stringResource(
        AYMR.strings.refresh_sources_failed,
        result.names.take(2).joinToString().ifBlank { "sources" },
    )
    CanonicalPipelineRunner.RefreshResult.ServerUnavailable -> stringResource(AYMR.strings.refresh_server_unavailable)
    CanonicalPipelineRunner.RefreshResult.Failed -> stringResource(AYMR.strings.refresh_failed)
}

/** Why a canonize run failed, or null when it ran (or legitimately found nothing). */
fun CanonizeWork.Outcome.failureReason(context: Context): String? = with(context) {
    when (this@failureReason) {
        is CanonizeWork.Outcome.TooManyFailures ->
            stringResource(AYMR.strings.refresh_sources_failed, failed.take(2).joinToString())
        is CanonizeWork.Outcome.NoVerifiedFeeds ->
            if (failed.isEmpty()) {
                null
            } else {
                stringResource(
                    AYMR.strings.refresh_sources_failed,
                    failed.take(2).joinToString(),
                )
            }
        CanonizeWork.Outcome.PostFailed -> stringResource(AYMR.strings.refresh_server_unavailable)
        else -> null
    }
}
