package eu.kanade.tachiyomi.data.download.shows

import android.content.Context
import androidx.core.content.edit
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.shows.model.ShowsDownload
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.domain.entries.shows.interactor.GetAnime
import tachiyomi.domain.entries.shows.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Duration.Companion.seconds

/**
 * This class is used to persist active downloads across application restarts.
 */
class ShowsDownloadStore(
    context: Context,
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val getEpisode: GetEpisode = Injekt.get(),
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
    fun addAll(downloads: List<ShowsDownload>) {
        preferences.edit {
            downloads.forEach { putString(getKey(it), serialize(it)) }
        }
    }

    /**
     * Removes a download from the store.
     *
     * @param download the download to remove.
     */
    fun remove(download: ShowsDownload) {
        preferences.edit {
            remove(getKey(download))
        }
    }

    /**
     * Removes a list of downloads from the store.
     *
     * @param downloads the download to remove.
     */
    fun removeAll(downloads: List<ShowsDownload>) {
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
    private fun getKey(download: ShowsDownload): String {
        return download.episode.id.toString()
    }

    /**
     * Returns the saved downloads in queue order. Downloads whose source isn't
     * available stay saved, so they return once its extension does.
     */
    suspend fun restore(): List<ShowsDownload> {
        val saved = preferences.all
            .mapNotNull { (key, value) -> (value as? String)?.let(::deserialize)?.let { key to it } }
            .sortedBy { (_, obj) -> obj.order }
        if (saved.isEmpty()) return emptyList()
        // Keep numbering after what is already saved
        counter = saved.last().second.order + 1

        // Right after a cold start no extension has been loaded yet
        withTimeoutOrNull(SOURCES_TIMEOUT) { sourceManager.isInitialized.first { it } }

        val cachedAnime = mutableMapOf<Long, Anime?>()
        return saved.mapNotNull { (key, obj) ->
            val anime = cachedAnime.getOrPut(obj.animeId) { getAnime.await(obj.animeId) }
            val episode = getEpisode.await(obj.episodeId)
            if (anime == null || episode == null) {
                preferences.edit { remove(key) }
                return@mapNotNull null
            }
            val source = sourceManager.get(anime.source) as? AnimeHttpSource
                ?: return@mapNotNull null
            ShowsDownload(source, anime, episode)
        }
    }

    /**
     * Converts a download to a string.
     *
     * @param download the download to serialize.
     */
    private fun serialize(download: ShowsDownload): String {
        val obj = AnimeDownloadObject(download.anime.id, download.episode.id!!, counter++)
        return json.encodeToString(obj)
    }

    /**
     * Restore a download from a string.
     *
     * @param string the download as string.
     */
    private fun deserialize(string: String): AnimeDownloadObject? {
        return try {
            json.decodeFromString<AnimeDownloadObject>(string)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Class used for download serialization
 *
 * @param animeId the id of the anime.
 * @param episodeId the id of the episode.
 * @param order the order of the download in the queue.
 */
@Serializable
private data class AnimeDownloadObject(val animeId: Long, val episodeId: Long, val order: Int)

private val SOURCES_TIMEOUT = 60.seconds
