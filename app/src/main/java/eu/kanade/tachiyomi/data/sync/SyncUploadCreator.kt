package eu.kanade.tachiyomi.data.sync

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.BackupWriter
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.creators.CategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.ExtensionStoresBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.SourcesBackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import okio.buffer
import okio.gzip
import tachiyomi.domain.manga.repository.MangaRepository

/**
 * Builds the gzipped backup a v2 sync sends. Unlike a backup file it may be empty, as a new device's is, and it
 * leaves out settings, which stay per device.
 */
@Inject
class SyncUploadCreator(
    private val mangaRepository: MangaRepository,
    private val mangaBackupCreator: MangaBackupCreator,
    private val categoriesBackupCreator: CategoriesBackupCreator,
    private val sourcesBackupCreator: SourcesBackupCreator,
    private val extensionStoresBackupCreator: ExtensionStoresBackupCreator,
    private val parser: ProtoBuf,
) {

    /** @param only the titles to include, or null for the whole library. All categories always go. */
    suspend operator fun invoke(only: Set<Long>? = null): ByteArray {
        val compressed = Buffer()
        (compressed as okio.Sink).gzip().buffer().use { sink ->
            val writer = BackupWriter(sink, parser)
            // Titles name their categories by order alone, and the server can end up holding two categories that
            // were each made in the same position. Adding part of the uid keeps them apart and sorts the same.
            val categories = categoriesBackupCreator()
            val sharedOrders = categories.associate { it.order to (it.order.shl(32) or it.uid.and(0xFFFF_FFFF)) }
            categories.forEach { it.order = sharedOrders.getValue(it.order) }
            val sourceIds = mutableSetOf<Long>()
            val entries = (mangaRepository.getFavorites() + mangaRepository.getReadMangaNotInLibrary())
                .filter { only == null || it.id in only }
            mangaBackupCreator(entries, BackupOptions()).collect { manga ->
                manga.categories = manga.categories.mapNotNull { sharedOrders[it] }
                writer.writeEntry(manga)
                sourceIds += manga.source
            }
            writer.writeMetadata(
                Backup(
                    backupManga = emptyList(),
                    backupCategories = categories,
                    backupSources = sourcesBackupCreator(sourceIds),
                    backupExtensionStores = extensionStoresBackupCreator(),
                ),
            )
        }
        return compressed.readByteArray()
    }
}
