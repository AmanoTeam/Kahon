package eu.kanade.tachiyomi.network

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.system.WebViewUtil
import mihon.core.metro.IsDebugBuild
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.net.InetAddress
import java.net.ServerSocket

const val KAD_PROXY_HOST = "127.0.0.1"

object KadProxy {
    val port: Int by lazy {
        ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }
    }
}

@Inject
@SingleIn(AppScope::class)
class NetworkPreferences(
    preferenceStore: PreferenceStore,
    @IsDebugBuild isDebugBuild: Boolean,
) {

    val redactSensitiveHeaders: Preference<Boolean> = preferenceStore.getBoolean(
        "redact_sensitive_headers",
        true,
    )

    val verboseLogging: Preference<Boolean> = preferenceStore.getBoolean(
        "verbose_logging",
        isDebugBuild,
    )

    val dohProvider: Preference<Int> = preferenceStore.getInt("doh_provider", -1)

    val fingerprintSpoofer: Preference<Boolean> = preferenceStore.getBoolean(
        "fingerprint_spoofer",
        WebViewUtil.supportsFingerprintSpoofer(),
    )

    val defaultUserAgent: Preference<String> = preferenceStore.getString(
        "default_user_agent",
        WebViewUtil.getDefaultUserAgent(),
    )
}
