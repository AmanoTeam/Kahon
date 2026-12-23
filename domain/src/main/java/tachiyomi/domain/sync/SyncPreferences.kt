package tachiyomi.domain.sync

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

@Inject
@SingleIn(AppScope::class)
class SyncPreferences(
    preferenceStore: PreferenceStore,
) {

    val serverUrl: Preference<String> = preferenceStore.getString("sync_server_url", "")

    val apiKey: Preference<String> = preferenceStore.getString(Preference.privateKey("sync_api_key"), "")

    val lastResult: Preference<String> = preferenceStore.getString(Preference.appStateKey("sync_last_result"), "")

    /** Sync without being asked. Does nothing until the server is set up. */
    val autoSync: Preference<Boolean> = preferenceStore.getBoolean("sync_automatically", true)

    /** Minutes between automatic syncs in the background, 0 for none. */
    val syncInterval: Preference<Int> = preferenceStore.getInt("sync_interval_minutes", 60)

    /** Protocol v1, where this device does the merging. Only for servers that don't have v2. */
    val legacySync: Preference<Boolean> = preferenceStore.getBoolean("sync_legacy", false)

    /** How a v2 server tells this device from the others. */
    val deviceId: Preference<String> = preferenceStore.getString(Preference.appStateKey("sync_device_id"), "")

    val positionV2: Preference<String> = preferenceStore.getString(Preference.appStateKey("sync_position_v2"), "")
}
