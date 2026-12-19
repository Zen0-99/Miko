package eu.kanade.tachiyomi.data.mikodb

import eu.kanade.domain.ui.model.Carrier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.novel.model.Novel
import tachiyomi.domain.entries.shows.model.Anime
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap

/**
 * App-scoped driver for the canonical enrich → canonize → sync chain
 * (13-02/13-03). Previously ran in `screenModelScope`, where navigating
 * away — or simply leaving an entry open long enough for the scope to
 * recycle — cancelled the chain mid-flight and `runCatching` swallowed
 * the CancellationException, leaving every canonical row chapter-less.
 *
 * Now the chain survives screen disposal: the entry screens only kick
 * off the work and observe results through their chapter flows. Dedupe
 * is per work id — repeat opens while a run is in flight are no-ops,
 * and finished runs re-check `CanonicalChapterMap.isStale` cheaply.
 */
class CanonicalPipelineRunner(
    private val mangaBakaEnrich: MangaBakaEnrich = Injekt.get(),
    private val canonizeWork: CanonizeWork = Injekt.get(),
    private val canonicalChapterSync: CanonicalChapterSync = Injekt.get(),
    private val canonizer: LibraryCanonizer = Injekt.get(),
    private val chapterRouter: CanonicalChapterRouter = Injekt.get(),
    private val bridge: MangaNovelIdBridge = Injekt.get(),
    private val updateManga: eu.kanade.domain.entries.manga.interactor.UpdateManga = Injekt.get(),
    private val updateNovel: eu.kanade.domain.entries.novel.interactor.UpdateNovel = Injekt.get(),
    private val episodeMap: CanonicalEpisodeMap = Injekt.get(),
    private val episodeRepository: EpisodeRepository = Injekt.get(),
    private val loadCanonicalEpisodes: LoadCanonicalEpisodes = Injekt.get(),
    private val sourcePreferences: eu.kanade.domain.source.service.SourcePreferences = Injekt.get(),
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val lastRanAt = ConcurrentHashMap<String, Long>()

    /**
     * Re-open debounce — every detail open kicks a launch, and the
     * chain itself is internally freshness-gated (enrich tag, isStale),
     * but a full re-run still rewrites the chapter list under the
     * reader's eyes. Repeat launches inside this window are skipped.
     */
    private fun shouldRun(workId: String): Boolean {
        val last = lastRanAt[workId] ?: return true
        return System.currentTimeMillis() - last > DEBOUNCE_MS
    }

    /** What a pipeline run found — drives the manual-refresh message. */
    sealed interface RefreshResult {
        data class NewItems(val count: Int) : RefreshResult
        data object UpToDate : RefreshResult
        data object NoSource : RefreshResult
        data class SourcesFailed(val names: List<String>) : RefreshResult
        data object ServerUnavailable : RefreshResult
        data object Failed : RefreshResult
    }

    /**
     * Runs [body] under the work's lock. Automatic launches (not [force])
     * are skipped (null) when debounced or already running; a forced
     * (manual) launch waits for the in-flight run, then runs its own with
     * the gates bypassed, so a manual refresh is never swallowed.
     */
    private fun launchGuarded(
        workId: String,
        force: Boolean,
        tag: String,
        body: suspend () -> RefreshResult,
    ): Deferred<RefreshResult>? {
        val lock = locks.getOrPut(workId) { Mutex() }
        suspend fun guarded(): RefreshResult = try {
            body()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "[CanonicalPipeline] $tag run failed for $workId" }
            RefreshResult.Failed
        } finally {
            lastRanAt[workId] = System.currentTimeMillis()
        }
        if (force) return scope.async { lock.withLock { guarded() } }
        if (!shouldRun(workId) || !lock.tryLock()) return null
        return scope.async {
            try {
                guarded()
            } finally {
                lock.unlock()
            }
        }
    }

    private fun CanonizeWork.Outcome.toResult(added: Int): RefreshResult = when (this) {
        is CanonizeWork.Outcome.Canonized -> if (added > 0) RefreshResult.NewItems(added) else RefreshResult.UpToDate
        CanonizeWork.Outcome.Fresh -> RefreshResult.UpToDate
        CanonizeWork.Outcome.NoWork -> RefreshResult.NoSource
        is CanonizeWork.Outcome.NoVerifiedFeeds ->
            if (failed.isEmpty()) RefreshResult.NoSource else RefreshResult.SourcesFailed(failed.map(::sourceLabel))
        is CanonizeWork.Outcome.TooManyFailures -> RefreshResult.SourcesFailed(failed.map(::sourceLabel))
        CanonizeWork.Outcome.PostFailed -> RefreshResult.ServerUnavailable
    }

    private fun sourceLabel(pkg: String): String =
        pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }

    /** Enrich → canonize → materialize chapters for a canonical manga row.
     *  [force] bypasses the re-open debounce and the canonize recency gate
     *  for explicit user refreshes. Returns the run (null when skipped) so
     *  manual refreshes can hold the spinner and report what was found. */
    fun launchManga(workId: String, manga: Manga, force: Boolean = false): Deferred<RefreshResult>? {
        return launchGuarded(workId, force, "manga") {
            run {
                var id = workId
                var row = manga
                // `mk:m:` rows are provisional local mints — re-resolve
                // so a work the catalog learned since minting retargets
                // onto its real id before enrich/canonize run.
                if (id.startsWith(WorkIdMint.PREFIX)) {
                    canonizer.promoteLocalMint(row)?.let { (m, newId) ->
                        row = m
                        id = newId
                    }
                }
                // Seeded rows arrive with empty provider_links — enrich
                // first so golden-source selection has links to bind.
                mangaBakaEnrich.run(id, row)
                val outcome = canonizeWork.run(id, Carrier.MANGA, force = force)
                val added = canonicalChapterSync.sync(row, id).size
                // Covers: recognized hi-res art (mangadex/anilist/...)
                // is sticky and never restomped. Everything else —
                // blank covers, and stored provider URLs that may be
                // dead (host drift, CDN shards dying) — takes the
                // winning carrier's live `getMangaDetails` art, which
                // is identity-gated unlike a fuzzy title search.
                val storedCover = row.thumbnailUrl
                if (storedCover.isNullOrBlank() ||
                    !eu.kanade.tachiyomi.data.cover.HiResCoverResolver.isPreferredCoverUrl(storedCover)
                ) {
                    // A user-picked carrier donates art first — the cover
                    // follows the provider the user reads through
                    // (carrierCoverUrl already orders the pin first).
                    // Otherwise the canonical catalog cover — stable across
                    // carrier churn — beats the winning feed's art, so
                    // binding a new provider never restomps the cover.
                    val pinnedCover = if (sourcePreferences.preferredCarrierFor(id) != null) {
                        runCatching {
                            chapterRouter.carrierCoverUrl(id, WorkIdResolver.MEDIUM_MANGA)
                        }.getOrNull()
                    } else {
                        null
                    }
                    val cover = pinnedCover
                        ?: bridge.byWorkId(id)?.coverUrl?.takeUnless { it.isBlank() }
                        ?: (outcome as? CanonizeWork.Outcome.Canonized)
                            ?.bestDetails?.thumbnailUrl?.takeUnless { it.isBlank() }
                        ?: runCatching {
                            chapterRouter.carrierCoverUrl(id, WorkIdResolver.MEDIUM_MANGA)
                        }.getOrNull()
                    if (!cover.isNullOrBlank() && cover != storedCover) {
                        updateManga.await(
                            tachiyomi.domain.entries.manga.model.MangaUpdate(
                                id = row.id,
                                thumbnailUrl = cover,
                                coverLastModified = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
                outcome.toResult(added)
            }
        }
    }

    /** Same as [launchManga] for canonical novel/book rows. */
    fun launchNovel(workId: String, novel: Novel, force: Boolean = false): Deferred<RefreshResult>? {
        return launchGuarded(workId, force, "novel") {
            run {
                var id = workId
                var row = novel
                if (id.startsWith(WorkIdMint.PREFIX)) {
                    canonizer.promoteLocalMint(row)?.let { (n, newId) ->
                        row = n
                        id = newId
                    }
                }
                mangaBakaEnrich.run(id, row)
                val outcome = canonizeWork.run(id, Carrier.BOOKS, force = force)
                val added = canonicalChapterSync.syncNovel(row, id).size
                val storedCover = row.thumbnailUrl
                if (storedCover.isNullOrBlank() ||
                    !eu.kanade.tachiyomi.data.cover.HiResCoverResolver.isPreferredCoverUrl(storedCover)
                ) {
                    // Same pin-first ladder as the manga leg — a carrier
                    // the user picked owns the cover; canonical catalog
                    // art beats feed art so carrier churn can't restomp.
                    val pinnedCover = if (sourcePreferences.preferredCarrierFor(id) != null) {
                        runCatching {
                            chapterRouter.carrierCoverUrl(id, WorkIdResolver.MEDIUM_BOOKS)
                        }.getOrNull()
                    } else {
                        null
                    }
                    val cover = pinnedCover
                        ?: bridge.byWorkId(id)?.coverUrl?.takeUnless { it.isBlank() }
                        ?: (outcome as? CanonizeWork.Outcome.Canonized)
                            ?.bestDetails?.thumbnailUrl?.takeUnless { it.isBlank() }
                        ?: runCatching {
                            chapterRouter.carrierCoverUrl(id, WorkIdResolver.MEDIUM_BOOKS)
                        }.getOrNull()
                    if (!cover.isNullOrBlank() && cover != storedCover) {
                        updateNovel.await(
                            tachiyomi.domain.entries.novel.model.NovelUpdate(
                                id = row.id,
                                thumbnailUrl = cover,
                                coverLastModified = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
                outcome.toResult(added)
            }
        }
    }

    /**
     * Shows leg (19-03): canonize episodes for a canonical shows row.
     *
     * Unlike manga/books there is no enrich step — shows works resolve
     * `mk:imdb:`/`mk:hs:` ids server-side (the works_cache row is
     * already the resolve output), there is no MangaBaka-equivalent
     * catalog for anime to fetch, and no `mk:m:`-promotion analog
     * exists for Anime. The artifact itself couriers canonical episode
     * metadata inside the canonize feeds (D-04a). [anime] is carried
     * for the 19-04 hydration seam (canonical_episodes → episode rows)
     * and deliberately skips the cover pass — Cinemeta already supplies
     * show covers, and `carrierCoverUrl` is manga/novel-shaped.
     */
    fun launchShows(workId: String, anime: Anime, force: Boolean = false): Deferred<RefreshResult>? {
        return launchGuarded(workId, force, "shows") {
            run {
                val outcome = canonizeWork.run(workId, Carrier.SHOWS, force = force)
                val before = episodeRepository.getEpisodeByAnimeId(anime.id).size
                // 19-04: canonical hydration (canonical_episodes →
                // episode rows) — overlays canon fields onto the
                // materialized Cinemeta rows; user-owned fields are
                // never part of the update. Runs regardless of the
                // canonize outcome (a fresh canon may still not have
                // hydrated this device).
                val canon = episodeMap.forWork(workId)
                if (canon.isNotEmpty()) {
                    loadCanonicalEpisodes.apply(
                        anime,
                        episodeRepository.getEpisodeByAnimeId(anime.id),
                        canon,
                    )
                }
                val after = episodeRepository.getEpisodeByAnimeId(anime.id).size
                outcome.toResult((after - before).coerceAtLeast(0))
            }
        }
    }

    private companion object {
        const val DEBOUNCE_MS = 10L * 60 * 1000
    }
}
