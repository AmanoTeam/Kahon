package tachiyomi.domain.backup.repository

import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.backup.model.SyncCategory
import tachiyomi.domain.backup.model.SyncStamp

/**
 * What sync needs to know about changes the user made. Records that never changed are left out.
 */
interface SyncStateRepository {

    /** Library membership, categories and per-entry settings, by manga ID. */
    suspend fun getLibraryStamps(mangaIds: List<Long>): Map<Long, SyncStamp>

    /** Reading progress, by manga ID and then chapter URL. */
    suspend fun getProgressStamps(mangaIds: List<Long>): Map<Long, Map<String, SyncStamp>>

    suspend fun getCategories(): List<SyncCategory>

    /** UIDs of categories deleted here that the server hasn't been told about. */
    suspend fun getPendingCategoryDeletions(): List<Long>

    suspend fun markCategoryDeletionsSent(uids: List<Long>)

    /**
     * Makes the local categories match [serverCategories], which is the complete list. A category missing from it is
     * deleted only if its UID is in [uploaded]; one made since the upload is not the server's to remove.
     */
    suspend fun applyCategories(serverCategories: List<SyncCategory>, uploaded: Set<Long>)

    /** Titles changed since they were last sent, each with the revision it is at. */
    suspend fun getUnsentChanges(): Map<Long, Long>

    /** Forgets [changes], except for titles that have changed again since. */
    suspend fun clearSentChanges(changes: Map<Long, Long>)

    /** Goes up with every change worth syncing for straight away. */
    fun changeTotal(): Flow<Long>
}
