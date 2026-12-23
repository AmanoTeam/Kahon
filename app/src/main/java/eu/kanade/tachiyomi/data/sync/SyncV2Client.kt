package eu.kanade.tachiyomi.data.sync

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** The server is too old for protocol v2. */
class SyncV2UnsupportedException : IOException("The server has no sync v2")

/** How this device appears in the server's web UI. [id] has to stay the same between syncs. */
class SyncDevice(val id: String, val name: String, val appVersion: String)

/**
 * SyncYomi protocol v2, where the server does the merging.
 *
 * https://github.com/SyncYomi/SyncYomi/blob/v1.9.1/docs/sync-protocol-v2.md
 */
class SyncV2Client(
    private val client: OkHttpClient,
    private val host: String,
    private val apiKey: String,
    private val device: SyncDevice,
) {

    class Answer(
        /** An uncompressed backup holding what this device is missing. */
        val body: ByteArray,
        val cursor: Long,
        val changed: Boolean,
        val fullRequested: Boolean,
    )

    fun checkSupported() {
        client.newCall(request("capabilities").build()).execute().use { response ->
            if (response.code == HTTP_NOT_FOUND) throw SyncV2UnsupportedException()
            if (!response.isSuccessful) throw IOException("Server check failed with HTTP ${response.code}")
        }
    }

    /**
     * @param upload a gzipped backup of this device's library.
     * @param cursor from the previous answer, 0 on the first sync.
     */
    fun merge(upload: ByteArray, cursor: Long, full: Boolean, deletedCategories: List<Long>): Answer {
        val request = request("merge")
            .header("X-Sync-Cursor", cursor.toString())
            .header("X-Sync-Full", full.toString())
            .header("X-Sync-Known-Fields", KNOWN_FIELDS)
            .header("Content-Encoding", "gzip")
            .apply {
                if (deletedCategories.isNotEmpty()) {
                    header("X-Sync-Deleted-Categories", deletedCategories.joinToString(","))
                }
            }
            .post(upload.toRequestBody("application/octet-stream".toMediaType()))
            .build()

        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Sync failed with HTTP ${response.code}")
            Answer(
                body = response.body.bytes(),
                cursor = response.header("X-Sync-Cursor")?.toLongOrNull()
                    ?: throw IOException("Server sent no cursor"),
                changed = response.header("X-Sync-Changed") != "false",
                fullRequested = response.header("X-Sync-Full-Requested") == "true",
            )
        }
    }

    private fun request(endpoint: String): Request.Builder {
        return Request.Builder()
            .url("$host/api/sync/v2/$endpoint")
            .header("X-API-Token", apiKey)
            .header("X-Device-ID", device.id)
            // Header values have to be plain ASCII
            .header("X-Device-Name", device.name.filter { it in ' '..'~' })
            .header("X-App-Name", "Kahon")
            .header("X-App-Version", device.appVersion.filter { it in ' '..'~' })
    }

    private companion object {
        const val HTTP_NOT_FOUND = 404

        // The manga fields this app reads and writes. Listing 17 is what lets an entry leave every category.
        const val KNOWN_FIELDS = "manga=1-9,13,14,16-18,100,101,103-127"
    }
}
