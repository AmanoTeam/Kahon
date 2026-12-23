package tachiyomi.domain.backup.repository

import tachiyomi.domain.backup.model.RestoreMerge
import tachiyomi.domain.backup.model.RestoredManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate

interface RestoreRepository {

    /**
     * Restores [entries] all together: either every one of them is restored or none is. [update] is what to change on each
     * entry once its chapters and history are in place, and is part of the same all-or-nothing restore.
     *
     * With [RestoreMerge.ADD] a restore only ever adds progress. Sync passes one of the others, so that whichever side
     * is further on replaces the other, and removing and unreading carry over.
     */
    suspend fun restoreManga(
        entries: List<RestoredManga>,
        merge: RestoreMerge = RestoreMerge.ADD,
        update: suspend (Manga) -> MangaUpdate,
    )
}
