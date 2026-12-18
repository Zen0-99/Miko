package eu.kanade.tachiyomi.data.download.novel

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.data.download.novel.model.NovelDownload
import eu.kanade.tachiyomi.novelsource.NovelCatalogueSource
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.novel.interactor.GetNovel
import tachiyomi.domain.entries.novel.model.Novel
import tachiyomi.domain.items.chapter.interactor.GetNovelChapter
import tachiyomi.domain.items.chapter.model.NovelChapter
import tachiyomi.domain.source.novel.service.NovelSourceManager

class NovelDownloadStoreTest {

    private val saved = mutableMapOf<String, String>()
    private val carrier = mockk<NovelCatalogueSource> { every { id } returns CARRIER_ID }
    private val canonical = Novel.create().copy(id = 1, url = "miko:novel:mk:1", title = "Canonical", source = 0)
    private val regular = Novel.create().copy(id = 2, url = "/regular", title = "Regular", source = CARRIER_ID)
    private val chapters = listOf(
        NovelChapter.create().copy(id = 10, novelId = 1, url = "canon:mk:1:0", name = "Chapter 1"),
        NovelChapter.create().copy(id = 20, novelId = 2, url = "/regular/1", name = "Chapter 1"),
    ).associateBy { it.id }

    private fun store(installed: Boolean = true) = NovelDownloadStore(
        context = mockk<Context> { every { getSharedPreferences(any(), any()) } returns preferences() },
        sourceManager = sourceManager(installed),
        json = Json,
        getNovel = mockk<GetNovel> {
            coEvery { await(any<Long>()) } returns null
            coEvery { await(1L) } returns canonical
            coEvery { await(2L) } returns regular
        },
        getNovelChapter = mockk<GetNovelChapter> {
            coEvery { await(any<Long>()) } answers { chapters[firstArg()] }
        },
    )

    private val canonicalDownload =
        NovelDownload(carrier, canonical, chapters.getValue(10).copy(url = "/carrier/chapter-1"))
    private val regularDownload = NovelDownload(carrier, regular, chapters.getValue(20))

    @Test
    fun `a canonical download keeps its source and chapter url over a restart`() = runTest {
        store().addAll(listOf(canonicalDownload, regularDownload))

        val restored = store().restore()

        restored shouldContainExactly listOf(canonicalDownload, regularDownload)
        restored.first().chapter.url shouldBe "/carrier/chapter-1"
    }

    @Test
    fun `a queue saved by an older version still loads`() = runTest {
        saved["20"] = """{"novelId":2,"chapterId":20,"order":0}"""
        store().restore() shouldContainExactly listOf(regularDownload)
    }

    @Test
    fun `a download waits in the store while its source is missing`() = runTest {
        store().addAll(listOf(regularDownload))

        store(installed = false).restore().shouldBeEmpty()

        store().restore() shouldContainExactly listOf(regularDownload)
    }

    @Test
    fun `a download of a deleted novel is dropped`() = runTest {
        saved["30"] = """{"novelId":3,"chapterId":30,"order":0}"""
        store().restore().shouldBeEmpty()
        saved.keys.shouldBeEmpty()
    }

    private fun sourceManager(installed: Boolean): NovelSourceManager {
        val manager = mockk<NovelSourceManager>()
        every { manager.isInitialized } returns MutableStateFlow(true)
        every { manager.get(any()) } returns null
        if (installed) every { manager.get(CARRIER_ID) } returns carrier
        return manager
    }

    private fun preferences(): SharedPreferences {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            saved[firstArg()] = secondArg()
            editor
        }
        every { editor.remove(any()) } answers {
            saved.remove(firstArg<String>())
            editor
        }
        return mockk {
            every { all } answers { saved.toMap() }
            every { edit() } returns editor
        }
    }

    private companion object {
        const val CARRIER_ID = 42L
    }
}
