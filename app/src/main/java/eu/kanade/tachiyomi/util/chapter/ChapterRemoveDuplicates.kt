package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.ui.manga.ChapterList
import tachiyomi.domain.chapter.model.Chapter
import kotlin.jvm.JvmName

/**
 * Returns a copy of the list with duplicate chapters removed
 */
fun List<Chapter>.removeDuplicates(currentChapter: Chapter): List<Chapter> {
    return groupBy { if (it.isRecognizedNumber) it.chapterNumber else it }
        .map { (_, chapters) ->
            chapters.find { it.id == currentChapter.id }
                ?: chapters.find { it.scanlator == currentChapter.scanlator }
                ?: chapters.first()
        }
}

/**
 * Returns a copy of the list with duplicate chapter entries removed,
 * keeping the first entry of each chapter number
 */
fun List<Chapter>.removeDuplicates(): List<Chapter> {
    return distinctByRecognizedChapterNumber { it }
}

/**
 * Returns a copy of the list with duplicate chapter entries removed,
 * keeping the first entry of each chapter number
 */
@JvmName("removeDuplicateChapterItems")
fun List<ChapterList.Item>.removeDuplicates(): List<ChapterList.Item> {
    return distinctByRecognizedChapterNumber { it.chapter }
}

private inline fun <T> List<T>.distinctByRecognizedChapterNumber(
    chapterSelector: (T) -> Chapter,
): List<T> {
    val seen = HashSet<Double>()
    return filter { item ->
        val chapter = chapterSelector(item)
        !chapter.isRecognizedNumber || seen.add(chapter.chapterNumber)
    }
}
