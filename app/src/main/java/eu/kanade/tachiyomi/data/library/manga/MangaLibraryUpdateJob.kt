package eu.kanade.tachiyomi.data.library.manga

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.items.chapter.interactor.SyncChaptersWithSource
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.library.FailedFetchStore
import eu.kanade.tachiyomi.data.library.LibraryUpdateProgressBus
import eu.kanade.tachiyomi.data.mikodb.failureReason
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import eu.kanade.tachiyomi.util.system.isConnectedToWifi
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.maybeShowDnsToast
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import logcat.LogPriority
import mihon.domain.items.chapter.interactor.FilterChaptersForDownload
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.collection.model.Collection
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.interactor.MangaFetchInterval
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.NoChaptersException
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.model.LibrarySubtype
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_CHARGING
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_NETWORK_NOT_METERED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_ONLY_ON_WIFI
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_HAS_UNVIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_COMPLETED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_NON_VIEWED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.ENTRY_OUTSIDE_RELEASE_PERIOD
import tachiyomi.domain.source.manga.model.SourceNotInstalledException
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class MangaLibraryUpdateJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val sourceManager: MangaSourceManager = Injekt.get()
    private val libraryPreferences: LibraryPreferences = Injekt.get()
    private val downloadManager: MangaDownloadManager = Injekt.get()
    private val coverCache: MangaCoverCache = Injekt.get()
    private val getLibraryManga: GetLibraryManga = Injekt.get()
    private val getManga: GetManga = Injekt.get()
    private val updateManga: UpdateManga = Injekt.get()
    private val syncChaptersWithSource: SyncChaptersWithSource = Injekt.get()
    private val mangaFetchInterval: MangaFetchInterval = Injekt.get()
    private val filterChaptersForDownload: FilterChaptersForDownload = Injekt.get()
    private val hiResCoverResolver: eu.kanade.tachiyomi.data.cover.HiResCoverResolver = Injekt.get()
    private val basePreferences: eu.kanade.domain.base.BasePreferences = Injekt.get()
    private val workPrefetcher: eu.kanade.tachiyomi.data.mikodb.LibraryWorkPrefetcher = Injekt.get()
    private val canonizeWork: eu.kanade.tachiyomi.data.mikodb.CanonizeWork = Injekt.get()
    private val canonicalChapterSync: eu.kanade.tachiyomi.data.mikodb.CanonicalChapterSync = Injekt.get()
    private val subtypeResolver: eu.kanade.tachiyomi.data.mikodb.LibrarySubtypeResolver = Injekt.get()

    private val notifier = MangaLibraryUpdateNotifier(context)

    private var mangaToUpdate: List<LibraryManga> = mutableListOf()

    override suspend fun doWork(): Result {
        if (tags.contains(WORK_NAME_AUTO)) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                val preferences = Injekt.get<LibraryPreferences>()
                val restrictions = preferences.autoUpdateDeviceRestrictions().get()
                if ((DEVICE_ONLY_ON_WIFI in restrictions) && !context.isConnectedToWifi()) {
                    return Result.retry()
                }
            }

            // Find a running manual worker. If exists, try again later
            if (context.workManager.isRunning(WORK_NAME_MANUAL)) {
                return Result.retry()
            }
        }

        try {
            setForeground(getForegroundInfo())
        } catch (e: IllegalStateException) {
            logcat(LogPriority.ERROR, e) { "Not allowed to set foreground job" }
        }

        libraryPreferences.lastUpdatedTimestamp().set(Instant.now().toEpochMilli())

        // Wait for the source manager to finish registering extensions before
        // attempting library updates. Without this, getOrStub() may return stub
        // sources for installed extensions that haven't been registered yet,
        // causing "Source not found" errors on every refresh.
        if (!sourceManager.isInitialized.value) {
            logcat { "Waiting for source manager to initialize before library update..." }
            withTimeoutOrNull(30.seconds.inWholeMilliseconds) {
                sourceManager.isInitialized.first { it }
            }
            if (!sourceManager.isInitialized.value) {
                logcat(LogPriority.WARN) { "Source manager not initialized after 30s, proceeding anyway" }
            }
        }

        val collectionId = inputData.getLong(KEY_COLLECTION, -1L)
        val subtype = inputData.getString(KEY_SUBTYPE)
            ?.let { runCatching { LibrarySubtype.valueOf(it) }.getOrNull() }
            ?: LibrarySubtype.ALL
        addMangaToQueue(collectionId, subtype)

        return withIOContext {
            try {
                updateChapterList()
                Result.success()
            } catch (e: Exception) {
                if (e is CancellationException) {
                    // Assume success although cancelled
                    Result.success()
                } else {
                    logcat(LogPriority.ERROR, e)
                    Result.failure()
                }
            } finally {
                notifier.cancelProgressNotification()
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notifier = MangaLibraryUpdateNotifier(context)
        return ForegroundInfo(
            Notifications.ID_LIBRARY_PROGRESS,
            notifier.progressNotificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    /**
     * Adds list of manga to be updated.
     *
     * @param collectionId the ID of the collection to update, or -1 if no collection specified.
     * @param subtype manual refresh carries the active library subtype —
     *  refreshing from "Webtoon" touches only webtoons; ALL and
     *  scheduled passes update everything.
     */
    private suspend fun addMangaToQueue(
        collectionId: Long,
        subtype: LibrarySubtype = LibrarySubtype.ALL,
    ) {
        val libraryManga = getLibraryManga.await()

        val listToUpdate = if (collectionId != -1L) {
            libraryManga.filter { it.collection == collectionId }
        } else {
            val collectionsToUpdate = libraryPreferences.mangaUpdateCollections().get().map { it.toLong() }
            val includedManga = if (collectionsToUpdate.isNotEmpty()) {
                libraryManga.filter { it.collection in collectionsToUpdate }
            } else {
                libraryManga
            }

            val collectionsToExclude = libraryPreferences.mangaUpdateCollectionsExclude().get().map { it.toLong() }
            val excludedMangaIds = if (collectionsToExclude.isNotEmpty()) {
                libraryManga.filter { it.collection in collectionsToExclude }.map { it.manga.id }
            } else {
                emptyList()
            }

            includedManga
                .filterNot { it.manga.id in excludedMangaIds }
                .distinctBy { it.manga.id }
        }.let { list ->
            if (subtype == LibrarySubtype.ALL) {
                list
            } else {
                val subtypes = subtypeResolver.classifyManga(list.map { it.manga })
                list.filter { subtypes[it.manga.id] == subtype }
            }
        }

        val restrictions = libraryPreferences.autoUpdateItemRestrictions().get()
        val skippedUpdates = mutableListOf<Pair<Manga, String?>>()
        val (_, fetchWindowUpperBound) = mangaFetchInterval.getWindow(
            Clock.System.now(),
            TimeZone.currentSystemDefault(),
        )

        mangaToUpdate = listToUpdate
            .filter {
                when {
                    it.manga.updateStrategy != UpdateStrategy.ALWAYS_UPDATE -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_always_update),
                        )
                        false
                    }

                    ENTRY_NON_COMPLETED in restrictions && it.manga.status.toInt() == SManga.COMPLETED -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_completed),
                        )
                        false
                    }

                    ENTRY_HAS_UNVIEWED in restrictions && it.unreadCount != 0L -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_caught_up),
                        )
                        false
                    }

                    ENTRY_NON_VIEWED in restrictions && it.totalChapters > 0L && !it.hasStarted -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_started),
                        )
                        false
                    }

                    ENTRY_OUTSIDE_RELEASE_PERIOD in restrictions && it.manga.nextUpdate > fetchWindowUpperBound -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_in_release_period),
                        )
                        false
                    }
                    else -> true
                }
            }
            .sortedBy { it.manga.title }

        notifier.showQueueSizeWarningNotificationIfNeeded(mangaToUpdate)

        if (skippedUpdates.isNotEmpty()) {
            // TODO: surface skipped reasons to user?
            logcat {
                skippedUpdates
                    .groupBy { it.second }
                    .map { (reason, entries) -> "$reason: [${entries.map { it.first.title }.sorted().joinToString()}]" }
                    .joinToString()
            }
        }
    }

    /**
     * Method that updates manga in [mangaToUpdate]. It's called in a background thread, so it's safe
     * to do heavy operations or network calls here.
     * For each manga it calls [updateManga] and updates the notification showing the current
     * progress.
     *
     * @return an observable delivering the progress of each update.
     */
    private suspend fun updateChapterList() {
        val semaphore = Semaphore(5)
        val progressCount = AtomicInteger(0)
        val currentlyUpdatingManga = CopyOnWriteArrayList<Manga>()
        val newUpdates = CopyOnWriteArrayList<Pair<Manga, Array<Chapter>>>()
        val failedUpdates = CopyOnWriteArrayList<Pair<Manga, String?>>()
        val hasDownloads = AtomicBoolean(false)
        val fetchWindow = mangaFetchInterval.getWindow(
            Clock.System.now(),
            TimeZone.currentSystemDefault(),
        )

        // Publish initial running state to the in-app progress bus
        LibraryUpdateProgressBus.startRun(total = mangaToUpdate.size, source = "Manga")

        try {
            coroutineScope {
                // Canonical entries all share source 0 — spread them over a few
                // lanes instead of one long sequential queue.
                mangaToUpdate.withIndex().groupBy { (i, m) ->
                    if (m.manga.source == eu.kanade.tachiyomi.data.mikodb.CanonicalCatalog.CANONICAL_SOURCE_ID) {
                        -1L - (i % CANONICAL_LANES)
                    } else {
                        m.manga.source
                    }
                }.values.map { lane -> lane.map { it.value } }
                    .map { mangaInSource ->
                        async {
                            semaphore.withPermit {
                                mangaInSource.forEach { libraryManga ->
                                    val manga = libraryManga.manga
                                    ensureActive()

                                    // Cooperative cancel check
                                    if (LibraryUpdateProgressBus.isCancelRequested("Manga")) {
                                        throw CancellationException("User cancelled library update")
                                    }

                                    // Don't continue to update if manga is not in library
                                    if (getManga.await(manga.id)?.favorite != true) {
                                        return@forEach
                                    }

                                    val publishState: () -> Unit = {
                                        LibraryUpdateProgressBus.updateProgress(
                                            processed = progressCount.get(),
                                            currentlyUpdating = currentlyUpdatingManga.map {
                                                eu.kanade.tachiyomi.data.library.EntryRef(
                                                    id = it.id,
                                                    title = it.title,
                                                    sourceId = it.source,
                                                    kind = tachiyomi.domain.library.model.EntryKind.MANGA,
                                                )
                                            },
                                            failedSoFar = failedUpdates.map { (m, reason) ->
                                                eu.kanade.tachiyomi.data.library.FailedEntry(
                                                    entry = eu.kanade.tachiyomi.data.library.EntryRef(
                                                        id = m.id,
                                                        title = m.title,
                                                        sourceId = m.source,
                                                        kind = tachiyomi.domain.library.model.EntryKind.MANGA,
                                                    ),
                                                    reason = reason ?: context.stringResource(MR.strings.unknown_error),
                                                    sourceName = sourceManager.getOrStub(m.source).name,
                                                )
                                            },
                                            totalEntries = mangaToUpdate.size,
                                            source = "Manga",
                                        )
                                    }

                                    withUpdateNotification(
                                        currentlyUpdatingManga,
                                        progressCount,
                                        manga,
                                        publishState,
                                    ) {
                                        try {
                                            val newChapters = updateManga(manga, fetchWindow)
                                                .sortedByDescending { it.sourceOrder }

                                            if (newChapters.isNotEmpty()) {
                                                val chaptersToDownload = filterChaptersForDownload.await(
                                                    manga,
                                                    newChapters,
                                                )
                                                if (chaptersToDownload.isNotEmpty()) {
                                                    downloadChapters(manga, chaptersToDownload)
                                                    hasDownloads.set(true)
                                                }
                                                libraryPreferences.newMangaUpdatesCount()
                                                    .getAndSet { it + newChapters.size }

                                                // Convert to the manga that contains new chapters
                                                newUpdates.add(manga to newChapters.toTypedArray())
                                            }
                                        } catch (e: Throwable) {
                                            val errorMessage = when (e) {
                                                is NoChaptersException -> context.stringResource(
                                                    MR.strings.no_chapters_error,
                                                )
                                                // failedUpdates will already have the source, don't need to copy it into the message
                                                is SourceNotInstalledException -> context.stringResource(
                                                    MR.strings.loader_not_implemented_error,
                                                )
                                                else -> e.message
                                            }
                                            failedUpdates.add(manga to errorMessage)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    .awaitAll()
            }
        } finally {
            // Phase 14-02: a completed refresh mints + canonizes the whole
            // library in the background (resolve → markSeen → canonize).
            // Fires first — a throw in the failure-persist/notify path
            // below must not drop the canonize request silently.
            workPrefetcher.start(canonize = true)

            // Ensure completeRun is ALWAYS called, even if the coroutineScope
            // throws (e.g., due to cancellation). Without this, the overlay
            // would stay stuck at "X/Y" forever.
            notifier.cancelProgressNotification()

            if (newUpdates.isNotEmpty()) {
                notifier.showUpdateNotifications(newUpdates)
                if (hasDownloads.get()) {
                    downloadManager.startDownloads()
                }
            }

            // Publish completion + persist failures to the FailedFetch table
            val failedEntries = failedUpdates.map { (m, reason) ->
                eu.kanade.tachiyomi.data.library.FailedEntry(
                    entry = eu.kanade.tachiyomi.data.library.EntryRef(
                        id = m.id,
                        title = m.title,
                        sourceId = m.source,
                        kind = tachiyomi.domain.library.model.EntryKind.MANGA,
                    ),
                    reason = reason ?: context.stringResource(MR.strings.unknown_error),
                    sourceName = sourceManager.getOrStub(m.source).name,
                )
            }
            LibraryUpdateProgressBus.completeRun(failed = failedEntries, source = "Manga")
            if (failedEntries.isNotEmpty()) {
                FailedFetchStore.insert(failedEntries)
                val errorFile = writeErrorFile(failedUpdates)
                notifier.showUpdateErrorNotification(
                    failedUpdates.size,
                    errorFile.getUriCompat(context),
                )
            }
        }
    }

    private suspend fun downloadChapters(manga: Manga, chapters: List<Chapter>) {
        // We don't want to start downloading while the library is updating, because websites
        // may don't like it and they could ban the user.
        downloadManager.downloadChapters(manga, chapters, false)
    }

    /**
     * Updates the chapters for the given manga and adds them to the database.
     *
     * @param manga the manga to update.
     * @return a pair of the inserted and removed chapters.
     */
    private suspend fun updateManga(manga: Manga, fetchWindow: Pair<Long, Long>): List<Chapter> {
        // Canonical entries have no backing extension — the stub's
        // chapter list is always empty. Route them through the canonize
        // pipeline (recency-gated) and materialize canon rows, same as
        // the novel job's canonical branch.
        val workId = eu.kanade.tachiyomi.data.mikodb.CanonicalCatalog
            .workIdFromMangaUrl(manga.url)
        if (workId != null) {
            if (LibraryUpdateProgressBus.isCancelRequested("Manga")) {
                throw CancellationException("User cancelled library update")
            }
            var failure: String? = null
            val added = try {
                val outcome = canonizeWork.run(workId, eu.kanade.domain.ui.model.Carrier.MANGA)
                val rows = canonicalChapterSync.sync(manga, workId)
                if (rows.isEmpty()) failure = outcome.failureReason(context)
                rows
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Canonical refresh failed for manga ${manga.id}" }
                emptyList()
            }
            // Reported in the update's failed list instead of vanishing
            failure?.let { throw java.io.IOException(it) }
            return added
        }

        val source = sourceManager.getOrStub(manga.source)

        // Cooperative cancel check before network calls
        if (LibraryUpdateProgressBus.isCancelRequested("Manga")) {
            throw CancellationException("User cancelled library update")
        }

        // Cover art checker: check if cover cache file is missing.
        // Runs regardless of autoUpdateMetadata — missing covers should
        // always be fetched.
        val coverFileExists = coverCache.getCoverFile(manga.thumbnailUrl)?.exists() == true
        val hasLocalThumbnailUrl = !manga.thumbnailUrl.isNullOrEmpty()
        android.util.Log.d(
            "MangaCoverCheck",
            "manga=${manga.title} id=${manga.id} thumbnailUrl=${manga.thumbnailUrl} coverFileExists=$coverFileExists hasLocalThumbnailUrl=$hasLocalThumbnailUrl autoUpdateMetadata=${libraryPreferences.autoUpdateMetadata().get()}",
        )

        // Update manga metadata if needed
        if (libraryPreferences.autoUpdateMetadata().get()) {
            try {
                val networkManga = source.getMangaDetails(manga.toSManga())
                updateManga.awaitUpdateFromSource(manga, networkManga, manualFetch = false, coverCache)
            } catch (e: Throwable) {
                android.util.Log.e(
                    "MangaCoverCheck",
                    "getMangaDetails FAILED for manga=${manga.title}: ${e::class.simpleName}: ${e.message}",
                )
                logcat(LogPriority.ERROR, e) { "Metadata update failed for manga ${manga.id}" }
                context.maybeShowDnsToast(e, manga.thumbnailUrl)
                // getMangaDetails failed — still try to fix missing covers
                if (!coverFileExists && hasLocalThumbnailUrl) {
                    try {
                        coverCache.deleteFromCache(manga, false)
                        updateManga.awaitUpdateCoverLastModified(manga.id)
                        android.util.Log.d(
                            "MangaCoverCheck",
                            "Cover refresh triggered (catch block) for manga=${manga.title}",
                        )
                    } catch (e2: Throwable) {
                        android.util.Log.e(
                            "MangaCoverCheck",
                            "Cover refresh FAILED for manga=${manga.title}: ${e2::class.simpleName}: ${e2.message}",
                        )
                        logcat(LogPriority.ERROR, e2) { "Cover refresh failed for manga ${manga.id}" }
                    }
                }
            }
        } else if (!coverFileExists && hasLocalThumbnailUrl) {
            // autoUpdateMetadata is off, but cover is missing. The stored
            // thumbnailUrl may be stale (e.g. the source changed CDN host).
            // Call getMangaDetails to get the fresh URL, then update both
            // the thumbnailUrl and coverLastModified — same as the detail
            // view does. This matches the user's expectation: refreshing
            // the library should fetch covers just like opening the detail
            // page does.
            android.util.Log.d(
                "MangaCoverCheck",
                "autoUpdateMetadata off, fetching fresh details for cover for manga=${manga.title}",
            )
            try {
                val networkManga = source.getMangaDetails(manga.toSManga())
                updateManga.awaitUpdateFromSource(manga, networkManga, manualFetch = false, coverCache)
                android.util.Log.d("MangaCoverCheck", "Cover refresh via getMangaDetails for manga=${manga.title}")
            } catch (e: Throwable) {
                // getMangaDetails failed — fall back to just updating
                // coverLastModified with the existing (possibly stale) URL
                android.util.Log.e(
                    "MangaCoverCheck",
                    "getMangaDetails failed for cover refresh, falling back: manga=${manga.title}: ${e::class.simpleName}: ${e.message}",
                )
                try {
                    coverCache.deleteFromCache(manga, false)
                    updateManga.awaitUpdateCoverLastModified(manga.id)
                } catch (e2: Throwable) {
                    android.util.Log.e(
                        "MangaCoverCheck",
                        "Cover refresh fallback FAILED for manga=${manga.title}: ${e2::class.simpleName}: ${e2.message}",
                    )
                }
            }
        }

        // Cooperative cancel check before the heavy chapter list fetch
        if (LibraryUpdateProgressBus.isCancelRequested("Manga")) {
            throw CancellationException("User cancelled library update")
        }

        val chapters = source.getChapterList(manga.toSManga())

        // Get manga from database to account for if it was removed during the update and
        // to get latest data so it doesn't get overwritten later on
        val dbManga = getManga.await(manga.id)?.takeIf { it.favorite } ?: return emptyList()

        // Upgrade the cover only when the entry doesn't already have one
        // from a preferred provider (cheap local check — no API churn on
        // every refresh). Non-fatal.
        if (hiResCoverResolver.shouldUpgradeCover(dbManga)) {
            try {
                hiResCoverResolver.upgradeMangaCover(dbManga)
            } catch (e: Throwable) {
                logcat(LogPriority.DEBUG, e) { "Hi-res cover fetch failed for manga ${manga.id}" }
            }
        }

        return syncChaptersWithSource.await(chapters, dbManga, source, false, fetchWindow)
    }

    private suspend fun withUpdateNotification(
        updatingManga: CopyOnWriteArrayList<Manga>,
        completed: AtomicInteger,
        manga: Manga,
        publishState: () -> Unit,
        block: suspend () -> Unit,
    ) = coroutineScope {
        ensureActive()

        updatingManga.add(manga)
        notifier.showProgressNotification(
            updatingManga,
            completed.get(),
            mangaToUpdate.size,
        )
        // Publish to the in-app overlay immediately so the entry appears as
        // "currently updating" while it's being fetched — not only after it
        // completes. Without this, parallel entries that start during a slow
        // fetch are invisible to the overlay until one of them finishes.
        publishState()

        block()

        ensureActive()

        updatingManga.remove(manga)
        completed.getAndIncrement()
        notifier.showProgressNotification(
            updatingManga,
            completed.get(),
            mangaToUpdate.size,
        )
        publishState()
    }

    /**
     * Writes basic file of update errors to cache dir.
     */
    private fun writeErrorFile(errors: List<Pair<Manga, String?>>): File {
        try {
            if (errors.isNotEmpty()) {
                val file = context.createFileInCacheDir("aniyomi_update_errors.txt")
                file.bufferedWriter().use { out ->
                    out.write(
                        context.stringResource(MR.strings.library_errors_help, ERROR_LOG_HELP_URL) + "\n\n",
                    )
                    // Error file format:
                    // ! Error
                    //   # Source
                    //     - Manga
                    errors.groupBy({ it.second }, { it.first }).forEach { (error, mangas) ->
                        out.write("\n! ${error}\n")
                        mangas.groupBy { it.source }.forEach { (srcId, mangas) ->
                            val source = sourceManager.getOrStub(srcId)
                            out.write("  # $source\n")
                            mangas.forEach {
                                out.write("    - ${it.title}\n")
                            }
                        }
                    }
                }
                return file
            }
        } catch (_: Exception) {}
        return File("")
    }

    companion object {
        private const val CANONICAL_LANES = 3
        private const val TAG = "LibraryUpdate"
        private const val WORK_NAME_AUTO = "LibraryUpdate-auto"
        private const val WORK_NAME_MANUAL = "LibraryUpdate-manual"

        private const val ERROR_LOG_HELP_URL = "https://aniyomi.org/help/guides/troubleshooting"
        private const val MANGA_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 60

        /**
         * Key for collection to update.
         */
        private const val KEY_COLLECTION = "collection"
        private const val KEY_SUBTYPE = "subtype"
        fun cancelAllWorks(context: Context) {
            context.workManager.cancelAllWorkByTag(TAG)
        }

        fun setupTask(
            context: Context,
            prefInterval: Int? = null,
        ) {
            val preferences = Injekt.get<LibraryPreferences>()
            val interval = prefInterval ?: preferences.autoUpdateInterval().get()
            if (interval > 0) {
                val restrictions = preferences.autoUpdateDeviceRestrictions().get()
                val networkType = if (DEVICE_NETWORK_NOT_METERED in restrictions) {
                    NetworkType.UNMETERED
                } else {
                    NetworkType.CONNECTED
                }
                val networkRequestBuilder = NetworkRequest.Builder()
                    // Asked for by default, which would hold updates back while a VPN is on
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (DEVICE_ONLY_ON_WIFI in restrictions) {
                    networkRequestBuilder.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                }
                if (DEVICE_NETWORK_NOT_METERED in restrictions) {
                    networkRequestBuilder.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                }
                val constraints = Constraints.Builder()
                    // 'networkRequest' only applies to Android 9+, otherwise 'networkType' is used
                    .setRequiredNetworkRequest(networkRequestBuilder.build(), networkType)
                    .setRequiresCharging(DEVICE_CHARGING in restrictions)
                    .setRequiresBatteryNotLow(true)
                    .build()

                val request = PeriodicWorkRequestBuilder<MangaLibraryUpdateJob>(
                    interval.toLong(),
                    TimeUnit.HOURS,
                    10,
                    TimeUnit.MINUTES,
                )
                    .addTag(TAG)
                    .addTag(WORK_NAME_AUTO)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                    .build()

                context.workManager.enqueueUniquePeriodicWork(
                    WORK_NAME_AUTO,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            } else {
                context.workManager.cancelUniqueWork(WORK_NAME_AUTO)
            }
        }

        fun startNow(
            context: Context,
            collection: Collection? = null,
            subtype: LibrarySubtype = LibrarySubtype.ALL,
        ): Boolean {
            val wm = context.workManager
            if (wm.isRunning(TAG)) {
                // Already running either as a scheduled or manual job
                return false
            }

            val inputData = workDataOf(
                KEY_COLLECTION to collection?.id,
                KEY_SUBTYPE to subtype.name,
            )
            val request = OneTimeWorkRequestBuilder<MangaLibraryUpdateJob>()
                .addTag(TAG)
                .addTag(WORK_NAME_MANUAL)
                .setInputData(inputData)
                .build()
            wm.enqueueUniqueWork(WORK_NAME_MANUAL, ExistingWorkPolicy.KEEP, request)

            return true
        }

        fun stop(context: Context) {
            val wm = context.workManager
            val workQuery = WorkQuery.Builder.fromTags(listOf(TAG))
                .addStates(listOf(WorkInfo.State.RUNNING))
                .build()
            wm.getWorkInfos(workQuery).get()
                // Should only return one work but just in case
                .forEach {
                    wm.cancelWorkById(it.id)

                    // Re-enqueue cancelled scheduled work
                    if (it.tags.contains(WORK_NAME_AUTO)) {
                        setupTask(context)
                    }
                }
        }
    }
}
