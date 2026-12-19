package eu.kanade.tachiyomi.data.mikodb

import eu.kanade.domain.ui.model.Carrier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import java.util.concurrent.atomic.AtomicInteger

class CanonicalPipelineRunnerTest {

    private val canonizeWork = mockk<CanonizeWork>()
    private val sync = mockk<CanonicalChapterSync>()

    private val runner = CanonicalPipelineRunner(
        mangaBakaEnrich = mockk(relaxed = true),
        canonizeWork = canonizeWork,
        canonicalChapterSync = sync,
        canonizer = mockk(relaxed = true),
        chapterRouter = mockk(relaxed = true),
        bridge = mockk(relaxed = true),
        updateManga = mockk(relaxed = true),
        updateNovel = mockk(relaxed = true),
        episodeMap = mockk(relaxed = true),
        episodeRepository = mockk(relaxed = true),
        loadCanonicalEpisodes = mockk(relaxed = true),
        sourcePreferences = mockk(relaxed = true),
    )

    private val manga = Manga.create().copy(id = 1L, url = "mk:mb:1", thumbnailUrl = null)

    private fun chapters(n: Int) = List(n) { Chapter.create().copy(id = it.toLong()) }

    private suspend fun resultFor(outcome: CanonizeWork.Outcome, added: Int): CanonicalPipelineRunner.RefreshResult {
        coEvery { canonizeWork.run(any(), any(), any(), any()) } returns outcome
        coEvery { sync.sync(any(), any(), any()) } returns chapters(added)
        return runner.launchManga("mk:mb:1", manga, force = true)!!.await()
    }

    @Test
    fun `new chapters are counted`() = runBlocking {
        assertEquals(
            CanonicalPipelineRunner.RefreshResult.NewItems(3),
            resultFor(CanonizeWork.Outcome.Canonized(3, 0), added = 3),
        )
    }

    @Test
    fun `no new chapters reads as up to date`() = runBlocking {
        assertEquals(
            CanonicalPipelineRunner.RefreshResult.UpToDate,
            resultFor(CanonizeWork.Outcome.Canonized(3, 0), added = 0),
        )
        assertEquals(CanonicalPipelineRunner.RefreshResult.UpToDate, resultFor(CanonizeWork.Outcome.Fresh, 0))
    }

    @Test
    fun `failed outcomes map to reportable results`() = runBlocking {
        assertEquals(
            CanonicalPipelineRunner.RefreshResult.ServerUnavailable,
            resultFor(CanonizeWork.Outcome.PostFailed, 0),
        )
        assertEquals(
            CanonicalPipelineRunner.RefreshResult.SourcesFailed(listOf("Mangadex")),
            resultFor(CanonizeWork.Outcome.TooManyFailures(setOf("en.mangadex")), 0),
        )
        assertEquals(
            CanonicalPipelineRunner.RefreshResult.NoSource,
            resultFor(CanonizeWork.Outcome.NoVerifiedFeeds(), 0),
        )
    }

    @Test
    fun `forced refresh waits for the running one and then runs its own`() = runBlocking {
        val calls = AtomicInteger(0)
        val forcedFlags = mutableListOf<Boolean>()
        coEvery { canonizeWork.run(any(), Carrier.MANGA, any(), any()) } coAnswers {
            synchronized(forcedFlags) { forcedFlags += arg<Boolean>(3) }
            calls.incrementAndGet()
            delay(200)
            CanonizeWork.Outcome.Canonized(1, 0)
        }
        coEvery { sync.sync(any(), any(), any()) } returns chapters(1)

        val first = runner.launchManga("mk:mb:1", manga, force = true)
        val second = runner.launchManga("mk:mb:1", manga, force = true)
        assertNotNull(first)
        assertNotNull(second)
        // While the first run is busy the second must not have started
        delay(80)
        assertEquals(1, calls.get())
        first!!.await()
        second!!.await()
        assertEquals(2, calls.get())
        assertEquals(listOf(true, true), forcedFlags)
        coVerify(exactly = 2) { canonizeWork.run(any(), Carrier.MANGA, any(), any()) }
    }

    @Test
    fun `automatic launch is skipped while a run is in flight`() = runBlocking {
        coEvery { canonizeWork.run(any(), any(), any(), any()) } coAnswers {
            delay(200)
            CanonizeWork.Outcome.Fresh
        }
        coEvery { sync.sync(any(), any(), any()) } returns emptyList()

        val first = runner.launchManga("mk:mb:1", manga)
        assertNotNull(first)
        assertNull(runner.launchManga("mk:mb:1", manga))
        assertEquals(CanonicalPipelineRunner.RefreshResult.UpToDate, first!!.await())
    }
}
