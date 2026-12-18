package eu.kanade.tachiyomi.di

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import data.History
import data.Mangas
import dataanime.Animehistory
import dataanime.Animes
import datanovel.Novelhistory
import datanovel.Novels
import eu.kanade.domain.track.anime.store.DelayedAnimeTrackingStore
import eu.kanade.domain.track.manga.store.DelayedMangaTrackingStore
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.cache.AnimeBackgroundCache
import eu.kanade.tachiyomi.data.cache.AnimeCoverCache
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.data.cache.NovelCoverCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadProvider
import eu.kanade.tachiyomi.data.download.novel.NovelDownloadCache
import eu.kanade.tachiyomi.data.download.novel.NovelDownloadManager
import eu.kanade.tachiyomi.data.download.novel.NovelDownloadProvider
import eu.kanade.tachiyomi.data.download.shows.ShowsDownloadCache
import eu.kanade.tachiyomi.data.download.shows.ShowsDownloadManager
import eu.kanade.tachiyomi.data.download.shows.ShowsDownloadProvider
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.novel.JsNovelPluginManager
import eu.kanade.tachiyomi.extension.novel.NetworkNovelPluginDownloader
import eu.kanade.tachiyomi.extension.novel.NovelExtensionManager
import eu.kanade.tachiyomi.extension.novel.NovelPluginSourceFactory
import eu.kanade.tachiyomi.extension.novel.api.NetworkNovelPluginIndexFetcher
import eu.kanade.tachiyomi.extension.novel.api.NovelPluginApi
import eu.kanade.tachiyomi.extension.novel.api.NovelPluginApiFacade
import eu.kanade.tachiyomi.extension.novel.api.NovelPluginIndexFetcher
import eu.kanade.tachiyomi.extension.novel.api.NovelPluginIndexParser
import eu.kanade.tachiyomi.extension.novel.api.NovelPluginRepoProvider
import eu.kanade.tachiyomi.extension.novel.api.NovelPluginRepoProviderImpl
import eu.kanade.tachiyomi.extension.novel.runtime.NovelDomainAliasResolver
import eu.kanade.tachiyomi.extension.novel.runtime.NovelJsRuntimeFactory
import eu.kanade.tachiyomi.extension.novel.runtime.NovelJsSourceFactory
import eu.kanade.tachiyomi.extension.novel.runtime.NovelPluginAssetBindings
import eu.kanade.tachiyomi.extension.novel.runtime.NovelPluginRuntimeOverrides
import eu.kanade.tachiyomi.metadata.MetadataSourceManager
import eu.kanade.tachiyomi.metadata.cinemeta.CinemetaMetadataSource
import eu.kanade.tachiyomi.metadata.stream.LoadCinemetaEpisodes
import eu.kanade.tachiyomi.metadata.stream.SourceMappingCache
import eu.kanade.tachiyomi.metadata.stream.StreamResolver
import eu.kanade.tachiyomi.metadata.stream.TitleMatcher
import eu.kanade.tachiyomi.metadata.tmdb.TmdbDiscover
import eu.kanade.tachiyomi.metadata.tmdb.TmdbKeyProvider
import eu.kanade.tachiyomi.metadata.tmdb.TmdbSeasonPosters
import eu.kanade.tachiyomi.network.JavaScriptEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.anime.AndroidAnimeSourceManager
import eu.kanade.tachiyomi.source.manga.AndroidMangaSourceManager
import eu.kanade.tachiyomi.source.novel.AndroidNovelSourceManager
import eu.kanade.tachiyomi.ui.player.ExternalIntents
import eu.kanade.tachiyomi.ui.reader.novel.tts.render.ChapterAudioRenderManager
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import miko.core.common.torrent.TorrentServerApi
import miko.core.common.torrent.TorrentServerUtils
import nl.adaptivity.xmlutil.XmlDeclMode.Charset
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.storage.AndroidStorageFolderProvider
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.MangaUpdateStrategyColumnAdapter
import tachiyomi.data.NovelUpdateStrategyColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.extension.novel.AndroidNovelPluginKeyValueStore
import tachiyomi.data.extension.novel.NovelPluginDownloader
import tachiyomi.data.extension.novel.NovelPluginInstaller
import tachiyomi.data.extension.novel.NovelPluginInstallerFacade
import tachiyomi.data.extension.novel.NovelPluginKeyValueStore
import tachiyomi.data.handlers.anime.AndroidAnimeDatabaseHandler
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.AndroidMangaDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.data.handlers.novel.AndroidNovelDatabaseHandler
import tachiyomi.data.handlers.novel.NovelDatabaseHandler
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.source.novel.service.NovelSourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.mi.data.AnimeDatabase
import tachiyomi.novel.data.NovelDatabase
import tachiyomi.source.local.entries.anime.LocalAnimeFetchTypeManager
import tachiyomi.source.local.image.anime.LocalAnimeBackgroundManager
import tachiyomi.source.local.image.anime.LocalAnimeCoverManager
import tachiyomi.source.local.image.anime.LocalEpisodeThumbnailManager
import tachiyomi.source.local.image.manga.LocalMangaCoverManager
import tachiyomi.source.local.io.anime.LocalAnimeSourceFileSystem
import tachiyomi.source.local.io.manga.LocalMangaSourceFileSystem
import uy.kohesive.injekt.api.InjektModule
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.addSingletonFactory
import uy.kohesive.injekt.api.get

class AppModule(val app: Application) : InjektModule {

    override fun InjektRegistrar.registerInjectables() {
        addSingleton(app)

        val sqlDriverManga = AndroidSqliteDriver(
            schema = Database.Schema,
            context = app,
            name = "tachiyomi.db",
            factory = if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Support database inspector in Android Studio
                FrameworkSQLiteOpenHelperFactory()
            } else {
                RequerySQLiteOpenHelperFactory()
            },
            callback = object : AndroidSqliteDriver.Callback(Database.Schema) {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    setPragma(db, "foreign_keys = ON")
                    setPragma(db, "journal_mode = WAL")
                    setPragma(db, "synchronous = NORMAL")
                }
                private fun setPragma(db: SupportSQLiteDatabase, pragma: String) {
                    val cursor = db.query("PRAGMA $pragma")
                    cursor.moveToFirst()
                    cursor.close()
                }
            },
        )

        val sqlDriverAnime = AndroidSqliteDriver(
            schema = AnimeDatabase.Schema,
            context = app,
            name = "tachiyomi.animedb",
            factory = if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Support database inspector in Android Studio
                FrameworkSQLiteOpenHelperFactory()
            } else {
                RequerySQLiteOpenHelperFactory()
            },
            callback = object : AndroidSqliteDriver.Callback(AnimeDatabase.Schema) {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    setPragma(db, "foreign_keys = ON")
                    setPragma(db, "journal_mode = WAL")
                    setPragma(db, "synchronous = NORMAL")
                }
                private fun setPragma(db: SupportSQLiteDatabase, pragma: String) {
                    val cursor = db.query("PRAGMA $pragma")
                    cursor.moveToFirst()
                    cursor.close()
                }
            },
        )

        addSingletonFactory {
            Database(
                driver = sqlDriverManga,
                historyAdapter = History.Adapter(
                    last_readAdapter = DateColumnAdapter,
                ),
                mangasAdapter = Mangas.Adapter(
                    genreAdapter = StringListColumnAdapter,
                    update_strategyAdapter = MangaUpdateStrategyColumnAdapter,
                ),
            )
        }

        addSingletonFactory {
            AnimeDatabase(
                driver = sqlDriverAnime,
                animehistoryAdapter = Animehistory.Adapter(
                    last_seenAdapter = DateColumnAdapter,
                ),
                animesAdapter = Animes.Adapter(
                    genreAdapter = StringListColumnAdapter,
                    update_strategyAdapter = AnimeUpdateStrategyColumnAdapter,
                    fetch_typeAdapter = FetchTypeColumnAdapter,
                ),
            )
        }

        addSingletonFactory<MangaDatabaseHandler> {
            AndroidMangaDatabaseHandler(
                get(),
                sqlDriverManga,
            )
        }

        addSingletonFactory<AnimeDatabaseHandler> {
            AndroidAnimeDatabaseHandler(
                get(),
                sqlDriverAnime,
            )
        }

        val sqlDriverNovel = AndroidSqliteDriver(
            schema = NovelDatabase.Schema,
            context = app,
            name = "tachiyomi.noveldb",
            factory = if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                FrameworkSQLiteOpenHelperFactory()
            } else {
                RequerySQLiteOpenHelperFactory()
            },
            callback = object : AndroidSqliteDriver.Callback(NovelDatabase.Schema) {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    setPragma(db, "foreign_keys = ON")
                    setPragma(db, "journal_mode = WAL")
                    setPragma(db, "synchronous = NORMAL")
                }
                private fun setPragma(db: SupportSQLiteDatabase, pragma: String) {
                    val cursor = db.query("PRAGMA $pragma")
                    cursor.moveToFirst()
                    cursor.close()
                }
            },
        )

        addSingletonFactory {
            NovelDatabase(
                driver = sqlDriverNovel,
                novelhistoryAdapter = Novelhistory.Adapter(
                    last_readAdapter = DateColumnAdapter,
                ),
                novelsAdapter = Novels.Adapter(
                    genreAdapter = StringListColumnAdapter,
                    update_strategyAdapter = NovelUpdateStrategyColumnAdapter,
                ),
            )
        }

        addSingletonFactory<NovelDatabaseHandler> {
            AndroidNovelDatabaseHandler(
                get(),
                sqlDriverNovel,
            )
        }

        val sqlDriverAchievements = AndroidSqliteDriver(
            schema = tachiyomi.db.achievement.AchievementsDatabase.Schema,
            context = app,
            name = "tachiyomi.achievementsdb",
            factory = if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                FrameworkSQLiteOpenHelperFactory()
            } else {
                RequerySQLiteOpenHelperFactory()
            },
            callback = object : AndroidSqliteDriver.Callback(tachiyomi.db.achievement.AchievementsDatabase.Schema) {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    setPragma(db, "foreign_keys = ON")
                    setPragma(db, "journal_mode = WAL")
                    setPragma(db, "synchronous = NORMAL")
                }
                private fun setPragma(db: SupportSQLiteDatabase, pragma: String) {
                    val cursor = db.query("PRAGMA $pragma")
                    cursor.moveToFirst()
                    cursor.close()
                }
            },
        )

        addSingletonFactory {
            tachiyomi.data.achievement.database.AchievementsDatabase(
                driver = sqlDriverAchievements,
            )
        }

        addSingletonFactory {
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
        }
        addSingletonFactory {
            XML {
                defaultPolicy {
                    ignoreUnknownChildren()
                }
                autoPolymorphic = true
                xmlDeclMode = Charset
                indent = 2
                xmlVersion = XmlVersion.XML10
            }
        }
        addSingletonFactory<ProtoBuf> {
            ProtoBuf
        }

        addSingletonFactory { ChapterCache(app, get()) }

        addSingletonFactory { MangaCoverCache(app) }
        addSingletonFactory { AnimeCoverCache(app) }
        addSingletonFactory { AnimeBackgroundCache(app) }
        addSingletonFactory { NovelCoverCache(app) }

        addSingletonFactory { NetworkHelper(app, get()) }
        addSingletonFactory { JavaScriptEngine(app) }

        addSingletonFactory<MangaSourceManager> { AndroidMangaSourceManager(app, get(), get()) }
        addSingletonFactory<AnimeSourceManager> { AndroidAnimeSourceManager(app, get(), get()) }

        addSingletonFactory<MetadataSourceManager> {
            MetadataSourceManager(
                listOf(CinemetaMetadataSource(get(), get())),
            )
        }

        // --- Stream resolver wiring ---
        addSingletonFactory { TitleMatcher() }
        addSingletonFactory { SourceMappingCache(get()) }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.MikoDbManager(app) }
        addSingletonFactory {
            eu.kanade.tachiyomi.data.mikodb.MangaNovelIdBridge(
                mapFile = { get<eu.kanade.tachiyomi.data.mikodb.MikoDbManager>().mangaMapFile() },
            )
        }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.WorkIdentityApi() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.SeenReporter() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.MintTelemetry() }
        // 20-06: local (work, provider) removes — survive re-mints and
        // level-ups; restored via MikoBackup.
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CarrierExclusions() }
        // 20-04: community-verified tier overlay — the single
        // effectiveTier seam all carrier/ranking reads go through.
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.ProviderTiers() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.WorksBrowseApi() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.WorkIdResolver() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.LibrarySubtypeResolver() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalCatalog() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalEntryUnifier(get(), get(), get(), get(), get()) }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.MangaBakaEnrich() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.GoldenSources() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalChapterMap() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalEpisodeMap() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.SeriesMatcher() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalFeedCollector() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.ProviderFinder() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonizeWork() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.LoadCanonicalEpisodes() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalChapterSync() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalPipelineRunner() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalChapterRouter() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.CanonicalVolumes() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.WorkCarriers() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.LibraryCanonizer() }
        addSingletonFactory { eu.kanade.tachiyomi.data.mikodb.LibraryWorkPrefetcher() }

        // --- User-built home catalog rows (Phase 18) ---
        addSingletonFactory { eu.kanade.tachiyomi.data.catalogrows.CatalogRowStore(get(), get()) }
        addSingletonFactory { eu.kanade.tachiyomi.data.catalogrows.ExtensionCatalogFeed(get(), get(), get()) }
        addSingletonFactory { eu.kanade.tachiyomi.data.catalogrows.LibraryCatalogFeed(get(), get(), get()) }

        // --- Discovery feeds: disk cache, webtoon pill source, start warmer ---
        addSingletonFactory {
            eu.kanade.tachiyomi.data.catalogrows.DiscoveryFeedStore(
                java.io.File(app.filesDir, "discovery_feeds.json"),
                get(),
            )
        }
        addSingletonFactory { eu.kanade.tachiyomi.data.cover.CoverUpdateBus() }
        addSingletonFactory { eu.kanade.tachiyomi.data.catalogrows.DiscoveryFeeds() }
        addSingletonFactory {
            eu.kanade.tachiyomi.data.catalogrows.CatalogRowResolver(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
            )
        }
        addSingletonFactory {
            eu.kanade.tachiyomi.metadata.cinemeta.CinemetaCatalogFeed(get(), get(), get())
        }
        addSingletonFactory { eu.kanade.tachiyomi.data.comments.CommentsApi() }
        addSingletonFactory { eu.kanade.tachiyomi.data.comments.DeviceIdentityProvider(app) }
        addSingletonFactory { eu.kanade.tachiyomi.data.comments.RulesetProvider() }
        addSingletonFactory { eu.kanade.tachiyomi.data.comments.ThreadIdResolver() }
        addSingletonFactory { eu.kanade.tachiyomi.data.comments.ChapterThreadResolver() }
        addSingletonFactory {
            StreamResolver(
                sourceManager = get(),
                networkToLocalAnime = get(),
                sourceMappingCache = get(),
                titleMatcher = get(),
                stremioStreamAddonClient = get(),
                stremioStreamResolver = get(),
                stremioAddonConfig = get(),
                mikoDbManager = get(),
                animeExtensionManager = get(),
                getAnime = get(),
                getEpisode = get(),
                getEpisodesByAnimeId = get(),
                syncEpisodesWithSource = get(),
            )
        }
        addSingletonFactory {
            eu.kanade.tachiyomi.metadata.stream.stremio.StremioStreamAddonClient(
                networkHelper = get(),
                json = get(),
            )
        }
        addSingletonFactory { eu.kanade.tachiyomi.metadata.stream.stremio.StremioStreamResolver() }
        addSingletonFactory {
            eu.kanade.tachiyomi.metadata.stream.stremio.StremioAddonConfig(
                preferenceStore = get(),
            )
        }
        addSingletonFactory {
            eu.kanade.tachiyomi.metadata.stream.MagnetResolver(
                torrentServerApi = get(),
                torrentServerUtils = get(),
            )
        }
        addSingletonFactory { LoadCinemetaEpisodes(get(), get(), get(), get(), get()) }
        addSingletonFactory { eu.kanade.tachiyomi.metadata.stream.CinemetaEntryUnifier(get(), get(), get(), get()) }
        addSingletonFactory { TmdbSeasonPosters(get(), get()) }
        addSingletonFactory { TmdbKeyProvider(get()) }
        addSingletonFactory { TmdbDiscover(get(), get(), get()) }
        addSingletonFactory { eu.kanade.tachiyomi.metadata.openlibrary.OpenLibraryTrending() }
        addSingletonFactory {
            eu.kanade.tachiyomi.data.cover.HiResCoverResolver(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
            )
        }

        // --- JS novel plugin runtime wiring ---
        // Storage for plugin scripts and custom assets — must bind the
        // interface type: consumers inject NovelPluginStorage, not the
        // Default impl, and untyped inference registers the concrete class.
        addSingletonFactory<tachiyomi.data.extension.novel.NovelPluginStorage> {
            tachiyomi.data.extension.novel.DefaultNovelPluginStorage(
                java.io.File(app.filesDir, "novel_plugins").absolutePath,
            )
        }
        // Key-value store for plugin settings (SharedPreferences-backed)
        addSingletonFactory<tachiyomi.data.extension.novel.NovelPluginKeyValueStore> {
            tachiyomi.data.extension.novel.AndroidNovelPluginKeyValueStore(app)
        }
        // Network downloader for plugin scripts
        addSingletonFactory<tachiyomi.data.extension.novel.NovelPluginDownloader> {
            eu.kanade.tachiyomi.extension.novel.NetworkNovelPluginDownloader(
                get<eu.kanade.tachiyomi.network.NetworkHelper>().client,
            )
        }
        // Installer that downloads + verifies + stores plugin scripts
        addSingletonFactory<tachiyomi.data.extension.novel.NovelPluginInstallerFacade> {
            tachiyomi.data.extension.novel.NovelPluginInstaller(get(), get(), get())
        }
        // Asset bindings for custom JS/CSS injection
        addSingletonFactory {
            eu.kanade.tachiyomi.extension.novel.runtime.NovelPluginAssetBindings(get())
        }
        // Plugin index fetcher + parser (for browsing available plugins)
        addSingletonFactory<eu.kanade.tachiyomi.extension.novel.api.NovelPluginIndexFetcher> {
            eu.kanade.tachiyomi.extension.novel.api.NetworkNovelPluginIndexFetcher(
                get<eu.kanade.tachiyomi.network.NetworkHelper>().client,
            )
        }
        addSingletonFactory {
            eu.kanade.tachiyomi.extension.novel.api.NovelPluginIndexParser(get())
        }
        // Repo provider — bridges JS plugin API to the shared extension repo table
        addSingletonFactory<eu.kanade.tachiyomi.extension.novel.api.NovelPluginRepoProvider> {
            eu.kanade.tachiyomi.extension.novel.api.NovelPluginRepoProviderImpl(get())
        }
        // Plugin API facade — fetches available plugins from all repos
        addSingletonFactory<eu.kanade.tachiyomi.extension.novel.api.NovelPluginApiFacade> {
            eu.kanade.tachiyomi.extension.novel.api.NovelPluginApi(get(), get(), get())
        }
        // Runtime overrides (domain aliases, script patches)
        addSingletonFactory {
            eu.kanade.tachiyomi.extension.novel.runtime.NovelPluginRuntimeOverrides.fromJson(get(), null)
        }
        // Domain alias resolver (uses runtime overrides)
        addSingletonFactory {
            eu.kanade.tachiyomi.extension.novel.runtime.NovelDomainAliasResolver(get())
        }
        // J2V8 runtime factory
        addSingletonFactory {
            eu.kanade.tachiyomi.extension.novel.runtime.NovelJsRuntimeFactory(
                context = app,
                networkHelper = get(),
                keyValueStore = get(),
                json = get(),
                domainAliasResolver = get(),
            )
        }
        // Source factory — creates NovelJsSource instances from installed plugins
        addSingletonFactory<eu.kanade.tachiyomi.extension.novel.NovelPluginSourceFactory> {
            eu.kanade.tachiyomi.extension.novel.runtime.NovelJsSourceFactory(
                runtimeFactory = get(),
                pluginStorage = get(),
                json = get(),
                runtimeOverrides = get(),
                keyValueStore = get(),
                assetBindings = get(),
            )
        }
        // JS plugin manager — orchestrates install/uninstall/refresh
        addSingletonFactory { eu.kanade.tachiyomi.extension.novel.JsNovelPluginManager(get(), get(), get()) }

        // Source manager — now wired with JS plugin sources flow
        addSingletonFactory<NovelSourceManager> {
            val jsPluginManager = get<eu.kanade.tachiyomi.extension.novel.JsNovelPluginManager>()
            val sourceFactory = get<eu.kanade.tachiyomi.extension.novel.NovelPluginSourceFactory>()
            val jsSourcesFlow = jsPluginManager.installedPluginsFlow.map { plugins ->
                plugins.mapNotNull { plugin -> sourceFactory.create(plugin) }
            }
            AndroidNovelSourceManager(
                app,
                get(),
                get(),
                kotlinx.coroutines.Dispatchers.IO,
                jsSourcesFlow,
                builtInSources = listOf<eu.kanade.tachiyomi.novelsource.NovelSource>(
                    eu.kanade.tachiyomi.source.novel.abs.AbsNovelSource(),
                    eu.kanade.tachiyomi.source.novel.librivox.LibriVoxSource(),
                    eu.kanade.tachiyomi.source.novel.ia.InternetArchiveSource(),
                ),
            )
        }

        addSingletonFactory { MangaExtensionManager(app) }
        addSingletonFactory { AnimeExtensionManager(app) }
        addSingletonFactory { NovelExtensionManager(app) }

        addSingletonFactory { MangaDownloadProvider(app) }
        addSingletonFactory { MangaDownloadManager(app) }
        addSingletonFactory { MangaDownloadCache(app) }

        addSingletonFactory { ShowsDownloadProvider(app) }
        addSingletonFactory { ShowsDownloadManager(app) }
        addSingletonFactory { ShowsDownloadCache(app) }

        addSingletonFactory { NovelDownloadProvider(app) }
        addSingletonFactory { NovelDownloadManager(app) }
        addSingletonFactory { NovelDownloadCache(app) }
        addSingletonFactory { ChapterAudioRenderManager(app) }
        addSingletonFactory { eu.kanade.tachiyomi.ui.reader.novel.tts.audiobook.AudiobookPlayerController(app) }

        addSingletonFactory { TrackerManager(app) }
        addSingletonFactory { DelayedAnimeTrackingStore(app) }
        addSingletonFactory { DelayedMangaTrackingStore(app) }

        // Achievement system repositories
        addSingletonFactory<tachiyomi.domain.achievement.repository.AchievementRepository> {
            tachiyomi.data.achievement.repository.AchievementRepositoryImpl(get())
        }
        addSingletonFactory<tachiyomi.domain.achievement.repository.ActivityDataRepository> {
            tachiyomi.data.achievement.ActivityDataRepositoryImpl(get())
        }
        addSingletonFactory<tachiyomi.domain.achievement.repository.UserProfileRepository> {
            tachiyomi.data.achievement.UserProfileRepositoryImpl(get())
        }
        // Entry repositories (needed by achievement handlers)
        addSingletonFactory<tachiyomi.domain.entries.manga.repository.MangaRepository> {
            tachiyomi.data.entries.manga.MangaRepositoryImpl(get())
        }
        addSingletonFactory<tachiyomi.domain.entries.shows.repository.AnimeRepository> {
            tachiyomi.data.entries.shows.AnimeRepositoryImpl(get())
        }
        addSingletonFactory<tachiyomi.domain.entries.novel.repository.NovelRepository> {
            tachiyomi.data.entries.novel.NovelRepositoryImpl(get())
        }

        // Achievement system managers and handlers
        addSingletonFactory<tachiyomi.data.achievement.localization.AchievementTextResolver> {
            eu.kanade.tachiyomi.data.achievement.localization.AchievementTextResolverImpl(app)
        }
        addSingletonFactory { tachiyomi.data.achievement.loader.AchievementLoader(app, get(), get(), get()) }
        addSingletonFactory { tachiyomi.data.achievement.handler.PointsManager(get()) }
        addSingletonFactory { tachiyomi.data.achievement.UserProfileManager(get()) }
        addSingletonFactory {
            tachiyomi.data.achievement.UnlockableManager(
                AndroidPreferenceStore(
                    app,
                    app.getSharedPreferences("achievement_unlockables", Context.MODE_PRIVATE),
                ),
                get(),
            )
        }
        addSingletonFactory { tachiyomi.data.achievement.handler.AchievementEventBus() }
        addSingletonFactory { tachiyomi.data.achievement.handler.FeatureUsageCollector(get()) }
        addSingletonFactory { tachiyomi.data.achievement.handler.SessionManager(get(), get()) }
        addSingletonFactory {
            tachiyomi.data.achievement.handler.checkers.DiversityAchievementChecker(get(), get(), get())
        }
        addSingletonFactory { tachiyomi.data.achievement.handler.checkers.StreakAchievementChecker(get()) }
        addSingletonFactory { tachiyomi.data.achievement.handler.checkers.TimeBasedAchievementChecker(get(), get()) }
        addSingletonFactory { tachiyomi.data.achievement.handler.checkers.FeatureBasedAchievementChecker(get(), get()) }
        addSingletonFactory { tachiyomi.data.achievement.handler.AchievementRuleRegistry(get(), get(), get()) }
        // RuleContextImpl is not registered as a singleton because it requires
        // runtime data (allProgress, allAchievementsMap) that is not available at DI time.
        // It is created on-demand by AchievementHandler.
        addSingletonFactory {
            tachiyomi.data.achievement.handler.AchievementCalculator(
                repository = get(),
                mangaHandler = get(),
                animeHandler = get(),
                novelHandler = get(),
                diversityChecker = get(),
                streakChecker = get(),
                achievementsDatabase = get(),
                ruleRegistry = get(),
                featureCollector = get(),
                pointsManager = get(),
                mangaRepository = get(),
                animeRepository = get(),
                novelRepository = get(),
                unlockableManager = get(),
                userProfileManager = get(),
                activityDataRepository = get(),
            )
        }
        addSingletonFactory {
            tachiyomi.data.achievement.handler.AchievementHandler(
                eventBus = get(),
                repository = get(),
                diversityChecker = get(),
                streakChecker = get(),
                timeBasedChecker = get(),
                featureBasedChecker = get(),
                featureCollector = get(),
                pointsManager = get(),
                unlockableManager = get(),
                mangaHandler = get(),
                animeHandler = get(),
                novelHandler = get(),
                mangaRepository = get(),
                animeRepository = get(),
                novelRepository = get(),
                userProfileManager = get(),
                activityDataRepository = get(),
                ruleRegistry = get(),
            )
        }
        // Force eager init of AchievementsDatabase
        get<tachiyomi.data.achievement.database.AchievementsDatabase>()

        addSingletonFactory { ImageSaver(app) }

        addSingletonFactory { AndroidStorageFolderProvider(app) }

        addSingletonFactory { LocalMangaSourceFileSystem(get()) }
        addSingletonFactory { LocalMangaCoverManager(app, get()) }

        addSingletonFactory { LocalAnimeSourceFileSystem(get()) }
        addSingletonFactory { LocalAnimeBackgroundManager(app, get()) }
        addSingletonFactory { LocalAnimeCoverManager(app, get()) }
        addSingletonFactory { LocalAnimeFetchTypeManager(app, get()) }
        addSingletonFactory { LocalEpisodeThumbnailManager(app, get()) }

        addSingletonFactory { StorageManager(app, get()) }

        addSingletonFactory { ExternalIntents() }

        addSingletonFactory { eu.kanade.domain.savedsearches.manga.MangaFilterSerializer() }
        addSingletonFactory { eu.eu.kanade.domain.savedsearches.shows.AnimeFilterSerializer() }
        addSingletonFactory { eu.kanade.domain.savedsearches.novel.NovelFilterSerializer() }

        addSingletonFactory { TorrentServerApi(get(), get()) }
        addSingletonFactory { TorrentServerUtils(get(), get()) }

        // Suggestions pipeline
        addSingletonFactory { eu.kanade.tachiyomi.data.suggestions.SuggestionCoordinator(get()) }
        addSingletonFactory { eu.kanade.tachiyomi.data.suggestions.shows.AnimeSearchFallbackEngine() }
        addSingletonFactory { eu.kanade.tachiyomi.data.suggestions.manga.MangaSearchFallbackEngine() }
        addSingletonFactory { eu.kanade.tachiyomi.data.suggestions.novel.NovelSearchFallbackEngine() }
        addSingletonFactory { eu.kanade.tachiyomi.data.suggestions.novel.NovelRelatedSuggestionCoordinator() }

        // Asynchronously init expensive components for a faster cold start
        ContextCompat.getMainExecutor(app).execute {
            get<NetworkHelper>()

            get<MangaSourceManager>()
            get<AnimeSourceManager>()

            get<Database>()
            get<AnimeDatabase>()

            get<MangaDownloadManager>()
            get<ShowsDownloadManager>()
        }
    }
}
