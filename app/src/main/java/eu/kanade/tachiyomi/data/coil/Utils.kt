package eu.kanade.tachiyomi.data.coil

import ca.mpreg.imagedecoder.ImageDecoder as NativeImageDecoder
import coil3.Extras
import coil3.getExtra
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.size.Dimension
import coil3.size.Scale
import coil3.size.Size
import coil3.size.isOriginal
import coil3.size.pxOrElse
import com.davemorrissey.labs.subscaleview.CropBorders
import okio.BufferedSource
import kotlin.math.ceil
import kotlin.math.sqrt

internal inline fun Size.widthPx(scale: Scale, original: () -> Int): Int {
    return if (isOriginal) original() else width.toPx(scale)
}

internal inline fun Size.heightPx(scale: Scale, original: () -> Int): Int {
    return if (isOriginal) original() else height.toPx(scale)
}

internal fun Dimension.toPx(scale: Scale): Int = pxOrElse {
    when (scale) {
        Scale.FILL -> Int.MIN_VALUE
        Scale.FIT -> Int.MAX_VALUE
    }
}

fun ImageRequest.Builder.cropRect(rect: IntArray?) = apply {
    extras[cropRectKey] = rect
}

val Options.cropRect: IntArray?
    get() = getExtra(cropRectKey)

private val cropRectKey = Extras.Key(default = null as IntArray?)

fun ImageRequest.Builder.webtoonStrips(enable: Boolean) = apply {
    extras[webtoonStripsKey] = enable
}

val Options.webtoonStrips: Boolean
    get() = getExtra(webtoonStripsKey)

private val webtoonStripsKey = Extras.Key(default = false)

fun ImageRequest.Builder.newDecoder(enable: Boolean) = apply {
    extras[newDecoderKey] = enable
}
val Options.newDecoder: Boolean
    get() = getExtra(newDecoderKey)

private val newDecoderKey = Extras.Key(default = false)

/**
 * Resolves the final content window of an image, in image pixels, for both the paged and webtoon
 * readers. The result is [left, top, width, height, bandCount, bandTop, bandHeight, ...] with
 * border cropping and gutter padding already applied, or null when nothing should be cropped.
 */
internal fun resolveCropRect(
    bounds: IntArray?,
    source: BufferedSource,
    cropBorders: Boolean,
    cropGutters: Boolean,
    minimum: Int,
): IntArray? {
    val gutterBounds = bounds?.takeIf { cropGutters }
    if (!cropBorders && gutterBounds == null) return null

    val info = inspectImage(source, findBorders = cropBorders)
    if (gutterBounds != null) {
        return buildCropRect(gutterBounds, info, minimum)
    }

    val borders = info?.borders ?: return null
    val (left, top, width, height) = borders
    return intArrayOf(left, top, width, height, 1, top, height)
}

private class ImageCropInfo(
    val width: Int,
    val height: Int,
    val borders: IntArray?,
)

private fun inspectImage(source: BufferedSource, findBorders: Boolean): ImageCropInfo? = runCatching {
    NativeImageDecoder.open(source.peek().inputStream()).use { dec ->
        val borders = if (findBorders && !dec.isHdr) {
            findCropBorders(dec)
        } else {
            null
        }
        ImageCropInfo(dec.width, dec.height, borders)
    }
}.getOrNull()

private fun findCropBorders(dec: NativeImageDecoder): IntArray {
    val sample = ceil(sqrt(dec.width.toDouble() * dec.height / BORDER_PIXELS)).toInt().coerceAtLeast(1)
    val (l, t, w, h) = dec.decode(null, sample).use { frame ->
        CropBorders.findCropBorders(frame.toByteArray(), frame.width, frame.height)
    }
    val slack = (sample - 1).coerceAtMost(1)
    val left = ((l - slack).coerceAtLeast(0).toLong() * sample).toInt()
    val top = ((t - slack).coerceAtLeast(0).toLong() * sample).toInt()
    val right = ((l + w + slack).toLong() * sample).coerceAtMost(dec.width.toLong()).toInt()
    val bottom = ((t + h + slack).toLong() * sample).coerceAtMost(dec.height.toLong()).toInt()
    return intArrayOf(left, top, right - left, bottom - top)
}

private fun buildCropRect(bounds: IntArray, info: ImageCropInfo?, minimum: Int): IntArray? {
    var left = bounds[0].coerceAtLeast(0)
    var right = (left + bounds[2]).coerceAtMost(info?.width ?: Int.MAX_VALUE)
    val borders = info?.borders
    if (borders != null && info != null) {
        val borderLeft = borders[0].coerceAtLeast(0)
        val borderRight = (borders[0] + borders[2]).coerceAtMost(info.width)
        val croppedLeft = maxOf(left, borderLeft)
        val croppedRight = minOf(right, borderRight)
        if (croppedRight > croppedLeft) {
            left = croppedLeft
            right = croppedRight
        }
    }
    val width = right - left
    if (width <= 0) return null

    val pad = minimum.coerceAtLeast(0)
    val bandCount = bounds[4]
    if (bandCount == 0) {
        val rawTop = bounds[1].coerceAtLeast(0)
        val fullHeight = info?.height ?: (rawTop + bounds[3])
        var top = rawTop
        var height = minOf((fullHeight - top).coerceAtLeast(1), maxOf(1, pad))
        if (borders != null && info != null) {
            val clipTop = (borders[1] - pad).coerceAtLeast(0)
            val clipBottom = (borders[1] + borders[3] + pad).coerceAtMost(info.height)
            val clippedTop = maxOf(top, clipTop)
            val clippedBottom = minOf(top + height, clipBottom)
            if (clippedBottom > clippedTop) {
                top = clippedTop
                height = clippedBottom - clippedTop
            }
        }
        return intArrayOf(left, top, width, height, 1, top, height)
    }

    val bands = List(bandCount) { band ->
        val top = bounds[5 + band * 2].coerceAtLeast(0)
        val height = bounds[6 + band * 2].coerceAtLeast(1)
        top to height
    }
    val imageHeight = info?.height ?: (bounds[1] + bounds[3]).coerceAtLeast(0)
    val windows = bands.mapIndexed { index, (top, height) ->
        val previousEnd = bands.getOrNull(index - 1)?.let { it.first + it.second } ?: 0
        val nextStart = bands.getOrNull(index + 1)?.first ?: imageHeight
        val above = (top - previousEnd).coerceAtLeast(0)
        val below = (nextStart - top - height).coerceAtLeast(0)
        val padAbove = pad.coerceAtMost(above)
        val padBelow = pad.coerceAtMost(below)
        (top - padAbove) to (height + padAbove + padBelow)
    }
    val croppedWindows = if (borders != null && info != null) {
        val clipTop = (borders[1] - pad).coerceAtLeast(0)
        val clipBottom = (borders[1] + borders[3] + pad).coerceAtMost(info.height)
        windows.mapNotNull { (top, height) ->
            val clippedTop = maxOf(top, clipTop)
            val clippedBottom = minOf(top + height, clipBottom)
            (clippedTop to (clippedBottom - clippedTop)).takeIf { clippedBottom > clippedTop }
        }.ifEmpty { windows }
    } else {
        windows
    }

    val top = croppedWindows.first().first
    val bottom = croppedWindows.last().let { it.first + it.second }
    return intArrayOf(left, top, width, bottom - top, croppedWindows.size) +
        croppedWindows.flatMap { (bandTop, bandHeight) -> listOf(bandTop, bandHeight) }.toIntArray()
}

private const val BORDER_PIXELS = 4_000_000.0
