package eu.kanade.tachiyomi.data.download.novel

import android.content.Context
import eu.kanade.tachiyomi.data.download.downloadBlockedReason
import eu.kanade.tachiyomi.data.download.novel.model.NovelDownload
import eu.kanade.tachiyomi.data.download.renameOrThrow
import eu.kanade.tachiyomi.data.download.retryDownload
import eu.kanade.tachiyomi.novelsource.model.SNovelChapter
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.collection.novel.interactor.GetNovelCollections
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.novel.model.Novel
import tachiyomi.domain.items.chapter.model.NovelChapter
import tachiyomi.domain.source.novel.service.NovelSourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Duration.Companion.seconds

class NovelDownloader(
    private val context: Context,
    private val provider: NovelDownloadProvider,
    private val cache: NovelDownloadCache,
    private val sourceManager: NovelSourceManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val getCollections: GetNovelCollections = Injekt.get(),
    private val canonRouter: eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter = Injekt.get(),
) {

    private val store = NovelDownloadStore(context)

    private val _queueState = MutableStateFlow<List<NovelDownload>>(emptyList())
    val queueState = _queueState.asStateFlow()

    private val notifier by lazy {
        NovelDownloadNotifier(context).also { notifier ->
            // For "3 of 20": what is left, including the current download
            notifier.remaining = {
                queueState.value.count {
                    it.status == NovelDownload.State.QUEUE || it.status == NovelDownload.State.DOWNLOADING
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The running download loop, null while nothing runs. */
    private val downloaderJob = MutableStateFlow<Job?>(null)

    /** The worker the downloader currently runs for, see [run]. */
    @Volatile
    private var runner: Any? = null

    val isRunning: Boolean
        get() = downloaderJob.value?.isActive ?: false

    /**
     * Whether the user paused the downloads. Stays set until they are started
     * again, so adding to a paused queue doesn't restart it.
     */
    @Volatile
    var isPaused: Boolean = false
        private set

    /** Loads the queue saved by the previous app run. */
    private val restored: Job = scope.launch {
        addAllToQueue(store.restore())
    }

    init {
        // The network choice is part of the worker's constraints, so a worker
        // that is running or waiting has to be replaced when it changes.
        downloadPreferences.downloadOnlyOverWifi().changes()
            .drop(1)
            .onEach { if (NovelDownloadJob.isActive(context)) NovelDownloadJob.start(context) }
            .launchIn(scope)
    }

    fun start(): Boolean {
        if (isRunning || queueState.value.isEmpty()) {
            return false
        }

        val pending = queueState.value.filter { it.status != NovelDownload.State.DOWNLOADED }
        pending.forEach { if (it.status != NovelDownload.State.QUEUE) it.status = NovelDownload.State.QUEUE }

        isPaused = false

        launchDownloaderJob()

        return pending.isNotEmpty()
    }

    /**
     * Runs the queue for a worker and returns once nothing is left to do or the
     * user paused it. When the worker is cancelled — the network went away —
     * unfinished downloads go back to waiting, and continue when the worker is
     * started again.
     */
    suspend fun run() {
        restored.join()
        val token = Any()
        runner = token
        start()
        try {
            // Queue edits stop and restart the loop, so only a lasting stop counts.
            downloaderJob.debounce(1.seconds).first { it == null }
        } catch (e: CancellationException) {
            // A replacement worker may already have taken over.
            if (runner === token && isRunning) {
                interrupt()
                context.downloadBlockedReason(downloadPreferences.downloadOnlyOverWifi().get())
                    ?.let { notifier.onWarning(it) }
            }
            throw e
        }
    }

    /**
     * Stops the downloader.
     */
    fun stop() {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == NovelDownload.State.DOWNLOADING }
            .forEach { it.status = NovelDownload.State.ERROR }

        if (isPaused && queueState.value.isNotEmpty()) {
            notifier.onPaused()
        } else {
            isPaused = false
            notifier.onComplete()
        }

        NovelDownloadJob.stop(context)
    }

    /**
     * Pauses the downloader on the user's request.
     */
    fun pause() {
        interrupt()
        isPaused = true
    }

    /**
     * Halts the running downloads and puts them back in the queue.
     */
    fun interrupt() {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == NovelDownload.State.DOWNLOADING }
            .forEach { it.status = NovelDownload.State.QUEUE }
    }

    /**
     * Removes everything from the queue.
     */
    fun clearQueue() {
        cancelDownloaderJob()

        internalClearQueue()
        // Also drops saved downloads whose source is currently missing.
        store.clear()
        notifier.dismissProgress()
    }

    @Synchronized
    private fun launchDownloaderJob() {
        if (isRunning) return

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val activeDownloadsFlow = queueState.transformLatest { queue ->
                while (true) {
                    val activeDownloads = queue.asSequence()
                        .filter {
                            it.status.value <= NovelDownload.State.DOWNLOADING.value
                        }
                        .groupBy { it.source }
                        .toList().take(5)
                        .map { (_, downloads) -> downloads.first() }
                    emit(activeDownloads)

                    if (activeDownloads.isEmpty()) break
                    val activeDownloadsErroredFlow =
                        combine(activeDownloads.map(NovelDownload::statusFlow)) { states ->
                            states.contains(NovelDownload.State.ERROR)
                        }.filter { it }
                    activeDownloadsErroredFlow.first()
                }

                if (areAllDownloadsFinished()) stop()
            }.distinctUntilChanged()

            supervisorScope {
                val downloadJobs = mutableMapOf<NovelDownload, Job>()

                activeDownloadsFlow.collectLatest { activeDownloads ->
                    val downloadJobsToStop = downloadJobs.filter { it.key !in activeDownloads }
                    downloadJobsToStop.forEach { (download, job) ->
                        job.cancel()
                        downloadJobs.remove(download)
                    }

                    val downloadsToStart = activeDownloads.filter { it !in downloadJobs }
                    downloadsToStart.forEach { download ->
                        downloadJobs[download] = launchDownloadJob(download)
                    }
                }
            }
        }
        // Published before it runs, so a loop that ends at once is seen as ended
        downloaderJob.value = job
        job.invokeOnCompletion { downloaderJob.compareAndSet(job, null) }
        job.start()
    }

    private fun CoroutineScope.launchDownloadJob(download: NovelDownload) = launchIO {
        try {
            // Show progress notification when a download starts
            notifier.onProgressChange(download)

            downloadChapter(download)

            if (download.status == NovelDownload.State.DOWNLOADED) {
                removeFromQueue(download)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
            download.status = NovelDownload.State.ERROR
            notifier.onError(e.message)
            stop()
        }
    }

    @Synchronized
    private fun cancelDownloaderJob() {
        downloaderJob.value?.cancel()
        downloaderJob.value = null
    }

    suspend fun queueChapters(
        novel: Novel,
        chapters: List<NovelChapter>,
        autoStart: Boolean,
        forcedCarrierPkg: String? = null,
    ) {
        if (chapters.isEmpty()) return

        // Canon chapters carry source id 0 (the local stub) — each one
        // routes to a carrier source via the chapter router instead.
        val source = sourceManager.get(novel.source) as? eu.kanade.tachiyomi.novelsource.NovelCatalogueSource
        // (No asSequence — resolveDownload suspends, which Sequence
        //  lambdas can't.)
        val unrouted = mutableListOf<NovelChapter>()
        val chaptersToQueue = chapters
            .filter { chapter -> queueState.value.none { it.chapter.id == chapter.id } }
            .mapNotNull { ch -> resolveDownload(novel, ch, source, forcedCarrierPkg, unrouted) }
            .sortedByDescending { it.chapter.sourceOrder }

        // Canon chapters with no serving carrier would otherwise vanish
        // silently — the tap must explain itself.
        if (unrouted.isNotEmpty()) {
            notifier.onError(
                context.stringResource(MR.strings.download_notifier_no_carrier),
                novelTitle = novel.title,
                novelId = novel.id,
            )
        }

        if (chaptersToQueue.isNotEmpty()) {
            addAllToQueue(chaptersToQueue)

            if (autoStart && !isPaused && !isRunning) {
                context.downloadBlockedReason(downloadPreferences.downloadOnlyOverWifi().get())
                    ?.let { notifier.onWarning(it) }
                NovelDownloadJob.start(context)
            }
        }
    }

    /**
     * Maps a chapter to the [NovelDownload] it would create — canon rows
     * resolve to their serving carrier (preferred pick → ranking) and
     * carry the carrier's real chapter url so `getChapterText` works
     * unchanged. Null when already downloaded or unresolvable.
     */
    private suspend fun resolveDownload(
        novel: Novel,
        chapter: NovelChapter,
        novelSource: eu.kanade.tachiyomi.novelsource.NovelCatalogueSource?,
        forcedCarrierPkg: String?,
        unrouted: MutableList<NovelChapter>? = null,
    ): NovelDownload? {
        // Audio-scheme chapters (abs://track/…) are remote media, not text
        // — they must never enter the download queue (its getChapterText
        // call would throw or write a dead .txt). This guard runs before
        // every routing branch; an audio download path is the v1.5 note
        // (RESEARCH §4.5).
        if (eu.kanade.tachiyomi.source.novel.AudioChapterSchemes.isAudioChapterUrl(chapter.url)) {
            return null
        }
        if (eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter.isCanonUrl(chapter.url)) {
            val workId = eu.kanade.tachiyomi.data.mikodb.CanonicalCatalog
                .workIdFromNovelUrl(novel.url) ?: return null
            val seq = eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter
                .seqFromCanonUrl(workId, chapter.url) ?: return null
            val (carrier, candidate) = canonRouter
                .novelDownloadTarget(
                    workId,
                    seq,
                    forcedCarrierPkg,
                    chapter.chapterNumber.takeIf { it >= 0.0 },
                )
                ?: run {
                    unrouted?.add(chapter)
                    return null
                }
            if (provider.findChapterDir(chapter.name, chapter.scanlator, novel.title, carrier) != null) {
                return null
            }
            return NovelDownload(carrier, novel, chapter.copy(url = candidate.chapterUrl))
        }
        // `carrier:{id}:{url}` rows route to their recorded source — an
        // uninstalled carrier is unrouted, not silently queueable.
        if (eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter.isCarrierUrl(chapter.url)) {
            val carrierId = eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter
                .carrierSourceId(chapter.url) ?: return null
            val carrier = sourceManager.get(carrierId)
                as? eu.kanade.tachiyomi.novelsource.NovelCatalogueSource
                ?: run {
                    unrouted?.add(chapter)
                    return null
                }
            if (provider.findChapterDir(chapter.name, chapter.scanlator, novel.title, carrier) != null) {
                return null
            }
            return NovelDownload(
                carrier,
                novel,
                chapter.copy(
                    url = eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter
                        .carrierRawUrl(chapter.url),
                ),
            )
        }
        if (novelSource == null) return null
        if (provider.findChapterDir(chapter.name, chapter.scanlator, novel.title, novelSource) != null) {
            return null
        }
        return NovelDownload(novelSource, novel, chapter)
    }

    private suspend fun downloadChapter(download: NovelDownload) {
        val novelDir = provider.getNovelDir(download.novel.title, download.source)

        val availSpace = DiskUtil.getAvailableStorageSpace(novelDir)
        if (availSpace != -1L && availSpace < MIN_DISK_SPACE) {
            download.status = NovelDownload.State.ERROR
            notifier.onError(
                "Insufficient space",
                download.chapter.name,
                download.novel.title,
                download.novel.id,
            )
            return
        }

        val chapterDirname = provider.getChapterDirName(download.chapter.name, download.chapter.scanlator)
        val tmpFile = novelDir.createFile(chapterDirname + TMP_DIR_SUFFIX)!!

        try {
            download.status = NovelDownload.State.DOWNLOADING

            val chapterText = withIOContext {
                retryDownload {
                    download.source.getChapterText(download.chapter.toSNovelChapter())
                        .ifBlank { throw Exception("Chapter text is empty") }
                }
            }

            download.text = chapterText

            tmpFile.openOutputStream().use { output ->
                output.write(chapterText.toByteArray(Charsets.UTF_8))
            }

            val finalFile = novelDir.findFile(chapterDirname)
            finalFile?.delete()
            tmpFile.renameOrThrow(chapterDirname)

            // The file is in place — the download is complete. Bookkeeping
            // failures must not downgrade it to ERROR.
            download.status = NovelDownload.State.DOWNLOADED
            try {
                cache.addChapter(chapterDirname, novelDir, download.novel, download.source.id)
                DiskUtil.createNoMediaFile(novelDir, context)
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e)
            }
        } catch (error: Throwable) {
            // A source's own timeout is a CancellationException as well; only a
            // real cancellation may leave without a result.
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR, error)
            download.status = NovelDownload.State.ERROR
            notifier.onError(error.message, download.chapter.name, download.novel.title, download.novel.id)
            tmpFile.delete()
        }
    }

    private fun NovelChapter.toSNovelChapter(): SNovelChapter {
        return SNovelChapter.create().apply {
            url = this@toSNovelChapter.url
            name = this@toSNovelChapter.name
        }
    }

    private fun addAllToQueue(downloads: List<NovelDownload>) {
        _queueState.update { queue ->
            val queued = queue.mapTo(mutableSetOf()) { it.chapter.id }
            val added = downloads.filter { queued.add(it.chapter.id) }
            // Set status to QUEUE immediately so the UI shows the spinner
            // for all queued chapters, not just the one actively downloading.
            added.forEach { it.status = NovelDownload.State.QUEUE }
            store.addAll(added)
            queue + added
        }
    }

    private fun removeFromQueue(download: NovelDownload) {
        removeFromQueueIf { it === download }
    }

    fun removeFromQueue(chapters: List<NovelChapter>) {
        val chapterIds = chapters.mapTo(mutableSetOf()) { it.id }
        removeFromQueueIf { it.chapter.id in chapterIds }
    }

    fun removeFromQueue(novel: Novel) {
        removeFromQueueIf { it.novel.id == novel.id }
    }

    private inline fun removeFromQueueIf(predicate: (NovelDownload) -> Boolean) {
        _queueState.update { queue ->
            val (removed, kept) = queue.partition { predicate(it) }
            store.removeAll(removed)
            removed.forEach(::resetStatus)
            kept
        }
    }

    private fun internalClearQueue() {
        removeFromQueueIf { true }
    }

    /** Lets rows still showing a removed download go back to "not downloaded". */
    private fun resetStatus(download: NovelDownload) {
        if (download.status == NovelDownload.State.DOWNLOADING || download.status == NovelDownload.State.QUEUE) {
            download.status = NovelDownload.State.NOT_DOWNLOADED
        }
    }

    fun updateQueue(downloads: List<NovelDownload>) {
        if (downloads.isEmpty()) {
            clearQueue()
            stop()
            return
        }

        val wasRunning = isRunning

        interrupt()
        internalClearQueue()
        addAllToQueue(downloads)

        if (wasRunning) {
            start()
        }
    }

    private fun areAllDownloadsFinished(): Boolean {
        return queueState.value.none { it.status.value <= NovelDownload.State.DOWNLOADING.value }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val MIN_DISK_SPACE = 50 * 1024 * 1024L
    }
}
