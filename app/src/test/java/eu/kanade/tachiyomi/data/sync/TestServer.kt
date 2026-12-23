package eu.kanade.tachiyomi.data.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import kotlin.io.path.createTempDirectory

/**
 * A real SyncYomi server, started from the binary that SYNCYOMI_BIN points to, with a library of its own.
 */
class TestServer private constructor(val url: String, val apiKey: String) {

    companion object {
        val binary: String? = System.getenv("SYNCYOMI_BIN")?.takeIf { File(it).isFile }

        private val client = OkHttpClient()
        private var keys = 0

        private val running: Pair<String, String> by lazy { start() }

        /** A new API key, which the server treats as a separate, empty library. */
        fun create(): TestServer {
            val (url, cookie) = running
            val body = post("$url/api/keys", """{"name":"test ${keys++}","scopes":[]}""", cookie).second
            return TestServer(url, Json.parseToJsonElement(body).jsonObject.getValue("key").jsonPrimitive.content)
        }

        private fun start(): Pair<String, String> {
            val directory = createTempDirectory("syncyomi").toFile()
            val port = ServerSocket(0).use { it.localPort }
            File(directory, "config.toml").writeText(
                """
                host = "127.0.0.1"
                port = $port
                logLevel = "ERROR"
                checkForUpdates = false
                sessionSecret = "integration-test-session-secret-0000000000"
                """.trimIndent(),
            )
            val process = ProcessBuilder(binary!!, "--config=${directory.absolutePath}")
                .redirectErrorStream(true)
                .redirectOutput(File(directory, "server.log"))
                .start()
            Runtime.getRuntime().addShutdownHook(Thread { process.destroyForcibly() })

            val url = "http://127.0.0.1:$port"
            waitFor("$url/api/auth/onboard")
            val user = """{"username":"test","password":"integration-test-password"}"""
            post("$url/api/auth/onboard", user)
            val cookie = post("$url/api/auth/login", user).first
            return url to cookie
        }

        private fun waitFor(url: String) {
            repeat(100) {
                try {
                    client.newCall(Request.Builder().url(url).build()).execute().close()
                    return
                } catch (_: IOException) {
                    Thread.sleep(100)
                }
            }
            error("The server didn't start")
        }

        /** @return the session cookie and the body. */
        private fun post(url: String, json: String, cookie: String = ""): Pair<String, String> {
            val request = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .post(json.toRequestBody("application/json".toMediaType()))
                .build()
            return client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "$url answered ${response.code}" }
                response.header("Set-Cookie").orEmpty().substringBefore(';') to response.body.string()
            }
        }
    }
}
