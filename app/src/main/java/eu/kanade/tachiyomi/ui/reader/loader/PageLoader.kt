package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import androidx.annotation.CallSuper
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import mihon.data.cache.ChapterCache
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * A loader used to load pages into the reader. Any open resources must be cleaned up when the
 * method [recycle] is called.
 */
abstract class PageLoader(
    protected val context: Context,
    protected val chapterCache: ChapterCache,
) {

    /**
     * Whether this loader has been already recycled.
     */
    var isRecycled = false
        private set

    abstract var isLocal: Boolean

    /**
     * Returns the list of pages of a chapter.
     */
    abstract suspend fun getPages(): List<ReaderPage>

    /**
     * Loads the page. May also preload other pages.
     * Progress of the page loading should be followed via [page.statusFlow].
     * [loadPage] is not currently guaranteed to complete, so it should be launched asynchronously.
     */
    open suspend fun loadPage(page: ReaderPage) {}

    open fun retainPage(page: ReaderPage) {}

    open fun releasePage(page: ReaderPage) {}

    /**
     * Retries the given [page] in case it failed to load. This method only makes sense when an
     * online source is used.
     */
    open fun retryPage(page: ReaderPage) {}

    /**
     * Called when [page] becomes the one being read, so loading can prioritise it.
     */
    open fun onPageSelected(page: ReaderPage) {}

    /**
     * Recycles this loader. Implementations must override this method to clean up any active
     * resources.
     */
    @CallSuper
    open fun recycle() {
        isRecycled = true
    }

    protected suspend fun loadPageBounds(page: ReaderPage) {
        if (page.status == Page.State.Ready) return
        page.bounds = findPageBounds(page)
        page.status = Page.State.Ready
    }

    protected fun findPageBounds(page: ReaderPage): IntArray? {
        val input = File.createTempFile("flare_", null, context.cacheDir)

        return try {
            requireNotNull(page.stream)().use { stream ->
                input.outputStream().use { stream.copyTo(it) }
            }
            chapterCache.findBands(input)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            context.logcat(LogPriority.WARN, e) { "Failed to find the bands of page ${page.index}" }
            null
        } finally {
            input.delete()
        }
    }
}
