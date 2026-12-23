package eu.kanade.tachiyomi.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.synchronous
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.domain.backup.model.RestoreMerge

/**
 * Two devices with real databases, syncing the way SyncWorker does: restore what the server holds, then push.
 */
class SyncMergeTest {

    private var server: ByteArray? = null

    private suspend fun SyncTestDevice.sync() {
        server?.let { restore(ProtoBuf.decodeFromByteArray(Backup.serializer(), it), RestoreMerge.NEWEST_CHANGE) }
        server = ProtoBuf.encodeToByteArray(Backup.serializer(), backup())
    }

    /** Two devices holding the same library entry, never changed on either. */
    private suspend fun pair(read: Boolean = false): Pair<SyncTestDevice, SyncTestDevice> {
        val seed = Backup(
            backupManga = listOf(
                BackupManga(
                    source = SOURCE,
                    url = URL,
                    title = "Title",
                    dateAdded = 1_700_000_000_000,
                    categories = listOf(1),
                    chapters = listOf(BackupChapter(url = "/chapter/1", name = "Chapter 1", read = read)),
                ),
            ),
            backupCategories = listOf(BackupCategory(name = "Reading", order = 1)),
        )
        val devices = SyncTestDevice() to SyncTestDevice()
        devices.toList().forEach { device ->
            device.addCategory("Reading")
            device.addCategory("Done")
            device.restore(seed)
        }
        return devices
    }

    @Test
    fun `unreading carries over`() = runTest {
        val (a, b) = pair(read = true)
        a.setRead(false, at = 1000)

        a.sync()
        b.sync()
        a.sync()

        a.chapter().read shouldBe false
        b.chapter().read shouldBe false
    }

    @Test
    fun `unreading survives syncing after the other device`() = runTest {
        val (a, b) = pair(read = true)
        a.setRead(false, at = 1000)

        b.sync()
        a.sync()
        b.sync()

        a.chapter().read shouldBe false
        b.chapter().read shouldBe false
    }

    @Test
    fun `the newest reading change wins`() = runTest {
        val (a, b) = pair(read = true)
        a.setRead(false, at = 1000)
        a.setRead(true, at = 1500)
        b.setRead(false, at = 2000)

        a.sync()
        b.sync()
        a.sync()

        a.chapter().read shouldBe false
        b.chapter().read shouldBe false
    }

    @Test
    fun `removing from the library carries over, and adding again later wins`() = runTest {
        val (a, b) = pair()
        a.setFavorite(false, at = 1000)

        a.sync()
        b.sync()
        b.entry().favorite shouldBe false

        b.setFavorite(true, at = 2000)
        b.sync()
        a.sync()

        a.entry().favorite shouldBe true
        b.entry().favorite shouldBe true
    }

    @Test
    fun `moving between categories carries over`() = runTest {
        val (a, b) = pair()
        a.setCategories("Done", at = 1000)

        a.sync()
        b.sync()
        a.sync()

        a.categoryNames() shouldBe listOf("Done")
        b.categoryNames() shouldBe listOf("Done")
    }

    @Test
    fun `a category change survives syncing after the other device`() = runTest {
        val (a, b) = pair()
        a.setCategories("Done", at = 1000)

        b.sync()
        a.sync()
        b.sync()

        a.categoryNames() shouldBe listOf("Done")
        b.categoryNames() shouldBe listOf("Done")
    }

    @Test
    fun `leaving every category carries over`() = runTest {
        val (a, b) = pair()
        a.setCategories(at = 1000)

        b.sync()
        a.sync()
        b.sync()

        a.categoryNames() shouldBe emptyList()
        b.categoryNames() shouldBe emptyList()
    }

    @Test
    fun `a first sync of unstamped devices keeps everything read`() = runTest {
        val (_, b) = pair(read = true)
        val (a, _) = pair(read = false)

        a.sync()
        b.sync()
        a.sync()

        a.chapter().read shouldBe true
        b.chapter().read shouldBe true
    }

    @Test
    fun `restoring a backup by hand only adds progress`() = runTest {
        val (a, _) = pair(read = false)
        val old = a.backup()
        a.setRead(true, at = 1000)

        a.restore(old)

        a.chapter().read shouldBe true
    }

    @Test
    fun `updating an existing library adds change tracking`() = runTest {
        val (a, _) = pair(read = true)
        // Take the database back to how it was before the tracking
        listOf(
            "manga_library_modified",
            "manga_category_added",
            "manga_category_removed",
            "chapter_progress_modified",
            "manga_sync_version",
            "manga_category_added_version",
            "manga_category_removed_version",
            "chapter_sync_version",
            "category_sync_inserted",
            "category_sync_updated",
            "category_sync_deleted",
            "sync_chapter_marked",
            "sync_chapter_page",
            "sync_history_added",
            "sync_history_updated",
            "sync_manga_updated",
            "sync_manga_category_added",
            "sync_manga_category_removed",
            "sync_track_added",
            "sync_track_updated",
            "sync_track_removed",
            "sync_scanlator_excluded",
            "sync_scanlator_included",
            "sync_category_added",
            "sync_category_changed",
            "sync_category_removed",
        ).forEach { a.driver.execute(null, "DROP TRIGGER $it", 0) }
        listOf("category_deletion", "sync_change", "sync_event")
            .forEach { a.driver.execute(null, "DROP TABLE $it", 0) }
        listOf(
            "manga" to "state_library_modified_at",
            "manga" to "state_sync_version",
            "chapter" to "state_progress_modified_at",
            "chapter" to "state_sync_version",
            "category" to "state_sync_uid",
            "category" to "state_sync_version",
            "category" to "state_sync_modified_at",
        ).forEach { (table, column) -> a.driver.execute(null, "ALTER TABLE $table DROP COLUMN $column", 0) }

        Database.Schema.synchronous().migrate(a.driver, Database.Schema.version - 3, Database.Schema.version)

        // What was already there outranks an untouched copy, and every category has an ID
        a.backup().backupManga.single().version shouldBe 1
        a.backup().backupManga.single().chapters.single().version shouldBe 1
        a.database.categoryQueries.getSyncCategories().awaitAsList().forEach {
            it.state_sync_uid shouldNotBe 0L
        }
        // Each of these fails unless the change gets recorded
        a.setRead(false, at = 1000)
        a.setFavorite(false, at = 1000)
        a.setCategories(at = 1000)
        a.chapter().read shouldBe false
    }
}
