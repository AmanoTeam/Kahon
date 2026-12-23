package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.domain.extension.model.ExtensionStore
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.ChapterUpdate

/** Sync protocol v2 against a real server. Skipped unless SYNCYOMI_BIN points to one. */
class SyncV2ServerTest {

    private lateinit var server: TestServer

    @BeforeEach
    fun setUp() {
        assumeTrue(TestServer.binary != null, "SYNCYOMI_BIN is not set")
        server = TestServer.create()
    }

    private val seed = Backup(
        backupManga = listOf(
            BackupManga(
                source = SOURCE,
                url = URL,
                title = "Title",
                dateAdded = 1_700_000_000_000,
                categories = listOf(1),
                chapters = listOf(
                    BackupChapter(url = CHAPTER_URL, name = "Chapter 1", read = true, sourceOrder = 0),
                    BackupChapter(url = "/chapter/2", name = "Chapter 2", sourceOrder = 1),
                ),
            ),
        ),
        backupCategories = listOf(BackupCategory(name = "Reading", order = 1)),
    )

    private val store = ExtensionStore(
        indexUrl = "https://example.org/index.json",
        name = "Store",
        badgeLabel = "Store",
        signingKey = "key",
        contact = ExtensionStore.Contact(website = "https://example.org", discord = null),
        isLegacy = false,
        extensionListUrl = null,
        iconUrl = null,
    )

    private suspend fun SyncTestDevice.sync() = syncV2(server)

    private suspend fun seeded(name: String): SyncTestDevice {
        val device = SyncTestDevice(name)
        device.addCategory("Reading")
        device.addCategory("Done")
        device.restore(seed)
        return device
    }

    /** One device with a library, and an empty one that got it from the server. */
    private suspend fun pair(): Pair<SyncTestDevice, SyncTestDevice> {
        val a = seeded("a")
        val b = SyncTestDevice("b")
        a.sync()
        b.sync()
        return a to b
    }

    @Test
    fun `an empty device receives the library`() = runTest {
        val a = seeded("a")
        a.extensionStores += store
        val b = SyncTestDevice("b")

        a.sync()
        b.sync()

        b.entry().favorite shouldBe true
        b.chapter().read shouldBe true
        b.chapter("/chapter/2").read shouldBe false
        b.categoryNames() shouldBe listOf("Reading")
        b.allCategoryNames() shouldBe listOf("Reading", "Done")
        b.extensionStores shouldBe listOf(store)
    }

    @Test
    fun `two devices that already match stay as they were`() = runTest {
        val a = seeded("a")
        val b = seeded("b")

        a.sync()
        b.sync()
        a.sync()
        b.sync()

        listOf(a, b).forEach {
            it.chapter().read shouldBe true
            it.categoryNames() shouldBe listOf("Reading")
            it.allCategoryNames() shouldBe listOf("Reading", "Done")
        }
    }

    @Test
    fun `unreading carries over, whichever syncs first`() = runTest {
        val (a, b) = pair()
        a.setRead(false)

        b.sync()
        a.sync()
        b.sync()

        a.chapter().read shouldBe false
        b.chapter().read shouldBe false
    }

    @Test
    fun `changes to different chapters are both kept`() = runTest {
        val (a, b) = pair()
        a.setRead(false)
        b.setRead(true, url = "/chapter/2")

        a.sync()
        b.sync()
        a.sync()

        listOf(a, b).forEach {
            it.chapter().read shouldBe false
            it.chapter("/chapter/2").read shouldBe true
        }
    }

    @Test
    fun `removing from the library carries over, and adding again later wins`() = runTest {
        val (a, b) = pair()
        a.setFavorite(false)

        a.sync()
        b.sync()
        b.entry().favorite shouldBe false

        b.setFavorite(true)
        b.sync()
        a.sync()

        a.entry().favorite shouldBe true
        b.entry().favorite shouldBe true
    }

    @Test
    fun `moving between categories and leaving them all carry over`() = runTest {
        val (a, b) = pair()
        a.setCategories("Done")

        a.sync()
        b.sync()
        b.categoryNames() shouldBe listOf("Done")

        b.setCategories()
        b.sync()
        a.sync()

        a.categoryNames() shouldBe emptyList()
        b.categoryNames() shouldBe emptyList()
    }

    @Test
    fun `renaming a category carries over`() = runTest {
        val (a, b) = pair()
        a.renameCategory("Reading", "Current")

        a.sync()
        b.sync()
        a.sync()

        listOf(a, b).forEach {
            it.allCategoryNames() shouldBe listOf("Current", "Done")
            it.categoryNames() shouldBe listOf("Current")
        }
    }

    @Test
    fun `deleting a category carries over and stays deleted`() = runTest {
        val (a, b) = pair()
        a.deleteCategory("Reading")

        b.sync()
        a.sync()
        b.sync()
        a.sync()

        listOf(a, b).forEach {
            it.allCategoryNames() shouldBe listOf("Done")
            it.categoryNames() shouldBe emptyList()
        }
    }

    @Test
    fun `a category made again under a deleted name carries over`() = runTest {
        val (a, b) = pair()
        a.deleteCategory("Reading")
        a.sync()
        b.sync()

        a.addCategory("Reading")
        a.setCategories("Reading")
        a.sync()
        b.sync()
        a.sync()

        listOf(a, b).forEach {
            it.allCategoryNames().sorted() shouldBe listOf("Done", "Reading")
            it.categoryNames() shouldBe listOf("Reading")
        }
    }

    @Test
    fun `categories made in the same position keep their own titles`() = runTest {
        val (a, b) = pair()
        a.addCategory("Alpha")
        a.setCategories("Alpha")
        b.addCategory("Beta")
        val second = seed.copy(
            backupManga = listOf(BackupManga(source = SOURCE, url = "/title/2", title = "Second", dateAdded = 1)),
            backupCategories = emptyList(),
        )
        b.restore(second)
        b.setCategories("Beta", url = "/title/2")

        a.sync()
        b.sync()
        a.sync()

        listOf(a, b).forEach {
            it.categoryNames() shouldBe listOf("Alpha")
            it.categoryNames("/title/2") shouldBe listOf("Beta")
            it.allCategoryNames().sorted() shouldBe listOf("Alpha", "Beta", "Done", "Reading")
        }
    }

    @Test
    fun `syncing again with nothing new changes nothing`() = runTest {
        val (a, b) = pair()

        repeat(3) {
            a.sync()
            b.sync()
        }

        listOf(a, b).forEach {
            it.allCategoryNames() shouldBe listOf("Reading", "Done")
            it.categoryNames() shouldBe listOf("Reading")
            it.chapter().read shouldBe true
        }
    }

    private val secondTitle = seed.copy(
        backupManga = listOf(
            BackupManga(source = SOURCE, url = "/title/2", title = "Second", dateAdded = 1, favorite = true),
        ),
        backupCategories = emptyList(),
    )

    @Test
    fun `only what changed is sent`() = runTest {
        val a = seeded("a")
        a.restore(secondTitle)
        a.sync()
        a.lastSent.sorted() shouldBe listOf(URL, "/title/2")
        a.sync()

        a.setRead(true, url = "/chapter/2")
        a.sync()
        a.lastSent shouldBe listOf(URL)

        a.sync()
        a.lastSent shouldBe emptyList()

        a.syncV2(server, everything = true)
        a.lastSent.sorted() shouldBe listOf(URL, "/title/2")
    }

    @Test
    fun `a change made while a sync is running goes with the next one`() = runTest {
        val (a, b) = pair()
        a.setRead(false)
        a.duringSync = { a.setRead(true, url = "/chapter/2") }

        a.sync()
        a.sync()
        b.sync()

        a.lastSent shouldBe listOf(URL)
        b.chapter().read shouldBe false
        b.chapter("/chapter/2").read shouldBe true
    }

    @Test
    fun `received changes don't keep asking for more syncs`() = runTest {
        val (a, b) = pair()
        a.setRead(false)
        a.setCategories("Done")
        a.addCategory("New")
        a.sync()
        b.sync()
        // What was just restored counts as a change, and goes back once
        b.sync()
        val total = b.syncState.changeTotal().first()

        repeat(3) {
            b.sync()
            a.sync()
        }

        b.syncState.changeTotal().first() shouldBe total
        b.syncState.getUnsentChanges() shouldBe emptyMap()
        b.lastSent shouldBe emptyList()
    }

    @Test
    fun `marking and categorizing ask for a sync, turning a page does not`() = runTest {
        val (a, _) = pair()
        a.sync()
        suspend fun total() = a.syncState.changeTotal().first()
        var before = total()

        val chapter = a.chapter()
        a.chapters.update(ChapterUpdate(chapter.id) { lastPageRead = 3 })
        total() shouldBe before
        a.syncState.getUnsentChanges().keys shouldBe setOf(chapter.mangaId)

        listOf<suspend () -> Unit>(
            { a.setRead(false) },
            { a.setFavorite(false) },
            { a.setCategories("Done") },
            { a.addCategory("New") },
            { a.renameCategory("New", "Newer") },
            { a.deleteCategory("Newer") },
        ).forEach { change ->
            change()
            total() shouldBeGreaterThan before
            before = total()
        }
    }

    // What starts a sync is a flow, which only hears of the tables SQLDelight knows a query writes to
    @Test
    fun `a change is announced to whoever is watching`() = runTest {
        val a = seeded("a")
        val chapter = a.chapter("/chapter/2")
        withContext(Dispatchers.Default) {
            val seen = Channel<Long>(Channel.UNLIMITED)
            val watching = launch { a.syncState.changeTotal().collect { seen.send(it) } }
            val before = withTimeout(5_000) { seen.receive() }

            a.chapters.update(ChapterUpdate(chapter.id) { read = true })

            withTimeout(5_000) { while (seen.receive() <= before) Unit }
            watching.cancel()
        }
    }
}

