package eu.kanade.tachiyomi.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.BackupReader
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.creators.CategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.ExtensionStoresBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.SourcesBackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionStoreRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.source.Source as MangaSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.domain.extension.interactor.GetExtensionStores
import mihon.domain.extension.model.ExtensionStore
import mihon.domain.extension.repository.ExtensionStoreRepository
import okhttp3.OkHttpClient
import okio.Buffer
import okio.Source
import okio.buffer
import okio.gzip
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.backup.RestoreRepositoryImpl
import tachiyomi.data.backup.SyncStateRepositoryImpl
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.track.TrackRepositoryImpl
import tachiyomi.domain.backup.model.RestoreMerge
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.source.service.SourceManager
import java.util.Properties
import kotlin.time.Clock

const val SOURCE = 1L
const val URL = "/title/1"
const val CHAPTER_URL = "/chapter/1"

/** A device with a real database and the app's own backup, restore and sync code. */
class SyncTestDevice(private val name: String = "Device") {
    val driver = JdbcSqliteDriver(
        JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { put("foreign_keys", "true") },
    ).also { Database.Schema.synchronous().create(it) }
    val database = DatabaseBindings.providesDatabase(driver)
    val manga = MangaRepositoryImpl(database)
    val chapters = ChapterRepositoryImpl(database)
    val categories = CategoryRepositoryImpl(database)
    private val tracks = TrackRepositoryImpl(database)
    val syncState = SyncStateRepositoryImpl(database)

    val extensionStores = mutableListOf<ExtensionStore>()
    private val extensionStoreRepository = mockk<ExtensionStoreRepository> {
        coEvery { getAll() } answers { extensionStores.toList() }
        coEvery { upsert(any()) } answers {
            val store = firstArg<ExtensionStore>()
            extensionStores.removeAll { it.indexUrl == store.indexUrl }
            extensionStores += store
        }
    }

    private val sourceManager = mockk<SourceManager> {
        coEvery { getOrStub(any()) } returns mockk<MangaSource> {
            every { id } returns SOURCE
            every { name } returns "Source"
            every { language } returns "en"
        }
    }

    private val restorer = MangaRestorer(
        restoreRepository = RestoreRepositoryImpl(database, manga, chapters, tracks, categories),
        getCategories = GetCategories(categories),
        fetchInterval = FetchInterval(GetChaptersByMangaId(chapters)),
        sourceManager = sourceManager,
    )
    private val mangaCreator = MangaBackupCreator(
        mangaRepository = manga,
        chapterRepository = chapters,
        categoryRepository = categories,
        historyRepository = HistoryRepositoryImpl(database),
        trackRepository = tracks,
        syncStateRepository = syncState,
    )
    private val categoriesCreator = CategoriesBackupCreator(GetCategories(categories), syncState)
    private val uploadCreator = SyncUploadCreator(
        mangaRepository = manga,
        mangaBackupCreator = mangaCreator,
        categoriesBackupCreator = categoriesCreator,
        sourcesBackupCreator = SourcesBackupCreator(sourceManager),
        extensionStoresBackupCreator = ExtensionStoresBackupCreator(GetExtensionStores(extensionStoreRepository)),
        parser = ProtoBuf,
    )

    private var position = SyncPosition()

    /** The titles in the last upload, by URL. */
    var lastSent = emptyList<String>()
        private set

    /** Run once the next upload has been built, as something the user does during a sync would be. */
    var duringSync: (suspend () -> Unit)? = null

    suspend fun restore(backup: Backup, merge: RestoreMerge = RestoreMerge.ADD) {
        restorer.restore(backup.backupManga, backup.backupCategories, merge)
    }

    suspend fun backup(): Backup {
        val entries = manga.getFavorites() + manga.getReadMangaNotInLibrary()
        return Backup(
            backupManga = mangaCreator(entries, BackupOptions()).toList(),
            backupCategories = categories.getAll()
                .filterNot { it.isSystemCategory }
                .map { BackupCategory(name = it.name, order = it.order, flags = it.flags) },
        )
    }

    /** One v2 sync, restoring the way BackupRestorer does for it. */
    suspend fun syncV2(server: TestServer, everything: Boolean = false) {
        val session = SyncV2Session(
            client = SyncV2Client(OkHttpClient(), server.url, server.apiKey, SyncDevice(name, name, "test")),
            syncStateRepository = syncState,
            parser = ProtoBuf,
            createUpload = { only ->
                uploadCreator(only).also { upload ->
                    val reader = BackupReader(Buffer().write(upload).let { (it as Source).gzip().buffer() }, ProtoBuf)
                    lastSent = buildList { while (reader.nextEntry()) add(reader.readEntry().url) }
                    duringSync?.invoke()
                    duringSync = null
                }
            },
            restore = { body ->
                val reader = BackupReader(Buffer().write(body), ProtoBuf)
                val entries = buildList { while (reader.nextEntry()) add(reader.readEntry()) }
                val metadata = reader.readMetadata()
                restorer.restore(entries, metadata.backupCategories, RestoreMerge.HIGHEST_VERSION)
                val storeRestorer = ExtensionStoreRestorer(extensionStoreRepository)
                metadata.backupExtensionStores.forEach { storeRestorer(it) }
            },
        )
        position = session.sync(position, everything)
    }

    suspend fun addCategory(name: String) = categories.insert(NewCategory(name = name, flags = 0))

    suspend fun renameCategory(from: String, to: String) =
        categories.updateName(categories.getAll().single { it.name == from }.id, to)

    suspend fun deleteCategory(name: String) = categories.delete(categories.getAll().single { it.name == name }.id)

    suspend fun allCategoryNames(): List<String> =
        categories.getAll().filterNot { it.isSystemCategory }.sortedBy { it.order }.map { it.name }

    suspend fun entry(url: String = URL): Manga = manga.getMangaByUrlAndSourceId(url, SOURCE)!!

    suspend fun chapter(url: String = CHAPTER_URL): Chapter =
        chapters.getChapterByMangaId(entry().id).single { it.url == url }

    suspend fun categoryNames(url: String = URL): List<String> =
        categories.getCategoriesByMangaIds(listOf(entry(url).id)).values.flatten().map { it.name }.sorted()

    /** @param at replaces the recorded time, to control the order of events between devices. */
    suspend fun setRead(read: Boolean, at: Long? = null, url: String = CHAPTER_URL) {
        val chapter = chapter(url)
        chapters.update(ChapterUpdate(chapter.id) { this.read = read })
        if (at == null) return
        val stamped = database.chapterQueries.getSyncStateByMangaIds(listOf(chapter.mangaId))
            .awaitAsList()
            .single { it.remote_url == url }
        check(stamped.state_progress_modified_at > 1_000_000) { "Change was not recorded" }
        database.chapterQueries.setSyncState(stamped.state_sync_version, at, chapter.id)
    }

    suspend fun setFavorite(favorite: Boolean, at: Long? = null, url: String = URL) {
        val id = entry(url).id
        manga.update(MangaUpdate(id) { favoriteAt = if (favorite) Clock.System.now() else null })
        stampLibrary(id, at)
    }

    suspend fun setCategories(vararg names: String, at: Long? = null, url: String = URL) {
        val id = entry(url).id
        val ids = categories.getAll().filter { it.name in names }.map { it.id }
        manga.setMangaCategories(id, ids)
        stampLibrary(id, at)
    }

    private suspend fun stampLibrary(id: Long, at: Long?) {
        if (at == null) return
        val state = database.mangaQueries.getSyncState(id).awaitAsOne()
        check(state.state_library_modified_at > 1_000_000) { "Change was not recorded" }
        database.mangaQueries.setSyncState(state.state_sync_version, at, id)
    }
}
