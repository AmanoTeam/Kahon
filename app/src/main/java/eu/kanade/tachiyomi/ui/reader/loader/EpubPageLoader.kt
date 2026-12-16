package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.core.archive.EpubReader
import mihon.data.cache.ChapterCache

/**
 * Loader used to load a chapter from a .epub file.
 */
internal class EpubPageLoader(
    context: Context,
    chapterCache: ChapterCache,
    private val reader: EpubReader,
) : PageLoader(context, chapterCache) {

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        return reader.getImagesFromPages().mapIndexed { i, path ->
            ReaderPage(i).apply {
                stream = { reader.getInputStream(path)!! }
            }
        }
    }

    override suspend fun loadPage(page: ReaderPage) {
        check(!isRecycled)
        if (page.status == Page.State.Ready) return
        page.bounds = findPageBounds(page)
        page.status = Page.State.Ready
    }

    override fun recycle() {
        super.recycle()
        reader.close()
    }
}
