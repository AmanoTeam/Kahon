package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.restore.BackupRestorer
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.buffer
import okio.gzip
import okio.source
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.backup.model.RestoreMerge
import tachiyomi.domain.backup.repository.SyncStateRepository
import tachiyomi.domain.sync.SyncPreferences
import tachiyomi.i18n.MR
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Syncs the library with a SyncYomi server.
 *
 * With protocol v2 this device sends what changed and the server merges it, see [SyncV2Session]. Legacy v1 pulls
 * the shared copy, merges it with the backup restorer, then pushes the whole result back.
 */
class SyncWorker(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    @Inject private lateinit var backupCreatorFactory: BackupCreator.Factory

    @Inject private lateinit var backupRestorerFactory: BackupRestorer.Factory

    @Inject private lateinit var notifier: BackupNotifier

    @Inject private lateinit var syncPreferences: SyncPreferences

    @Inject private lateinit var syncStateRepository: SyncStateRepository

    @Inject private lateinit var syncUploadCreator: SyncUploadCreator

    @Inject private lateinit var parser: ProtoBuf

    private val client = OkHttpClient.Builder()
        .readTimeout(2, TimeUnit.MINUTES)
        .writeTimeout(2, TimeUnit.MINUTES)
        .build()

    override suspend fun doWork(): Result {
        graph.inject(this)

        val automatic = inputData.getBoolean(KEY_AUTOMATIC, false)
        if (automatic && !wantsAutomaticSync()) return Result.success()
        notifier.silentRestore = automatic

        return try {
            // Opening the app, leaving it, the timer and the button can all ask at once
            running.withLock { withContext(Dispatchers.IO) { sync() } }
            report(context.stringResource(MR.strings.sync_succeeded), automatic)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Sync failed" }
            val reason = if (e is SyncV2UnsupportedException) {
                context.stringResource(MR.strings.sync_no_v2)
            } else {
                e.message.orEmpty()
            }
            report(context.stringResource(MR.strings.sync_failed, reason), automatic)
            // A failed job would take the ones queued behind it down too
            if (automatic) Result.success() else Result.failure()
        }
    }

    private fun wantsAutomaticSync(): Boolean {
        return syncPreferences.autoSync.get() &&
            syncPreferences.serverUrl.get().isNotBlank() &&
            syncPreferences.apiKey.get().isNotBlank()
    }

    private suspend fun sync() {
        val address = syncPreferences.serverUrl.get().trim().trimEnd('/')
        // A bare address is a server on the local network
        val host = if (address.isEmpty() || "://" in address) address else "http://$address"
        val apiKey = syncPreferences.apiKey.get().trim()
        check(host.isNotEmpty() && apiKey.isNotEmpty()) { context.stringResource(MR.strings.sync_not_configured) }

        if (!syncPreferences.legacySync.get()) return syncV2(host, apiKey)

        val url = "$host/api/sync/content"

        repeat(MAX_ATTEMPTS) {
            val etag = pullAndMerge(url, apiKey)
            if (push(url, apiKey, etag)) return
        }
        error(context.stringResource(MR.strings.sync_conflict))
    }

    private suspend fun syncV2(host: String, apiKey: String) {
        val deviceId = syncPreferences.deviceId.get().ifEmpty {
            UUID.randomUUID().toString().also { syncPreferences.deviceId.set(it) }
        }
        val device = SyncDevice(deviceId, Build.MODEL, BuildConfig.VERSION_NAME)
        val session = SyncV2Session(
            client = SyncV2Client(client, host, apiKey, device),
            syncStateRepository = syncStateRepository,
            parser = parser,
            createUpload = { only -> syncUploadCreator(only) },
            restore = { body ->
                val file = File(context.cacheDir, "sync_remote.tachibk")
                file.writeBytes(body)
                val failed = backupRestorerFactory.create(notifier = notifier, isSync = true)
                    .restore(Uri.fromFile(file), RESTORE_OPTIONS, RestoreMerge.HIGHEST_VERSION)
                check(failed == 0) {
                    context.pluralStringResource(MR.plurals.sync_restore_failed, failed, failed)
                }
            },
        )

        // The server's history means nothing to another server or API key
        val owner = "$host\n$apiKey".hashCode().toString()
        val saved = syncPreferences.positionV2.get().split(' ')
        val position = if (saved.size == 3 && saved[0] == owner) {
            SyncPosition(saved[1].toLong(), saved[2].toBoolean())
        } else {
            SyncPosition()
        }
        val next = session.sync(position, everything = !inputData.getBoolean(KEY_SELECTIVE, false))
        syncPreferences.positionV2.set("$owner ${next.cursor} ${next.fullRequested}")
    }

    /**
     * Returns the ETag of the copy that was merged, or null if the server has none yet.
     */
    private suspend fun pullAndMerge(url: String, apiKey: String): String? {
        val request = Request.Builder().url(url).header(TOKEN_HEADER, apiKey).build()

        client.newCall(request).execute().use { response ->
            if (response.code == HTTP_NOT_FOUND) return null
            if (!response.isSuccessful) throw IOException("Download failed with HTTP ${response.code}")

            val etag = response.header("ETag") ?: throw IOException("Server sent no ETag")
            val file = File(context.cacheDir, "sync_remote.tachibk")
            file.outputStream().use { response.body.byteStream().copyTo(it) }

            backupRestorerFactory.create(notifier = notifier, isSync = true)
                .restore(Uri.fromFile(file), RESTORE_OPTIONS)
            return etag
        }
    }

    /**
     * Returns false if the server's copy changed since [etag], so it has to be merged again.
     */
    private suspend fun push(url: String, apiKey: String, etag: String?): Boolean {
        val file = File(context.cacheDir, "sync_local.tachibk").apply { createNewFile() }
        val _ = backupCreatorFactory.create(isAutoBackup = false).backup(Uri.fromFile(file), BACKUP_OPTIONS)

        // The server takes the protobuf uncompressed, unlike a backup file
        val bytes = file.source().gzip().buffer().use { it.readByteArray() }

        val request = Request.Builder()
            .url(url)
            .header(TOKEN_HEADER, apiKey)
            .apply { if (etag != null) header("If-Match", etag) }
            .put(bytes.toRequestBody("application/octet-stream".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            if (response.code == HTTP_PRECONDITION_FAILED) return false
            if (!response.isSuccessful) throw IOException("Upload failed with HTTP ${response.code}")
            return true
        }
    }

    private suspend fun report(message: String, automatic: Boolean) {
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        syncPreferences.lastResult.set("$message ($time)")
        if (!automatic) withContext(Dispatchers.Main) { context.toast(message) }
    }

    companion object {
        private val running = Mutex()

        fun start(workManager: WorkManager) {
            workManager.enqueueUniqueWork(
                TAG,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>().addTag(TAG).build(),
            )
        }

        /** To send something that was just marked, favorited or recategorized. */
        fun onLibraryChanged(workManager: WorkManager) =
            startAutomatic(workManager, ExistingWorkPolicy.APPEND_OR_REPLACE)

        /** To pick up what other devices did since. */
        fun onAppOpened(workManager: WorkManager) = startAutomatic(workManager, ExistingWorkPolicy.KEEP)

        /** To send what was just done here, so a sync that's already under way isn't enough. */
        fun onAppLeft(workManager: WorkManager) = startAutomatic(workManager, ExistingWorkPolicy.APPEND_OR_REPLACE)

        private fun startAutomatic(workManager: WorkManager, policy: ExistingWorkPolicy) {
            workManager.enqueueUniqueWork(
                TAG_AUTOMATIC,
                policy,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .addTag(TAG)
                    .setInputData(workDataOf(KEY_AUTOMATIC to true, KEY_SELECTIVE to true))
                    .setConstraints(CONNECTED)
                    .build(),
            )
        }

        /**
         * The background sync, for changes that couldn't be sent when the app was left.
         *
         * @param minutes how often, or 0 to stop.
         */
        fun schedule(workManager: WorkManager, minutes: Int) {
            if (minutes == 0) {
                workManager.cancelUniqueWork(TAG_PERIODIC)
                return
            }
            workManager.enqueueUniquePeriodicWork(
                TAG_PERIODIC,
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<SyncWorker>(minutes.toLong(), TimeUnit.MINUTES)
                    .addTag(TAG)
                    .setInputData(workDataOf(KEY_AUTOMATIC to true))
                    .setConstraints(CONNECTED)
                    .build(),
            )
        }
    }
}

private const val TAG = "LibrarySync"
private const val TAG_AUTOMATIC = "LibrarySyncAutomatic"
private const val TAG_PERIODIC = "LibrarySyncPeriodic"
private const val KEY_AUTOMATIC = "automatic"
private const val KEY_SELECTIVE = "selective"
private val CONNECTED = Constraints(requiredNetworkType = NetworkType.CONNECTED)
private const val TOKEN_HEADER = "X-API-Token"
private const val MAX_ATTEMPTS = 3
private const val HTTP_NOT_FOUND = 404
private const val HTTP_PRECONDITION_FAILED = 412

// App and source settings stay per device
private val BACKUP_OPTIONS = BackupOptions(
    appSettings = false,
    sourceSettings = false,
    savedSearches = false,
    privateSettings = false,
)

private val RESTORE_OPTIONS = RestoreOptions(
    appSettings = false,
    sourceSettings = false,
    savedSearches = false,
)
