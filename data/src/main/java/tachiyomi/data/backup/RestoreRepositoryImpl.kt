package tachiyomi.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import tachiyomi.data.Database
import tachiyomi.domain.backup.model.RestoreMerge
import tachiyomi.domain.backup.model.RestoredHistory
import tachiyomi.domain.backup.model.RestoredManga
import tachiyomi.domain.backup.model.SyncStamp
import tachiyomi.domain.backup.repository.RestoreRepository
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ContentAccess
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.repository.TrackRepository
import kotlin.math.max
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class RestoreRepositoryImpl(
    private val database: Database,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val trackRepository: TrackRepository,
    private val categoryRepository: CategoryRepository,
) : RestoreRepository {

    override suspend fun restoreManga(
        entries: List<RestoredManga>,
        merge: RestoreMerge,
        update: suspend (Manga) -> MangaUpdate,
    ) {
        database.transaction {
            entries.forEach { entry ->
                // A cancelled restore stops between entries and rolls the whole batch back
                currentCoroutineContext().ensureActive()
                val _ = mangaRepository.update(update(restore(entry, merge)))
            }
        }
    }

    private suspend fun restore(entry: RestoredManga, merge: RestoreMerge): Manga {
        val dbManga = mangaRepository.getMangaByUrlAndSourceId(entry.manga.url, entry.manga.source)
        // Read before writing anything, as the writes below stamp the current time
        val local = dbManga
            ?.let { database.mangaQueries.getSyncState(it.id).awaitAsOne() }
            ?.let { SyncStamp(it.state_sync_version, it.state_library_modified_at) }
            ?: SyncStamp()
        val remote = entry.libraryStamp
        // Which side's library state to take; neither if this isn't a sync or they are level
        val ahead = merge.compare(local, remote)
        val takeRemote = ahead > 0
        val keepLocal = ahead < 0

        val manga = if (dbManga == null) {
            entry.manga.copy(id = insertManga(entry.manga))
        } else {
            val merged = mergeManga(entry.manga, dbManga)
            updateManga(
                when {
                    // v2 versions the per-entry settings along with the library state; v1 doesn't time them
                    takeRemote && merge == RestoreMerge.HIGHEST_VERSION -> merged.copy(
                        favoriteAt = entry.manga.favoriteAt,
                        viewerFlags = entry.manga.viewerFlags,
                        chapterFlags = entry.manga.chapterFlags,
                        notes = entry.manga.notes,
                    )
                    takeRemote -> merged.copy(favoriteAt = entry.manga.favoriteAt)
                    keepLocal -> merged.copy(favoriteAt = dbManga.favoriteAt)
                    else -> merged
                },
            )
        }

        val localCategories = categoryRepository.getCategoriesByMangaIds(listOf(manga.id))[manga.id]
            .orEmpty()
            .map { it.id }
        val categories = when {
            dbManga == null || takeRemote -> entry.categoryIds
            keepLocal -> localCategories
            merge != RestoreMerge.ADD -> (localCategories + entry.categoryIds).distinct()
            else -> entry.categoryIds.ifEmpty { localCategories }
        }
        // Rewriting an unchanged set would still count as a change
        if (categories.toSet() != localCategories.toSet()) {
            mangaRepository.setMangaCategories(manga.id, categories)
        }
        // A new entry takes the stamp it came with; a sync leaves both sides agreeing
        if (dbManga == null || merge != RestoreMerge.ADD) {
            val stamp = merge.combine(local, remote)
            database.mangaQueries.setSyncState(stamp.version, stamp.modifiedAt, manga.id)
        }

        restoreChapters(manga, entry.chapters, entry.progressStamps, merge)
        restoreTracking(manga, entry.tracks)
        restoreHistory(manga, entry.history)
        restoreExcludedScanlators(manga, entry.excludedScanlators)
        return manga
    }

    /** Positive if [remote] is ahead of [local], negative if it is behind. */
    private fun RestoreMerge.compare(local: SyncStamp, remote: SyncStamp): Int = when (this) {
        RestoreMerge.ADD -> 0
        RestoreMerge.NEWEST_CHANGE -> remote.modifiedAt.compareTo(local.modifiedAt)
        RestoreMerge.HIGHEST_VERSION -> remote.compareTo(local)
    }

    private fun RestoreMerge.combine(local: SyncStamp, remote: SyncStamp): SyncStamp = when (this) {
        RestoreMerge.HIGHEST_VERSION -> maxOf(local, remote)
        else -> SyncStamp(max(local.version, remote.version), max(local.modifiedAt, remote.modifiedAt))
    }

    private fun mergeManga(manga: Manga, dbManga: Manga): Manga {
        val details = if (dbManga.initialized || !manga.initialized) dbManga else manga
        return dbManga.copy(
            favoriteAt = if (dbManga.favorite || manga.favorite) {
                listOfNotNull(dbManga.favoriteAt, manga.favoriteAt)
                    .filter { it > Manga.UNKNOWN_FAVORITE_AT }
                    .minOrNull()
                    ?: Manga.UNKNOWN_FAVORITE_AT
            } else {
                null
            },
            title = details.title,
            artist = details.artist,
            author = details.author,
            description = details.description,
            genre = details.genre,
            status = details.status,
            thumbnailUrl = details.thumbnailUrl,
            altTitles = details.altTitles,
            banner = details.banner,
            language = details.language,
            contentRating = details.contentRating,
            rating = details.rating,
            preferredReadingMode = details.preferredReadingMode,
            originalLanguage = details.originalLanguage,
            externalLinks = details.externalLinks,
            extraInfo = details.extraInfo,
            trackers = details.trackers,
            stats = details.stats,
            updateStrategy = details.updateStrategy,
            initialized = dbManga.initialized || manga.initialized,
            // Merge both backup and local data with local winning
            memo = JsonObject(manga.memo + dbManga.memo),
            nextUpdate = dbManga.nextUpdate ?: manga.nextUpdate,
        )
    }

    private suspend fun updateManga(manga: Manga): Manga {
        database.mangaQueries.updateFromBackup(
            userFavoriteAt = manga.favoriteAt,
            remoteArtist = manga.artist,
            remoteAuthor = manga.author,
            remoteDescription = manga.description,
            remoteGenre = manga.genre,
            remoteTitle = manga.title,
            remoteStatus = manga.status,
            remoteCover = manga.thumbnailUrl,
            stateChapterLastUpdate = manga.lastUpdate,
            stateInitialized = manga.initialized,
            userReaderFlags = manga.viewerFlags,
            userChapterFlags = manga.chapterFlags,
            userOverrideMetadata = manga.overrideMetadata,
            stateCoverLastModified = manga.coverLastModified,
            id = manga.id,
            remoteUpdateStrategy = manga.updateStrategy,
            userNotes = manga.notes,
            remoteMemo = manga.memo,
            remoteAltTitles = manga.altTitles,
            remoteBanner = manga.banner,
            remoteLanguage = manga.language,
            remoteContentRating = manga.contentRating,
            remoteRating = manga.rating,
            remoteReadingMode = manga.preferredReadingMode?.code?.toLong(),
            remoteOriginalLanguage = manga.originalLanguage,
            remoteExternalLinks = manga.externalLinks,
            remoteExtraInfo = manga.extraInfo,
            remoteTrackers = manga.trackers,
            remoteStats = manga.stats,
        )
        return manga
    }

    private suspend fun insertManga(manga: Manga): Long {
        return database.mangaQueries.insertReturningId(
            userFavoriteAt = manga.favoriteAt,
            sourceId = manga.source,
            remoteUrl = manga.url,
            remoteArtist = manga.artist,
            remoteAuthor = manga.author,
            remoteDescription = manga.description,
            remoteGenre = manga.genre,
            remoteTitle = manga.title,
            remoteStatus = manga.status,
            remoteCover = manga.thumbnailUrl,
            stateChapterLastUpdate = manga.lastUpdate,
            stateChapterNextUpdate = null,
            stateChapterFetchInterval = 0L,
            stateInitialized = manga.initialized,
            userReaderFlags = manga.viewerFlags,
            userChapterFlags = manga.chapterFlags,
            userOverrideMetadata = manga.overrideMetadata,
            stateCoverLastModified = manga.coverLastModified,
            remoteUpdateStrategy = manga.updateStrategy,
            userNotes = manga.notes,
            remoteMemo = manga.memo,
            remoteAltTitles = manga.altTitles,
            remoteBanner = manga.banner,
            remoteLanguage = manga.language,
            remoteContentRating = manga.contentRating,
            remoteRating = manga.rating,
            remoteReadingMode = manga.preferredReadingMode?.code?.toLong(),
            remoteOriginalLanguage = manga.originalLanguage,
            remoteExternalLinks = manga.externalLinks,
            remoteExtraInfo = manga.extraInfo,
            remoteTrackers = manga.trackers,
            remoteStats = manga.stats,
        )
            .awaitAsOne()
    }

    private suspend fun restoreChapters(
        manga: Manga,
        restoredChapters: List<Chapter>,
        remoteStamps: Map<String, SyncStamp>,
        merge: RestoreMerge,
    ) {
        val localStamps = database.chapterQueries.getSyncStateByMangaIds(listOf(manga.id))
            .awaitAsList()
            .associate { it.remote_url to SyncStamp(it.state_sync_version, it.state_progress_modified_at) }
        val dbChaptersByUrl = chapterRepository.getChapterByMangaId(manga.id)
            .associateBy { it.url }

        val (existingChapters, newChapters) = restoredChapters
            .groupBy { it.url }
            .map { (_, copies) ->
                copies.reduce { kept, other ->
                    kept.copy(
                        read = kept.read || other.read,
                        bookmark = kept.bookmark || other.bookmark,
                        lastPageRead = max(kept.lastPageRead, other.lastPageRead),
                    )
                }
            }
            .mapNotNull {
                val chapter = it.copy(mangaId = manga.id)

                val dbChapter = dbChaptersByUrl[chapter.url]
                    ?: // New chapter
                    return@mapNotNull chapter

                val ahead = merge.compare(
                    local = localStamps[chapter.url] ?: SyncStamp(),
                    remote = remoteStamps[chapter.url] ?: SyncStamp(),
                )
                // This device is further on than the other one
                if (ahead < 0) return@mapNotNull null

                if (chapter.forComparison() == dbChapter.forComparison()) {
                    // Same state; skip
                    return@mapNotNull null
                }

                val takeRemote = ahead > 0
                chapter
                    .copyFrom(dbChapter)
                    .copy(
                        id = dbChapter.id,
                        read = if (takeRemote) chapter.read else chapter.read || dbChapter.read,
                        bookmark = if (takeRemote) chapter.bookmark else chapter.bookmark || dbChapter.bookmark,
                        lastPageRead = if (takeRemote) {
                            chapter.lastPageRead
                        } else {
                            max(chapter.lastPageRead, dbChapter.lastPageRead)
                        },
                        dateFetch = dbChapter.dateFetch,
                        sourceOrder = dbChapter.sourceOrder,
                        // Merge both backup and local data with local winning
                        memo = JsonObject(chapter.memo + dbChapter.memo),
                    )
            }
            .partition { it.id > 0 }

        newChapters.forEach { chapter ->
            val id = database.chapterQueries.insertReturningId(
                mangaId = chapter.mangaId,
                remoteUrl = chapter.url,
                remoteName = chapter.name,
                remoteScanlators = chapter.scanlators,
                remoteVolume = chapter.volume,
                remoteNumber = chapter.number,
                remoteLanguage = chapter.language,
                remoteContentAccess = chapter.contentAccess.code.toLong(),
                remoteUnlockAt = (chapter.contentAccess as? ContentAccess.Scheduled)?.unlockAt,
                remoteNote = chapter.note,
                remoteThumbnail = chapter.thumbnail,
                remoteStats = chapter.stats,
                remoteHasMusic = chapter.hasMusic,
                userRead = chapter.read,
                userBookmark = chapter.bookmark,
                userLastPageRead = chapter.lastPageRead,
                remoteOrder = chapter.sourceOrder,
                stateDateFetch = chapter.dateFetch,
                remoteDateUpload = chapter.dateUpload,
                remoteMemo = chapter.memo,
            )
                .awaitAsOneOrNull()
            val stamp = remoteStamps[chapter.url]
            if (id != null && stamp != null) {
                database.chapterQueries.setSyncState(stamp.version, stamp.modifiedAt, id)
            }
        }
        existingChapters.forEach { chapter ->
            database.chapterQueries.updateFromBackup(
                userRead = chapter.read,
                userBookmark = chapter.bookmark,
                userLastPageRead = chapter.lastPageRead,
                id = chapter.id,
                remoteMemo = chapter.memo,
            )
        }

        if (merge != RestoreMerge.ADD) {
            // The writes above counted as new changes; a sync has to leave the stamp of the change really made
            val written = existingChapters.mapTo(mutableSetOf()) { it.url }
            restoredChapters.map { it.url }.distinct().forEach { url ->
                val dbChapter = dbChaptersByUrl[url] ?: return@forEach
                val local = localStamps[url] ?: SyncStamp()
                val remote = remoteStamps[url] ?: SyncStamp()
                if (url in written || merge.compare(local, remote) > 0) {
                    val stamp = merge.combine(local, remote)
                    database.chapterQueries.setSyncState(stamp.version, stamp.modifiedAt, dbChapter.id)
                }
            }
        }
    }

    private fun Chapter.forComparison() =
        this.copy(id = 0L, mangaId = 0L, dateFetch = Instant.DISTANT_PAST, dateUpload = null)

    private suspend fun restoreHistory(manga: Manga, restoredHistory: List<RestoredHistory>) {
        if (restoredHistory.isEmpty()) return
        val chapterIdsByUrl = chapterRepository.getChapterByMangaId(manga.id).associate { it.url to it.id }
        val dbHistoryByChapterId = database.historyQueries
            .getHistoryByMangaId(manga.id)
            .awaitAsList()
            .associateBy { it.chapter_id }

        val toUpdate = restoredHistory
            // Chapter doesn't exist; skip
            .filter { it.chapterUrl in chapterIdsByUrl }
            // A backup of a library that still had duplicate chapters carries a history entry for
            // each copy; they are one chapter now, read as late as any copy and for as long as all
            .groupBy { chapterIdsByUrl.getValue(it.chapterUrl) }
            .map { (chapterId, copies) ->
                val readAt = copies.mapNotNull { it.readAt }.maxOrNull()
                val readDuration = copies.sumOf { it.readDuration }
                val dbHistory = dbHistoryByChapterId[chapterId]
                    // New history entry
                    ?: return@map Triple(chapterId, readAt, readDuration)

                // Update history entry
                Triple(
                    chapterId,
                    listOfNotNull(readAt, dbHistory.read_at).maxOrNull(),
                    max(readDuration, dbHistory.read_duration) - dbHistory.read_duration,
                )
            }

        toUpdate.forEach { (chapterId, readAt, readDuration) ->
            database.historyQueries.upsert(chapterId = chapterId, readAt = readAt, readDuration = readDuration)
        }
    }

    private suspend fun restoreTracking(manga: Manga, restoredTracks: List<Track>) {
        val dbTrackByTrackerId = trackRepository.getTracksByMangaId(manga.id).associateBy { it.trackerId }

        val (existingTracks, newTracks) = restoredTracks
            .mapNotNull { track ->
                val dbTrack = dbTrackByTrackerId[track.trackerId]
                    ?: // New track
                    return@mapNotNull track.copy(
                        id = 0, // Let DB assign new ID
                        mangaId = manga.id,
                    )

                if (track.lastChapterRead <= dbTrack.lastChapterRead) return@mapNotNull null

                // Update to an existing track
                dbTrack.copy(lastChapterRead = track.lastChapterRead)
            }
            .partition { it.id > 0 }

        if (newTracks.isNotEmpty()) {
            trackRepository.upsertAll(newTracks)
        }

        existingTracks.forEach { track ->
            database.manga_trackQueries.update(
                mangaId = track.mangaId,
                trackerId = track.trackerId,
                remoteId = track.remoteId,
                libraryId = track.libraryId,
                title = track.title,
                lastChapterRead = track.lastChapterRead,
                totalChapters = track.totalChapters,
                status = track.status,
                score = track.score,
                remoteUrl = track.remoteUrl,
                startDate = track.startDate,
                finishDate = track.finishDate,
                `private` = track.private,
                id = track.id,
            )
        }
    }

    private suspend fun restoreExcludedScanlators(manga: Manga, excludedScanlators: List<String>) {
        excludedScanlators.forEach { database.excluded_scanlatorQueries.insert(manga.id, it) }
    }
}
