package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import androidx.core.content.edit
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Duration.Companion.seconds

/**
 * This class is used to persist active downloads across application restarts.
 */
class MangaDownloadStore(
    context: Context,
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getChapter: GetChapter = Injekt.get(),
) {

    /**
     * Preference file where active downloads are stored.
     */
    private val preferences = context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE)

    /**
     * Counter used to keep the queue order.
     */
    private var counter = 0

    /**
     * Adds a list of downloads to the store.
     *
     * @param downloads the list of downloads to add.
     */
    fun addAll(downloads: List<MangaDownload>) {
        preferences.edit {
            downloads.forEach { putString(getKey(it), serialize(it)) }
        }
    }

    /**
     * Removes a download from the store.
     *
     * @param download the download to remove.
     */
    fun remove(download: MangaDownload) {
        preferences.edit {
            remove(getKey(download))
        }
    }

    /**
     * Removes a list of downloads from the store.
     *
     * @param downloads the download to remove.
     */
    fun removeAll(downloads: List<MangaDownload>) {
        preferences.edit {
            downloads.forEach { remove(getKey(it)) }
        }
    }

    /**
     * Removes all the downloads from the store.
     */
    fun clear() {
        preferences.edit {
            clear()
        }
    }

    /**
     * Returns the preference's key for the given download.
     *
     * @param download the download.
     */
    private fun getKey(download: MangaDownload): String {
        return download.chapter.id.toString()
    }

    /**
     * Returns the saved downloads in queue order. Downloads whose source isn't
     * available stay saved, so they return once its extension does.
     */
    suspend fun restore(): List<MangaDownload> {
        val saved = preferences.all
            .mapNotNull { (key, value) -> (value as? String)?.let(::deserialize)?.let { key to it } }
            .sortedBy { (_, obj) -> obj.order }
        if (saved.isEmpty()) return emptyList()
        // Keep numbering after what is already saved
        counter = saved.last().second.order + 1

        // Right after a cold start no extension has been loaded yet
        withTimeoutOrNull(SOURCES_TIMEOUT) { sourceManager.isInitialized.first { it } }

        val cachedManga = mutableMapOf<Long, Manga?>()
        return saved.mapNotNull { (key, obj) ->
            val manga = cachedManga.getOrPut(obj.mangaId) { getManga.await(obj.mangaId) }
            val chapter = getChapter.await(obj.chapterId)
            if (manga == null || chapter == null) {
                preferences.edit { remove(key) }
                return@mapNotNull null
            }
            val source = sourceManager.get(obj.sourceId ?: manga.source) as? HttpSource
                ?: return@mapNotNull null
            MangaDownload(source, manga, obj.chapterUrl?.let { chapter.copy(url = it) } ?: chapter)
        }
    }

    /**
     * Converts a download to a string.
     *
     * @param download the download to serialize.
     */
    private fun serialize(download: MangaDownload): String {
        val obj = DownloadObject(
            mangaId = download.manga.id,
            chapterId = download.chapter.id,
            order = counter++,
            sourceId = download.source.id,
            // Served by another source than the entry's: the url differs from the row's
            chapterUrl = download.chapter.url.takeIf { download.source.id != download.manga.source },
        )
        return json.encodeToString(obj)
    }

    /**
     * Restore a download from a string.
     *
     * @param string the download as string.
     */
    private fun deserialize(string: String): DownloadObject? {
        return try {
            json.decodeFromString<DownloadObject>(string)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Class used for download serialization
 *
 * @param mangaId the id of the manga.
 * @param chapterId the id of the chapter.
 * @param order the order of the download in the queue.
 * @param sourceId the source to download from — a canonical manga has none of
 *   its own. Null in queues saved by older versions.
 * @param chapterUrl the chapter's url on that source, when it isn't the manga's own.
 */
@Serializable
private data class DownloadObject(
    val mangaId: Long,
    val chapterId: Long,
    val order: Int,
    val sourceId: Long? = null,
    val chapterUrl: String? = null,
)

private val SOURCES_TIMEOUT = 60.seconds
