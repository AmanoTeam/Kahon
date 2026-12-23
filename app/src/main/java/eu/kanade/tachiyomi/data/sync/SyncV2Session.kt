package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.data.backup.BackupReader
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import tachiyomi.domain.backup.model.SyncCategory
import tachiyomi.domain.backup.model.SyncStamp
import tachiyomi.domain.backup.repository.SyncStateRepository

/** Where this device has got to in the server's history. */
data class SyncPosition(val cursor: Long = 0, val fullRequested: Boolean = false)

/**
 * One v2 sync: send what changed on this device, then apply what the server says it is missing.
 */
class SyncV2Session(
    private val client: SyncV2Client,
    private val syncStateRepository: SyncStateRepository,
    private val parser: ProtoBuf,
    /** Builds the upload from the given titles, or from the whole library for null. */
    private val createUpload: suspend (Set<Long>?) -> ByteArray,
    /** Restores the entries of an uncompressed backup, throwing if it couldn't restore them all. */
    private val restore: suspend (ByteArray) -> Unit,
) {

    /**
     * @param everything send the whole library, not only what was marked as changed. It catches what isn't
     * marked, such as chapters fetched since.
     * @return the position to continue from. Only keep it if this returns, so that a failed sync is repeated.
     */
    suspend fun sync(position: SyncPosition, everything: Boolean = false): SyncPosition {
        client.checkSupported()

        // The first sync, and one the server asks for, compare the whole library
        val full = position.cursor == 0L || position.fullRequested
        val changes = syncStateRepository.getUnsentChanges()
        val deletedCategories = syncStateRepository.getPendingCategoryDeletions()
        // Read before building the upload, so that each of these is certainly in it
        val uploadedCategories = syncStateRepository.getCategories().mapTo(mutableSetOf()) { it.uid }
        val answer = client.merge(
            upload = createUpload(if (everything || full) null else changes.keys),
            cursor = position.cursor,
            full = full,
            deletedCategories = deletedCategories,
        )
        syncStateRepository.markCategoryDeletionsSent(deletedCategories)

        if (answer.changed) {
            val categories = BackupReader(Buffer().write(answer.body), parser).readMetadata().backupCategories
            syncStateRepository.applyCategories(categories.map { it.toSyncCategory() }, uploadedCategories)
            if (answer.body.isNotEmpty()) restore(answer.body)
        }
        syncStateRepository.clearSentChanges(changes)
        return SyncPosition(answer.cursor, answer.fullRequested)
    }

    private fun BackupCategory.toSyncCategory() =
        SyncCategory(
            id = 0,
            name = name,
            order = order,
            flags = flags,
            uid = uid,
            stamp = SyncStamp(version, lastModifiedAt),
        )
}
