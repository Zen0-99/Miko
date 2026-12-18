package eu.kanade.tachiyomi.extension.manga.api

import android.content.Context
import eu.kanade.tachiyomi.data.mikodb.MikoDbManager
import eu.kanade.tachiyomi.extension.ExtensionUpdateNotifier
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.manga.model.MangaLoadResult
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.domain.extensionrepo.manga.interactor.GetMangaExtensionRepo
import mihon.domain.extensionrepo.manga.interactor.UpdateMangaExtensionRepo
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

internal class MangaExtensionApi {

    private val networkService: NetworkHelper by injectLazy()
    private val preferenceStore: PreferenceStore by injectLazy()
    private val getExtensionRepo: GetMangaExtensionRepo by injectLazy()
    private val updateExtensionRepo: UpdateMangaExtensionRepo by injectLazy()
    private val extensionManager: MangaExtensionManager by injectLazy()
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
        val extensions: List<MangaExtension.Available>,
        val reposFetched: Int,
        val reposTotal: Int,
    )

    private data class RepoFetch(
        val extensions: List<MangaExtension.Available>,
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
            RepoFetch(entries.toMangaExtensions(), fetched = true)
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to get extensions from $repoBaseUrl" }
            RepoFetch(emptyList(), fetched = false)
        }
    }

    private fun List<ExtensionIndexEntry>.toMangaExtensions(): List<MangaExtension.Available> {
        return this
            // Combined repos (MikoDB) also ship anime + novel extensions —
            // keep them out of the manga list.
            .filterNot {
                val pkg = it.pkgName.lowercase()
                pkg.contains("animeextension") ||
                    pkg.contains("aniyomi") ||
                    pkg.contains(".anime.") ||
                    pkg.contains("yokai.extension.novel") ||
                    pkg.contains("tachiyomi.novel") ||
                    pkg.contains(".novel.")
            }
            .filter {
                it.libVersion >= MangaExtensionLoader.LIB_VERSION_MIN &&
                    it.libVersion <= MangaExtensionLoader.LIB_VERSION_MAX
            }
            .map {
                MangaExtension.Available(
                    name = it.name,
                    pkgName = it.pkgName,
                    versionName = it.versionName,
                    versionCode = it.versionCode,
                    libVersion = it.libVersion,
                    lang = it.lang,
                    isNsfw = it.isNsfw,
                    sources = it.sources.map { src ->
                        MangaExtension.Available.MangaSource(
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
    ): List<MangaExtension.Installed>? {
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
            ?: extensionManager.availableExtensionsFlow.value

        val installedExtensions = MangaExtensionLoader.loadMangaExtensions(context)
            .filterIsInstance<MangaLoadResult.Success>()
            .map { it.extension }

        val extensionsWithUpdate = mutableListOf<MangaExtension.Installed>()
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
            extensionManager.applyAvailableExtensions(fresh.extensions)
        }

        if (extensionsWithUpdate.isNotEmpty()) {
            ExtensionUpdateNotifier(context).promptUpdates(extensionsWithUpdate.map { it.name })
        }

        return extensionsWithUpdate
    }

    private fun List<ExtensionJsonObject>.toExtensions(repoUrl: String): List<MangaExtension.Available> {
        return this
            .filter {
                val libVersion = it.extractLibVersion()
                libVersion >= MangaExtensionLoader.LIB_VERSION_MIN && libVersion <= MangaExtensionLoader.LIB_VERSION_MAX
            }
            .map {
                MangaExtension.Available(
                    name = it.name.substringAfter("Tachiyomi: "),
                    pkgName = it.pkg,
                    versionName = it.version,
                    versionCode = it.code,
                    libVersion = it.extractLibVersion(),
                    lang = it.lang,
                    isNsfw = it.nsfw == 1,
                    sources = it.sources?.map(extensionSourceMapper).orEmpty(),
                    apkName = it.apk,
                    iconUrl = "$repoUrl/icon/${it.pkg}.png",
                    repoUrl = repoUrl,
                )
            }
    }

    fun getApkUrl(extension: MangaExtension.Available): String {
        return extension.apkUrl.ifEmpty { "${extension.repoUrl}/apk/${extension.apkName}" }
    }

    private fun ExtensionJsonObject.extractLibVersion(): Double {
        return version.substringBeforeLast('.').toDouble()
    }
}

@Serializable
private data class ExtensionJsonObject(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val code: Long,
    val version: String,
    val nsfw: Int,
    val sources: List<ExtensionSourceJsonObject>?,
)

@Serializable
private data class ExtensionSourceJsonObject(
    val id: Long,
    val lang: String,
    val name: String,
    val baseUrl: String,
)

private val extensionSourceMapper: (ExtensionSourceJsonObject) -> MangaExtension.Available.MangaSource = {
    MangaExtension.Available.MangaSource(
        id = it.id,
        lang = it.lang,
        name = it.name,
        baseUrl = it.baseUrl,
    )
}
