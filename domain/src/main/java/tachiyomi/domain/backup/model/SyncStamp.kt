package tachiyomi.domain.backup.model

/**
 * How far a record has moved on: its version, then when it was last changed, in seconds. 0 means never.
 */
data class SyncStamp(val version: Long = 0, val modifiedAt: Long = 0) : Comparable<SyncStamp> {
    override fun compareTo(other: SyncStamp): Int =
        compareValuesBy(this, other, SyncStamp::version, SyncStamp::modifiedAt)
}

/** How a restore treats a record both sides hold. */
enum class RestoreMerge {
    /** Only ever adds progress, as restoring a backup by hand does. */
    ADD,

    /** Sync protocol v1: whichever side changed it last wins. */
    NEWEST_CHANGE,

    /** Sync protocol v2: the higher version wins, as on the server. */
    HIGHEST_VERSION,
}
