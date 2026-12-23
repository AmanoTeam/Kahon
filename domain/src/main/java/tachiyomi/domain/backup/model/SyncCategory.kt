package tachiyomi.domain.backup.model

data class SyncCategory(
    val id: Long,
    val name: String,
    val order: Long,
    val flags: Long,
    /** The same on every device, unlike [id]. 0 if unknown. */
    val uid: Long,
    val stamp: SyncStamp,
)
