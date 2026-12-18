package eu.kanade.tachiyomi.data.download.novel

import android.content.Context
import eu.kanade.tachiyomi.data.download.novel.model.NovelDownload
import eu.kanade.tachiyomi.data.mikodb.CanonicalCatalog
import eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter
import eu.kanade.tachiyomi.data.mikodb.WorkCarriers
import eu.kanade.tachiyomi.data.mikodb.WorkIdResolver
import eu.kanade.tachiyomi.novelsource.NovelSource
import eu.kanade.tachiyomi.ui.reader.novel.tts.render.ChapterAudioRenderManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.collection.novel.interactor.GetNovelCollections
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.novel.model.Novel
import tachiyomi.domain.items.chapter.model.NovelChapter
import tachiyomi.domain.source.novel.service.NovelSourceManager
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy

class NovelDownloadManager(
    private val context: Context,
    private val storageManager: StorageManager = Injekt.get(),
    private val provider: NovelDownloadProvider = Injekt.get(),
    private val cache: NovelDownloadCache = Injekt.get(),
    private val getCollections: GetNovelCollections = Injekt.get(),
    private val sourceManager: NovelSourceManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
) {

    private val workCarriers: WorkCarriers by injectLazy()

    private val downloader = NovelDownloader(context, provider, cache)

    val isRunning: Boolean
        get() = downloader.isRunning

    private val pendingDeleter = NovelDownloadPendingDeleter(context)

    // Lazy to avoid resolving the render manager at construction time; it is
    // only needed on the delete/rename paths.
    private val renderManager: ChapterAudioRenderManager by injectLazy()

    val queueState
        get() = downloader.queueState

    suspend fun runDownloader() = downloader.run()

    val isDownloaderRunning
        get() = NovelDownloadJob.isRunningFlow(context)

    fun startDownloads() {
        if (downloader.isRunning) return

        NovelDownloadJob.start(context)
    }

    fun pauseDownloads() {
        downloader.pause()
        downloader.stop()
    }

    fun clearQueue() {
        downloader.clearQueue()
        downloader.stop()
    }

    fun getQueuedDownloadOrNull(chapterId: Long): NovelDownload? {
        return queueState.value.find { it.chapter.id == chapterId }
    }

    fun startDownloadNow(chapterId: Long) {
        val existingDownload = getQueuedDownloadOrNull(chapterId)
        val toAdd = existingDownload ?: runBlocking { NovelDownload.fromChapterId(chapterId) } ?: return
        queueState.value.toMutableList().apply {
            existingDownload?.let { remove(it) }
            add(0, toAdd)
            reorderQueue(this)
        }
        startDownloads()
    }

    fun reorderQueue(downloads: List<NovelDownload>) {
        downloader.updateQueue(downloads)
    }

    suspend fun downloadChapters(
        novel: Novel,
        chapters: List<NovelChapter>,
        autoStart: Boolean = true,
        forcedCarrierPkg: String? = null,
    ) {
        downloader.queueChapters(novel, chapters, autoStart, forcedCarrierPkg)
    }

    /**
     * The carrier source holding a canon chapter's downloaded text, if
     * any — canon rows have no single home source, so the check scans
     * every bound carrier's download dir. When the carrier matrix can't
     * answer (offline bindings fetch, unfetched cache, or a local `mk:m:`
     * mint the server never mapped) the scan falls back to every installed
     * source: downloads are name-keyed, so the files are still found.
     */
    suspend fun canonDownloadSource(
        chapterName: String,
        chapterScanlator: String?,
        novel: Novel,
    ): NovelSource? {
        if (!CanonicalCatalog.isCanonicalUrl(novel.url)) return null
        val carrierIds = carrierSourceIds(novel)
        val carrierSources = carrierIds.mapNotNull { sourceManager.get(it) }
        val fallbackSources = (sourceManager.getOnlineSources() + sourceManager.getCatalogueSources())
            .filter { src -> carrierSources.none { it.id == src.id } }
        return (carrierSources + fallbackSources).firstNotNullOfOrNull { src ->
            src.takeIf {
                cache.isChapterDownloaded(chapterName, chapterScanlator, novel.title, src.id, true)
            }
        }
    }

    /** Serving source for a `carrier:{id}:{url}` chapter row, when the
     *  recorded carrier is still installed. */
    fun carrierDownloadSource(chapterUrl: String): NovelSource? =
        CanonicalChapterRouter
            .carrierSourceId(chapterUrl)
            ?.let { sourceManager.get(it) }

    fun addDownloadsToStartOfQueue(downloads: List<NovelDownload>) {
        if (downloads.isEmpty()) return
        queueState.value.toMutableList().apply {
            addAll(0, downloads)
            reorderQueue(this)
        }
        startDownloads()
    }

    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        novelTitle: String,
        sourceId: Long,
        skipCache: Boolean = false,
    ): Boolean {
        return cache.isChapterDownloaded(
            chapterName,
            chapterScanlator,
            novelTitle,
            sourceId,
            skipCache,
        )
    }

    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    fun getDownloadCount(novel: Novel): Int {
        return cache.getDownloadCount(novel)
    }

    fun getDownloadSize(): Long {
        return cache.getTotalDownloadSize()
    }

    fun getDownloadSize(novel: Novel): Long {
        return cache.getDownloadSize(novel)
    }

    fun cancelQueuedDownloads(downloads: List<NovelDownload>) {
        removeFromDownloadQueue(downloads.map { it.chapter })
    }

    /**
     * Deletes the chapters' downloaded content (and any rendered audio).
     * Suspending so callers can refresh row state the moment the files
     * are actually gone — `statusFlow` only tracks queued downloads, so
     * deletions emit nothing on their own. Returns the chapters that
     * were actually deleted (bookmark/collection filters apply).
     */
    suspend fun deleteChapters(
        chapters: List<NovelChapter>,
        novel: Novel,
        source: NovelSource,
    ): List<NovelChapter> = withContext(Dispatchers.IO) {
        val filteredChapters = getChaptersToDelete(chapters, novel)
        if (filteredChapters.isEmpty()) {
            return@withContext emptyList()
        }

        removeFromDownloadQueue(filteredChapters)

        downloadSources(novel, source, filteredChapters).forEach { src ->
            val (novelDir, chapterDirs) = provider.findChapterDirs(filteredChapters, novel, src)
            chapterDirs.forEach { it.delete() }
            cache.removeChapters(filteredChapters, novel, src.id)

            // Rendered-audio cascade (05-02, D-18): cancel any queued/running
            // render FIRST so the engine can't resurrect the .m4a after it
            // is deleted here; runs before the empty-novel-dir check so the
            // audio/ files don't block auto-cleanup.
            filteredChapters.forEach { chapter ->
                renderManager.cancelRender(chapter.id)
                provider.deleteAudioFile(chapter.name, chapter.scanlator, novel.title, src)
            }
            // Drop the audio/ dir itself once empty — a leftover empty dir
            // would still make novelDir.listFiles() non-empty below.
            provider.findAudioDir(novel.title, src)
                ?.takeIf { it.listFiles().isNullOrEmpty() }
                ?.delete()

            if (novelDir?.listFiles()?.isEmpty() == true) {
                deleteNovelDir(novel, src)
            }
        }
        filteredChapters
    }

    /**
     * Sources whose folders can hold this entry's downloads. A canonical
     * entry's own source id has no folder: its chapters sit with the sources
     * that served them — the work's carriers, plus any folder already on disk
     * (also from a source that is no longer bound or installed).
     */
    private suspend fun downloadSources(
        novel: Novel,
        source: NovelSource,
        chapters: List<NovelChapter> = emptyList(),
    ): List<NovelSource> {
        if (!CanonicalCatalog.isCanonicalUrl(novel.url)) return listOf(source)
        val ids = carrierSourceIds(novel) +
            chapters.mapNotNull { CanonicalChapterRouter.carrierSourceId(it.url) } +
            cache.sourceIdsWith(novel.title)
        return ids.distinct().map { sourceManager.getOrStub(it) }
    }

    /** Source ids behind this work's bound carriers. */
    private suspend fun carrierSourceIds(novel: Novel): List<Long> {
        val workId = CanonicalCatalog.workIdFromNovelUrl(novel.url) ?: return emptyList()
        return runCatching {
            workCarriers.forWork(workId, WorkIdResolver.MEDIUM_BOOKS).carriers
        }.getOrNull()?.flatMap { it.sourceIds }.orEmpty()
    }

    fun deleteNovel(novel: Novel, source: NovelSource) {
        launchIO {
            downloader.removeFromQueue(novel)
            downloadSources(novel, source).forEach { deleteNovelDir(novel, it) }
        }
    }

    private suspend fun deleteNovelDir(novel: Novel, source: NovelSource) {
        provider.findNovelDir(novel.title, source)?.delete()
        cache.removeNovel(novel, source.id)

        // Delete source directory if empty
        val sourceDir = provider.findSourceDir(source)
        if (sourceDir?.listFiles()?.isEmpty() == true) {
            sourceDir.delete()
            cache.removeSource(source)
        }
    }

    private fun removeFromDownloadQueue(chapters: List<NovelChapter>) {
        val wasRunning = downloader.isRunning
        if (wasRunning) {
            downloader.interrupt()
        }

        downloader.removeFromQueue(chapters)

        if (wasRunning) {
            if (queueState.value.isEmpty()) {
                downloader.stop()
            } else if (queueState.value.isNotEmpty()) {
                downloader.start()
            }
        }
    }

    suspend fun enqueueChaptersToDelete(chapters: List<NovelChapter>, novel: Novel) {
        pendingDeleter.addChapters(getChaptersToDelete(chapters, novel), novel)
    }

    fun deletePendingChapters() {
        launchIO {
            val pendingChapters = pendingDeleter.getPendingChapters()
            for ((novel, chapters) in pendingChapters) {
                val source = sourceManager.getOrStub(novel.source)
                deleteChapters(chapters, novel, source)
            }
        }
    }

    fun renameSource(oldSource: NovelSource, newSource: NovelSource) {
        val oldFolder = provider.findSourceDir(oldSource) ?: return
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return

        if (!oldFolder.renameTo(newName)) {
            logcat { "Failed to rename source download folder: ${oldFolder.name}" }
        }
    }

    suspend fun renameChapter(
        source: NovelSource,
        novel: Novel,
        oldChapter: NovelChapter,
        newChapter: NovelChapter,
    ) {
        val newName = provider.getChapterDirName(newChapter.name, newChapter.scanlator)
        downloadSources(novel, source, listOf(oldChapter)).forEach { src ->
            // Rename the rendered `.m4a` alongside the chapter file so the audio
            // stays keyed to the chapter's new name (05-02, D-18). Runs before
            // the checks below — rendered audio can outlive a deleted or
            // partially-present chapter file.
            // Never replaces another chapter's file, here or below.
            val newAudioName = provider.getAudioFileName(newChapter.name, newChapter.scanlator)
            provider.findAudioFile(
                oldChapter.name,
                oldChapter.scanlator,
                novel.title,
                src,
            )?.takeIf { provider.findAudioDir(novel.title, src)?.findFile(newAudioName) == null }
                ?.renameTo(newAudioName)

            val novelDir = provider.findNovelDir(novel.title, src) ?: return@forEach
            val oldDownload = provider.getValidChapterDirNames(oldChapter.name, oldChapter.scanlator)
                .firstNotNullOfOrNull { novelDir.findFile(it) }
                ?: return@forEach

            if (oldDownload.name == newName) return@forEach
            if (novelDir.findFile(newName) != null) return@forEach

            if (oldDownload.renameTo(newName)) {
                cache.removeChapter(oldChapter, novel, src.id)
                cache.addChapter(newName, novelDir, novel, src.id)
            } else {
                logcat(LogPriority.ERROR) { "Could not rename downloaded chapter: ${oldDownload.name}" }
            }
        }
    }

    private suspend fun getChaptersToDelete(chapters: List<NovelChapter>, novel: Novel): List<NovelChapter> {
        val collectionsToExclude = downloadPreferences.removeExcludeCollections().get().map(
            String::toLong,
        )

        val collectionsForNovel = getCollections.await(novel.id)
            .map { it.id }
            .ifEmpty { listOf(0) }
        val filteredCollectionNovel = if (collectionsForNovel.intersect(collectionsToExclude).isNotEmpty()) {
            chapters.filterNot { it.read }
        } else {
            chapters
        }

        return if (!downloadPreferences.removeBookmarkedChapters().get()) {
            filteredCollectionNovel.filterNot { it.bookmark }
        } else {
            filteredCollectionNovel
        }
    }

    fun statusFlow(): Flow<NovelDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.statusFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == NovelDownload.State.DOWNLOADING }.asFlow(),
            )
        }

    fun progressFlow(): Flow<NovelDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.progressFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == NovelDownload.State.DOWNLOADING }
                    .asFlow(),
            )
        }
}
