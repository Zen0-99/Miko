package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import logcat.asLog
import logcat.logcat
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [block] up to [attempts] times, doubling the wait between tries.
 * The last failure is thrown to the caller.
 *
 * A source's own timeout is a `CancellationException` too, so "are we
 * cancelled?" is asked of the coroutine, not of the exception type —
 * otherwise a slow source would skip its retries.
 */
internal suspend fun <T> retryDownload(
    attempts: Int = 3,
    firstDelay: Duration = 2.seconds,
    block: suspend () -> T,
): T {
    var wait = firstDelay
    repeat(attempts - 1) {
        try {
            return block()
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            logcat("Download", LogPriority.WARN) {
                "Attempt ${it + 1} of $attempts failed: ${e.asLog()}"
            }
        }
        delay(wait)
        wait *= 2
    }
    return block()
}

/**
 * Moves a finished temporary file to its final name. `renameTo` reports failure
 * by returning false, which would leave a "finished" download nobody can find.
 */
internal fun UniFile.renameOrThrow(name: String) {
    if (!renameTo(name)) throw IOException("Could not save \"$name\" to the downloads folder")
}
