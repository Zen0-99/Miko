package eu.kanade.tachiyomi.data.download.novel

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.extension.novel.NovelExtensionManager
import eu.kanade.tachiyomi.novelsource.NovelCatalogueSource
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.entries.novel.model.Novel
import tachiyomi.domain.items.chapter.model.NovelChapter
import tachiyomi.domain.source.novel.service.NovelSourceManager
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.io.File

/**
 * Canonical novels have source id 0, while their chapters are saved in the
 * folder of whichever source served them.
 */
class NovelDownloadCacheTest {

    @TempDir
    lateinit var tempDir: File

    private val canonical = Novel.create().copy(url = "miko:novel:mk:1", title = TITLE, source = 0)
    private val chapter1 = NovelChapter.create().copy(id = 1, name = "Chapter 1")
    private val chapter2 = NovelChapter.create().copy(id = 2, name = "Chapter 2")

    @Test
    fun `the folder name is the same for every instance of a source`() {
        val provider = NovelDownloadProvider(mockk(), mockk())
        provider.getSourceDirName(source(FIRST, "First")) shouldBe "First (EN)"
    }

    @Test
    fun `canonical chapters follow the folder of the source that served them`() = runBlocking<Unit> {
        val novelDir = dir(TITLE, file("Chapter 1.txt"))
        val cache = cache(dir("First (EN)", novelDir), dir("Second (EN)"))

        // Found by the disk scan, although the source is not a NovelHttpSource
        withTimeout(10_000) { while (!cache.has(chapter1)) delay(10) }
        cache.getDownloadCount(canonical) shouldBe 1

        cache.addChapter("Chapter 2.txt", novelDir, canonical, SECOND)
        cache.has(chapter2) shouldBe true
        cache.has(chapter2, FIRST) shouldBe false
        cache.getDownloadCount(canonical) shouldBe 2
        cache.sourceIdsWith(TITLE) shouldBe setOf(FIRST, SECOND)

        cache.removeChapters(listOf(chapter2), canonical, SECOND)
        cache.has(chapter2) shouldBe false
        cache.has(chapter1) shouldBe true

        cache.removeNovel(canonical, FIRST)
        cache.getDownloadCount(canonical) shouldBe 0
    }

    private fun NovelDownloadCache.has(chapter: NovelChapter, sourceId: Long = canonical.source) =
        isChapterDownloaded(chapter.name, chapter.scanlator, TITLE, sourceId, skipCache = false)

    private fun cache(vararg sourceDirs: UniFile): NovelDownloadCache {
        Injekt.addSingleton(
            mockk<NovelExtensionManager> { every { isInitialized } returns MutableStateFlow(true) },
        )
        val context = mockk<Context> { every { cacheDir } returns tempDir }
        val storage = mockk<StorageManager> {
            every { changes } returns MutableSharedFlow()
            every { getDownloadsDirectory() } returns dir("downloads", *sourceDirs)
        }
        val sources = listOf(source(FIRST, "First"), source(SECOND, "Second"))
        val sourceManager = mockk<NovelSourceManager> {
            every { isInitialized } returns MutableStateFlow(true)
            every { getCatalogueSources() } returns sources
            every { getStubSources() } returns emptyList()
            every { getOrStub(any()) } answers { sources.first { it.id == firstArg<Long>() } }
        }
        return NovelDownloadCache(context, NovelDownloadProvider(context, storage), sourceManager, storage)
    }

    private fun source(sourceId: Long, sourceName: String) = mockk<NovelCatalogueSource> {
        every { id } returns sourceId
        every { name } returns sourceName
        every { lang } returns "en"
    }

    private fun file(fileName: String) = mockk<UniFile>(relaxed = true) {
        every { name } returns fileName
        every { isFile } returns true
        every { isDirectory } returns false
    }

    private fun dir(dirName: String, vararg children: UniFile) = mockk<UniFile>(relaxed = true) {
        every { name } returns dirName
        every { isFile } returns false
        every { isDirectory } returns true
        every { listFiles() } returns arrayOf(*children)
        every { findFile(any()) } answers { children.find { it.name == firstArg<String>() } }
    }

    private companion object {
        const val TITLE = "Some Novel"
        const val FIRST = 1L
        const val SECOND = 2L
    }
}
