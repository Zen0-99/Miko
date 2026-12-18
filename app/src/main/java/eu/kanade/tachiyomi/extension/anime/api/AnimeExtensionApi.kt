package eu.kanade.tachiyomi.extension.anime.api

import android.content.Context
import eu.kanade.tachiyomi.data.mikodb.MikoDbManager
import eu.kanade.tachiyomi.extension.ExtensionUpdateNotifier
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.anime.model.AnimeLoadResult
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionLoader
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.domain.extensionrepo.anime.interactor.GetAnimeExtensionRepo
import mihon.domain.extensionrepo.anime.interactor.UpdateAnimeExtensionRepo
import mihon.domain.extensionrepo.model.ExtensionRepo
import mihon.domain.extensionrepo.service.ExtensionIndexEntry
import mihon.domain.extensionrepo.service.ExtensionRepoService
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.time.Instant
import kotlin.time.Duration.Companion.days

internal class AnimeExtensionApi {

    private val networkService: NetworkHelper by injectLazy()
    private val preferenceStore: PreferenceStore by injectLazy()
    private val getExtensionRepo: GetAnimeExtensionRepo by injectLazy()
    private val updateExtensionRepo: UpdateAnimeExtensionRepo by injectLazy()
    private val animeExtensionManager: AnimeExtensionManager by injectLazy()
    private val json: Json by injectLazy()
    private val extensionRepoService: ExtensionRepoService by injectLazy()
    private val mikoDbManager: MikoDbManager by injectLazy()

    private val lastExtCheck: Preference<Long> by lazy {
        preferenceStore.getLong("last_ext_check", 0)
    }

    /** Repo-index fetch outcome — [reposFetched] counts repos whose index
     *  actually loaded, so callers can tell "no extensions published" from
     *  "every repo unreachable" (the latter must not wipe cached state). */
    data class FindResult(
        val extensions: List<AnimeExtension.Available>,
        val reposFetched: Int,
        val reposTotal: Int,
    )

    private data class RepoFetch(
        val extensions: List<AnimeExtension.Available>,
        val fetched: Boolean,
    )

    suspend fun findExtensions(): FindResult {
        return withIOContext {
            val repos = getExtensionRepo.getAll()
            val results = repos
                .map { async { getExtensions(it) } }
                .awaitAll()
            FindResult(
                extensions = results.flatMap { it.extensions },
                reposFetched = results.count { it.fetched },
                reposTotal = repos.size,
            )
        }
    }

    private suspend fun getExtensions(extRepo: ExtensionRepo): RepoFetch {
        val repoBaseUrl = extRepo.baseUrl
        return try {
            // Best-effort: repos shipping a miko.json sidecar (MikoDB) sync the
            // identity DB + binding metadata here. No-op for ordinary repos.
            mikoDbManager.trySync(repoBaseUrl)
            val entries = extensionRepoService.fetchExtensionIndex(repoBaseUrl)
                ?: return RepoFetch(emptyList(), fetched = false)
            RepoFetch(entries.toAnimeExtensions(), fetched = true)
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to get extensions from $repoBaseUrl" }
            RepoFetch(emptyList(), fetched = false)
        }
    }

    private fun List<ExtensionIndexEntry>.toAnimeExtensions(): List<AnimeExtension.Available> {
        return this
            // Combined repos (MikoDB) also ship manga + novel extensions —
            // keep them out of the anime list.
            .filterNot {
                val pkg = it.pkgName.lowercase()
                pkg.contains("novel") ||
                    pkg.contains("tachiyomi.extension.") ||
                    pkg.contains("tachiyomi.manga") ||
                    pkg.contains("keiyoushi")
            }
            .filter {
                it.libVersion >= AnimeExtensionLoader.LIB_VERSION_MIN &&
                    it.libVersion <= AnimeExtensionLoader.LIB_VERSION_MAX
            }
            .map {
                AnimeExtension.Available(
                    name = it.name,
                    pkgName = it.pkgName,
                    versionName = it.versionName,
                    versionCode = it.versionCode,
                    libVersion = it.libVersion,
                    lang = it.lang,
                    isNsfw = it.isNsfw,
                    isTorrent = it.isTorrent,
                    sources = it.sources.map { src ->
                        AnimeExtension.Available.AnimeSource(
                            id = src.id,
                            lang = src.lang,
                            name = src.name,
                            baseUrl = src.baseUrl,
                        )
                    },
                    apkName = it.apkName,
                    iconUrl = it.iconUrl,
                    repoUrl = it.repoUrl,
                    apkUrl = it.apkUrl,
                )
            }
    }

    suspend fun checkForUpdates(
        context: Context,
        fromAvailableExtensionList: Boolean = false,
    ): List<AnimeExtension.Installed>? {
        // Limit checks to once a day at most
        if (fromAvailableExtensionList &&
            Instant.now().toEpochMilli() < lastExtCheck.get() + 1.days.inWholeMilliseconds
        ) {
            return null
        }

        // Update extension repo details
        updateExtensionRepo.awaitAll()

        val fresh = if (fromAvailableExtensionList) {
            null
        } else {
            findExtensions().also { lastExtCheck.set(Instant.now().toEpochMilli()) }
        }
        val extensions = fresh?.extensions
            ?: animeExtensionManager.availableExtensionsFlow.value

        val installedExtensions = AnimeExtensionLoader.loadExtensions(context)
            .filterIsInstance<AnimeLoadResult.Success>()
            .map { it.extension }

        val extensionsWithUpdate = mutableListOf<AnimeExtension.Installed>()
        for (installedExt in installedExtensions) {
            val pkgName = installedExt.pkgName
            val availableExt = extensions.find { it.pkgName == pkgName } ?: continue

            val hasUpdatedVer = availableExt.versionCode > installedExt.versionCode
            val hasUpdatedLib = availableExt.libVersion > installedExt.libVersion
            val hasUpdate = hasUpdatedVer || hasUpdatedLib
            if (hasUpdate) {
                extensionsWithUpdate.add(installedExt)
            }
        }

        // Feed the fetched snapshot into the manager so the installed
        // list's hasUpdate flags — and therefore the extensions screen's
        // "updates pending" section — agree with this notification.
        // Skipped when every repo failed: an empty snapshot would wipe
        // the last good state.
        if (fresh != null && fresh.reposFetched > 0) {
            animeExtensionManager.applyAvailableExtensions(fresh.extensions)
        }

        if (extensionsWithUpdate.isNotEmpty()) {
            ExtensionUpdateNotifier(context).promptUpdates(
                names = extensionsWithUpdate.map { it.name },
                anime = true,
            )
        }

        return extensionsWithUpdate
    }

    private fun List<AnimeExtensionJsonObject>.toExtensions(repoUrl: String): List<AnimeExtension.Available> {
        return this
            .filter {
                val libVersion = it.extractLibVersion()
                libVersion >= AnimeExtensionLoader.LIB_VERSION_MIN && libVersion <= AnimeExtensionLoader.LIB_VERSION_MAX
            }
            .map {
                AnimeExtension.Available(
                    name = it.name.substringAfter("Aniyomi: "),
                    pkgName = it.pkg,
                    versionName = it.version,
                    versionCode = it.code,
                    libVersion = it.extractLibVersion(),
                    lang = it.lang,
                    isNsfw = it.nsfw == 1,
                    isTorrent = it.torrent == 1,
                    sources = it.sources?.map(extensionAnimeSourceMapper).orEmpty(),
                    apkName = it.apk,
                    iconUrl = "$repoUrl/icon/${it.pkg}.png",
                    repoUrl = repoUrl,
                )
            }
    }

    fun getApkUrl(extension: AnimeExtension.Available): String {
        return extension.apkUrl.ifEmpty { "${extension.repoUrl}/apk/${extension.apkName}" }
    }

    private fun AnimeExtensionJsonObject.extractLibVersion(): Double {
        return version.substringBeforeLast('.').toDouble()
    }
}

@Serializable
private data class AnimeExtensionJsonObject(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val code: Long,
    val version: String,
    val nsfw: Int,
    val torrent: Int = 0,
    val sources: List<AnimeExtensionSourceJsonObject>?,
)

@Serializable
private data class AnimeExtensionSourceJsonObject(
    val id: Long,
    val lang: String,
    val name: String,
    val baseUrl: String,
)

private val extensionAnimeSourceMapper: (AnimeExtensionSourceJsonObject) -> AnimeExtension.Available.AnimeSource = {
    AnimeExtension.Available.AnimeSource(
        id = it.id,
        lang = it.lang,
        name = it.name,
        baseUrl = it.baseUrl,
    )
}
