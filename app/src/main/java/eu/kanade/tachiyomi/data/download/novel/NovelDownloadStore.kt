package eu.kanade.tachiyomi.data.download.novel

import android.content.Context
import androidx.core.content.edit
import eu.kanade.tachiyomi.data.download.novel.model.NovelDownload
import eu.kanade.tachiyomi.novelsource.NovelCatalogueSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.domain.entries.novel.interactor.GetNovel
import tachiyomi.domain.entries.novel.model.Novel
import tachiyomi.domain.items.chapter.interactor.GetNovelChapter
import tachiyomi.domain.source.novel.service.NovelSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Duration.Companion.seconds

class NovelDownloadStore(
    context: Context,
    private val sourceManager: NovelSourceManager = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getNovel: GetNovel = Injekt.get(),
    private val getNovelChapter: GetNovelChapter = Injekt.get(),
) {

    private val preferences = context.getSharedPreferences("novel_active_downloads", Context.MODE_PRIVATE)

    private var counter = 0

    fun addAll(downloads: List<NovelDownload>) {
        preferences.edit {
            downloads.forEach { putString(getKey(it), serialize(it)) }
        }
    }

    fun remove(download: NovelDownload) {
        preferences.edit {
            remove(getKey(download))
        }
    }

    fun removeAll(downloads: List<NovelDownload>) {
        preferences.edit {
            downloads.forEach { remove(getKey(it)) }
        }
    }

    fun clear() {
        preferences.edit {
            clear()
        }
    }

    private fun getKey(download: NovelDownload): String {
        return download.chapter.id.toString()
    }

    /**
     * Returns the saved downloads in queue order. Downloads whose source isn't
     * available stay saved, so they return once its extension does.
     */
    suspend fun restore(): List<NovelDownload> {
        val saved = preferences.all
            .mapNotNull { (key, value) -> (value as? String)?.let(::deserialize)?.let { key to it } }
            .sortedBy { (_, obj) -> obj.order }
        if (saved.isEmpty()) return emptyList()
        // Keep numbering after what is already saved
        counter = saved.last().second.order + 1

        // Right after a cold start no extension has been loaded yet
        withTimeoutOrNull(SOURCES_TIMEOUT) { sourceManager.isInitialized.first { it } }

        val cachedNovel = mutableMapOf<Long, Novel?>()
        return saved.mapNotNull { (key, obj) ->
            val novel = cachedNovel.getOrPut(obj.novelId) { getNovel.await(obj.novelId) }
            val chapter = getNovelChapter.await(obj.chapterId)
            if (novel == null || chapter == null) {
                preferences.edit { remove(key) }
                return@mapNotNull null
            }
            val source = sourceManager.get(obj.sourceId ?: novel.source) as? NovelCatalogueSource
                ?: return@mapNotNull null
            NovelDownload(source, novel, obj.chapterUrl?.let { chapter.copy(url = it) } ?: chapter)
        }
    }

    private fun serialize(download: NovelDownload): String {
        val obj = NovelDownloadObject(
            novelId = download.novel.id,
            chapterId = download.chapter.id,
            order = counter++,
            sourceId = download.source.id,
            // Served by another source than the entry's: the url differs from the row's
            chapterUrl = download.chapter.url.takeIf { download.source.id != download.novel.source },
        )
        return json.encodeToString(obj)
    }

    private fun deserialize(string: String): NovelDownloadObject? {
        return try {
            json.decodeFromString<NovelDownloadObject>(string)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Class used for download serialization
 *
 * @param sourceId the source to download from — a canonical novel has none of
 *   its own. Null in queues saved by older versions.
 * @param chapterUrl the chapter's url on that source, when it isn't the novel's own.
 */
@Serializable
private data class NovelDownloadObject(
    val novelId: Long,
    val chapterId: Long,
    val order: Int,
    val sourceId: Long? = null,
    val chapterUrl: String? = null,
)

private val SOURCES_TIMEOUT = 60.seconds
