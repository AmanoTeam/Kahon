package tachiyomi.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import tachiyomi.data.Database
import tachiyomi.data.subscribeToOne
import tachiyomi.domain.backup.model.SyncCategory
import tachiyomi.domain.backup.model.SyncStamp
import tachiyomi.domain.backup.repository.SyncStateRepository

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class SyncStateRepositoryImpl(
    private val database: Database,
) : SyncStateRepository {

    override suspend fun getLibraryStamps(mangaIds: List<Long>): Map<Long, SyncStamp> {
        return database.mangaQueries.getSyncStateByIds(mangaIds)
            .awaitAsList()
            .associate { it.id to SyncStamp(it.state_sync_version, it.state_library_modified_at) }
    }

    override suspend fun getProgressStamps(mangaIds: List<Long>): Map<Long, Map<String, SyncStamp>> {
        return database.chapterQueries.getSyncStateByMangaIds(mangaIds)
            .awaitAsList()
            .groupBy { it.manga_id }
            .mapValues { (_, rows) ->
                rows.associate { it.remote_url to SyncStamp(it.state_sync_version, it.state_progress_modified_at) }
            }
    }

    override suspend fun getCategories(): List<SyncCategory> {
        return database.categoryQueries.getSyncCategories()
            .awaitAsList()
            .map {
                SyncCategory(
                    id = it.id,
                    name = it.name,
                    order = it.order,
                    flags = it.flags,
                    uid = it.state_sync_uid,
                    stamp = SyncStamp(it.state_sync_version, it.state_sync_modified_at),
                )
            }
    }

    override suspend fun getPendingCategoryDeletions(): List<Long> {
        return database.categoryQueries.getPendingDeletions().awaitAsList()
    }

    override suspend fun markCategoryDeletionsSent(uids: List<Long>) {
        if (uids.isEmpty()) return
        database.categoryQueries.markDeletionsSent(uids)
    }

    override suspend fun applyCategories(serverCategories: List<SyncCategory>, uploaded: Set<Long>) {
        database.transaction {
            val local = getCategories()
            // Deleted here while the sync was running; the next one tells the server
            val deletedHere = getPendingCategoryDeletions().toSet()
            val server = serverCategories.filterNot { it.uid in deletedHere }.sortedBy { it.order }

            // UIDs first, so that a name can't take a category that another one owns
            val matches = mutableMapOf<SyncCategory, SyncCategory>()
            val claimed = mutableSetOf<Long>()
            fun match(remote: SyncCategory, predicate: (SyncCategory) -> Boolean) {
                if (remote in matches) return
                val found = local.firstOrNull { it.id !in claimed && predicate(it) } ?: return
                matches[remote] = found
                claimed += found.id
            }
            server.forEach { remote -> match(remote) { remote.uid != 0L && it.uid == remote.uid } }
            server.forEach { remote -> match(remote) { it.name == remote.name } }

            val (removed, added) = local.filterNot { it.id in claimed }.partition { it.uid in uploaded }
            removed.forEach { database.categoryQueries.delete(it.id) }
            // The server is where these deletions came from
            markCategoryDeletionsSent(removed.map { it.uid })

            val ids = server.map { remote ->
                matches[remote]?.id
                    ?: database.categoryQueries.insertReturningId(remote.name, remote.flags).awaitAsOne()
            }

            // Positions are unique, so move everything out of the way before numbering it again
            val order = ids + added.map { it.id }
            order.forEachIndexed { index, id -> database.categoryQueries.updateOrder(-1000L - index, id) }
            order.forEachIndexed { index, id -> database.categoryQueries.updateOrder(index.toLong(), id) }

            server.forEachIndexed { index, remote ->
                val id = ids[index]
                val mine = matches[remote]
                // Renamed here while the sync was running
                val keepMine = mine != null && mine.stamp > remote.stamp
                val winner = if (keepMine) mine else remote
                database.categoryQueries.updateName(winner.name, id)
                database.categoryQueries.updateFlags(winner.flags, id)
                setState(id, remote.uid.takeIf { it != 0L } ?: mine?.uid ?: 0L, winner.stamp)
            }
            // Renumbering above counted as a change, which it wasn't
            added.forEach { setState(it.id, it.uid, it.stamp) }
        }
    }

    override suspend fun getUnsentChanges(): Map<Long, Long> {
        return database.sync_changeQueries.getChanges()
            .awaitAsList()
            .associate { it.manga_id to it.revision }
    }

    override suspend fun clearSentChanges(changes: Map<Long, Long>) {
        database.transaction {
            changes.forEach { (mangaId, revision) -> database.sync_changeQueries.clearChange(mangaId, revision) }
        }
    }

    override fun changeTotal(): Flow<Long> {
        return database.sync_changeQueries.getEventTotal().subscribeToOne()
    }

    private suspend fun setState(id: Long, uid: Long, stamp: SyncStamp) {
        // A category the server has no UID for keeps the one it was given when it was made
        val keptUid = uid.takeIf { it != 0L }
            ?: database.categoryQueries.getSyncCategories().awaitAsList().first { it.id == id }.state_sync_uid
        database.categoryQueries.setSyncState(keptUid, stamp.version, stamp.modifiedAt, id)
    }
}
