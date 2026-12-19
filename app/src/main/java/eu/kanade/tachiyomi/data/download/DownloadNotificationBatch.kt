package eu.kanade.tachiyomi.data.download

/**
 * What the download notifications report about the downloads of one run:
 * which item is current, how many finished or failed, and when a progress
 * update may be posted. One instance per downloader.
 */
internal class DownloadNotificationBatch(
    private val minUpdateIntervalMs: Long = 500L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val started = LinkedHashSet<String>()
    private val failed = LinkedHashSet<String>()
    private var anonymousFailures = 0
    private var lastUpdate = 0L

    /** True when no item has been reported since the last [reset]. */
    @get:Synchronized
    val isNew: Boolean
        get() = started.isEmpty() && failed.isEmpty() && anonymousFailures == 0

    /**
     * Marks [key] as the current item. [remaining] counts it and everything
     * still waiting; the result is its place in the run, e.g. 3 of 20.
     */
    @Synchronized
    fun position(key: String, remaining: Int): Pair<Int, Int> {
        started += key
        val done = started.size - 1
        return (done + 1) to (done + remaining.coerceAtLeast(1))
    }

    /** At most one update per interval, unless [force]d. */
    @Synchronized
    fun shouldPost(force: Boolean = false): Boolean {
        val time = now()
        if (!force && time - lastUpdate < minUpdateIntervalMs) return false
        lastUpdate = time
        return true
    }

    /** Records a failure; [key] is null when the error isn't tied to one item. */
    @Synchronized
    fun fail(key: String?): Int {
        if (key == null) anonymousFailures++ else failed += key
        return failedCount
    }

    @get:Synchronized
    val failedCount: Int
        get() = failed.size + anonymousFailures

    @get:Synchronized
    val succeededCount: Int
        get() = started.count { it !in failed }

    @Synchronized
    fun reset() {
        started.clear()
        failed.clear()
        anonymousFailures = 0
        lastUpdate = 0L
    }
}
