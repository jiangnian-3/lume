package com.lume.app.ui.screens

import com.lume.app.domain.page.PageRect
import com.lume.app.domain.page.PanelOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Design inspiration only: Mangaka/Kurenai Animated Chapters (GPL-3.0), for gutter-led reading
 * order and composed camera moves; and Leaf Reader, for the panel-camera/fallback architecture.
 * No third-party source is copied here; segmentation and rendering use Lume's own code.
 */

/**
 * Vertical reading order for horizontal webtoon bands. The detector can return touching or
 * overlapping rectangles; sorting by their leading edge keeps progression deterministic.
 */
internal fun orderedWebtoonPanelRows(panels: List<PageRect>): List<List<PageRect>> {
    val valid = panels.filter {
        it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() &&
            it.width > 0f && it.height > 0f
    }.sortedWith(compareBy<PageRect> { it.top }.thenBy { it.left }.thenBy { it.bottom })
    if (valid.isEmpty()) return emptyList()

    // A detector can move the top edge of two panels in one printed row by a few reduced-image
    // pixels. Cluster by the leading edge first, then sort each row left-to-right; sorting only by
    // raw top made the right panel win when its border was one pixel higher.
    val rows = ArrayList<MutableList<PageRect>>()
    for (panel in valid) {
        val row = rows.lastOrNull { abs(panel.top - it.first().top) <= PANEL_ROW_TOP_TOLERANCE }
        if (row == null) rows += mutableListOf(panel) else row += panel
    }
    return rows.map { row -> row.sortedWith(compareBy<PageRect> { it.left }.thenBy { it.top }) }
}

/** Flatten row-grouped panels in story order: top-to-bottom rows, left-to-right within each row. */
internal fun orderedWebtoonPanels(panels: List<PageRect>): List<PageRect> =
    orderedWebtoonPanelRows(panels).flatten()

/**
 * Prefer the detector's two-dimensional page panels when it found a real column split. A vertical
 * strip still uses its horizontal bands: those are deliberately full-width and avoid turning a
 * noisy column projection into false side-by-side panels.
 */
internal fun preferredWebtoonPanels(
    pagePanels: List<PageRect>,
    bands: List<PageRect>,
): List<PageRect> {
    val panels = orderedWebtoonPanels(pagePanels)
    val orderedBands = orderedWebtoonPanels(bands)
    val hasSideBySideRow = panels.indices.any { i ->
        panels.indices.any { j ->
            i != j && abs(panels[i].top - panels[j].top) <= PANEL_ROW_TOP_TOLERANCE &&
                abs(panels[i].left - panels[j].left) > PANEL_ROW_TOP_TOLERANCE
        }
    }
    val meaningfulSinglePanel = orderedBands.size <= 1 && panels.size == 1 &&
        (panels[0].width < WEBTOON_FULL_WIDTH_FRACTION || panels[0].top > PANEL_EDGE_TOLERANCE || panels[0].bottom < 1f - PANEL_EDGE_TOLERANCE)
    return if (panels.size > orderedBands.size || hasSideBySideRow || meaningfulSinglePanel) panels else orderedBands
}

/**
 * Screen-height fallback slices for a full-page or unsegmented strip. Neighboring
 * slices overlap slightly so content near a boundary is never skipped between stops.
 */
internal fun fallbackPanelRects(
    pageHeightPx: Float,
    viewportHeightPx: Float,
    start: Float = 0f,
    end: Float = 1f,
    overlap: Float = WEBTOON_PANEL_OVERLAP,
): List<PageRect> {
    if (!pageHeightPx.isFinite() || pageHeightPx <= 0f ||
        !viewportHeightPx.isFinite() || viewportHeightPx <= 0f
    ) return listOf(PageRect.Full)
    val top = start.coerceIn(0f, 1f)
    val bottom = end.coerceIn(top, 1f)
    val spanPx = (bottom - top) * pageHeightPx
    val slicePx = min(spanPx, viewportHeightPx * WEBTOON_PANEL_VIEWPORT_FRACTION)
    val remainingPx = spanPx - slicePx
    if (slicePx <= 0f || remainingPx <= 0f) return listOf(PageRect(0f, top, 1f, bottom))

    // Do not create a second camera stop for a tiny tail. It looks like the same image shifted a
    // few centimetres; containing this slightly-taller-than-screen region is clearer and safer.
    val minAdvancePx = viewportHeightPx * GUIDED_PANEL_MIN_VIEWPORT_ADVANCE
    if (remainingPx < minAdvancePx) return listOf(PageRect(0f, top, 1f, bottom))

    val maxStridePx = slicePx * (1f - overlap.coerceIn(0f, 0.4f))
    if (!maxStridePx.isFinite() || maxStridePx <= 0f) return listOf(PageRect(0f, top, 1f, bottom))
    val steps = ceil((remainingPx / maxStridePx).toDouble()).toInt().coerceAtLeast(1)
    val stridePx = remainingPx / steps
    if (stridePx < minAdvancePx) return listOf(PageRect(0f, top, 1f, bottom))

    // Distribute starts evenly so the last slice is never snapped to a near-duplicate position.
    return (0..steps).map { index ->
        val sliceTop = top + (stridePx * index) / pageHeightPx
        PageRect(0f, sliceTop, 1f, min(sliceTop + slicePx / pageHeightPx, bottom))
    }
}

/**
 * Keep each detected panel whole. Only an undetected/full-page fallback is divided into screen-height
 * slices; detector-bounded panels, including wide or tall panels, use contain framing instead.
 */
internal fun webtoonPanelSequence(
    detected: List<PageRect>,
    pageHeightPx: Float,
    viewportHeightPx: Float,
): List<PageRect> {
    val ordered = orderedWebtoonPanels(detected)
    if (ordered.isEmpty()) return fallbackPanelRects(pageHeightPx, viewportHeightPx)
    if (ordered.size == 1) {
        val panel = ordered.single()
        val wholePage = panel.left <= PANEL_EDGE_TOLERANCE && panel.right >= 1f - PANEL_EDGE_TOLERANCE &&
            panel.top <= PANEL_EDGE_TOLERANCE && panel.bottom >= 1f - PANEL_EDGE_TOLERANCE
        return if (wholePage) fallbackPanelRects(pageHeightPx, viewportHeightPx) else listOf(panel)
    }
    return ordered
}


/** Estimate the centered auto-camera zoom for a normalized frame at the fitted page baseline. */
internal fun guidedPanelCameraScale(
    panel: PageRect,
    pageAspect: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
): Float? {
    if (!pageAspect.isFinite() || pageAspect <= 0f ||
        !viewportWidthPx.isFinite() || viewportWidthPx <= 0f ||
        !viewportHeightPx.isFinite() || viewportHeightPx <= 0f ||
        !panel.width.isFinite() || !panel.height.isFinite() || panel.width <= 0f || panel.height <= 0f
    ) return null
    val viewportAspect = viewportWidthPx / viewportHeightPx
    val pageFitScale = min(1f, viewportAspect / pageAspect)
    if (!pageFitScale.isFinite() || pageFitScale <= 0f) return null
    val widthFit = viewportAspect / (pageAspect * pageFitScale * panel.width)
    val heightFit = 1f / (pageFitScale * panel.height)
    val containScale = min(widthFit, heightFit)
    if (!containScale.isFinite() || containScale <= 0f) return null
    return min(containScale, GUIDED_PANEL_MAX_SCALE) * GUIDED_PANEL_FILL
}

/**
 * Return a readable sequence without slicing a semantic panel into half-panel windows. Adjacent
 * target boxes whose fitted camera windows would be almost identical are merged into one union.
 */
internal fun guidedPanelStops(
    panels: List<PageRect>,
    pageAspect: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    order: PanelOrder,
): List<PageRect> {
    val valid = panels.filter {
        it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() &&
            it.width > 0f && it.height > 0f
    }
    if (valid.isEmpty()) return emptyList()
    if (!pageAspect.isFinite() || pageAspect <= 0f ||
        !viewportWidthPx.isFinite() || viewportWidthPx <= 0f ||
        !viewportHeightPx.isFinite() || viewportHeightPx <= 0f
    ) return valid

    val rows = orderedWebtoonPanelRows(valid)
    val ordered = when (order) {
        PanelOrder.Vertical, PanelOrder.LeftToRight -> rows.flatten()
        PanelOrder.RightToLeft -> rows.flatMap { row -> row.sortedByDescending { it.left } }
    }
    val viewportAspect = viewportWidthPx / viewportHeightPx

    // Estimate target zoom at the base scale used to fit the page inside its viewport.
    fun cameraScale(panel: PageRect): Float =
        guidedPanelCameraScale(panel, pageAspect, viewportWidthPx, viewportHeightPx) ?: 0f

    fun nearlySameCamera(a: PageRect, b: PageRect): Boolean {
        val scaleA = cameraScale(a)
        val scaleB = cameraScale(b)
        val smallerScale = min(scaleA, scaleB)
        if (!smallerScale.isFinite() || smallerScale <= 0f) return false
        val scaleRatio = max(scaleA, scaleB) / smallerScale
        if (!scaleRatio.isFinite() || scaleRatio > GUIDED_PANEL_MERGE_MAX_SCALE_RATIO) return false

        val pageFitScale = min(1f, viewportAspect / pageAspect)
        val deltaX = abs((a.left + a.right - b.left - b.right) * 0.5f * pageAspect * pageFitScale * smallerScale / viewportAspect)
        val deltaY = abs((a.top + a.bottom - b.top - b.bottom) * 0.5f * pageFitScale * smallerScale)
        return sqrt(deltaX * deltaX + deltaY * deltaY) < GUIDED_PANEL_MIN_VIEWPORT_ADVANCE
    }

    val result = ArrayList<PageRect>(ordered.size)
    for (panel in ordered) {
        var merged = panel
        while (result.isNotEmpty() && nearlySameCamera(result.last(), merged)) {
            val previous = result.removeAt(result.lastIndex)
            merged = PageRect(
                left = min(previous.left, merged.left),
                top = min(previous.top, merged.top),
                right = max(previous.right, merged.right),
                bottom = max(previous.bottom, merged.bottom),
            )
        }
        result += merged
    }
    return result
}

/** Return the next page item in strip order, skipping chapter dividers; null at either edge. */
internal fun nextGuidedPageIndex(
    strip: List<ReaderStripItem>,
    fromIndex: Int,
    delta: Int,
): Int? {
    if (delta == 0 || fromIndex !in strip.indices) return null
    val step = if (delta > 0) 1 else -1
    var index = fromIndex + step
    while (index in strip.indices) {
        if (strip[index] is ReaderStripItem.Page) return index
        index += step
    }
    return null
}

/** Convert a vertical drag into guided-page direction; short drags remain taps. */
internal fun guidedSwipeDelta(distancePx: Float, thresholdPx: Float = 56f): Int? = when {
    !distancePx.isFinite() || abs(distancePx) < thresholdPx -> null
    distancePx < 0f -> 1
    else -> -1
}

/**
 * Compute a centered camera scale that contains the entire detected frame. It never uses cover
 * scaling: a short or wide panel is allowed to leave empty space rather than lose artwork/text.
 * Small panels are capped at a modest automatic zoom relative to the page's displayed size.
 */
internal fun guidedPanelScale(
    panel: PageRect,
    pageWidthPx: Float,
    pageHeightPx: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
): Float {
    if (!pageWidthPx.isFinite() || !pageHeightPx.isFinite() || pageWidthPx <= 0f || pageHeightPx <= 0f ||
        !viewportWidthPx.isFinite() || !viewportHeightPx.isFinite() || viewportWidthPx <= 0f || viewportHeightPx <= 0f ||
        !panel.width.isFinite() || !panel.height.isFinite() || panel.width <= 0f || panel.height <= 0f
    ) return 1f
    val widthFit = viewportWidthPx / (pageWidthPx * panel.width).coerceAtLeast(1f)
    val heightFit = viewportHeightPx / (pageHeightPx * panel.height).coerceAtLeast(1f)
    val containScale = min(widthFit, heightFit)
    if (!containScale.isFinite() || containScale <= 0f) return 1f
    return (min(containScale, GUIDED_PANEL_MAX_SCALE) * GUIDED_PANEL_FILL)
        .coerceAtLeast(GUIDED_PANEL_MIN_SCALE)
}

/** A pixel-space rectangle used by the guided camera and its hard viewport mask. */
internal data class CameraRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** A pixel-space translation; kept independent of Compose so the camera math is JVM-testable. */
internal data class CameraOffset(val x: Float, val y: Float)

/** The target transform and the panel rectangle after that transform. */
internal data class GuidedPanelCamera(
    val scale: Float,
    val offset: CameraOffset,
    val sourceFrame: CameraRect,
    val panelOnScreen: CameraRect,
)

/** Transform a rectangle through the same centre-origin layer as [ReaderZoomState]. */
internal fun transformCameraRect(
    rect: CameraRect,
    scale: Float,
    offset: CameraOffset,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
): CameraRect {
    val cx = viewportWidthPx / 2f
    val cy = viewportHeightPx / 2f
    fun x(value: Float) = cx + (value - cx) * scale + offset.x
    fun y(value: Float) = cy + (value - cy) * scale + offset.y
    return CameraRect(x(rect.left), y(rect.top), x(rect.right), y(rect.bottom))
}

/**
 * Compute a guided camera target from the panel's current, untransformed screen rectangle.
 * The selected frame is centred in both axes. A cover scale is used only when it trims a small
 * amount of the detected gutter; wider crops fall back to containing the entire frame. The mask
 * hides everything outside the aperture, including any neighbouring panel in the same page.
 */
internal fun guidedPanelCamera(
    panel: PageRect,
    pageLeftPx: Float,
    pageTopPx: Float,
    pageWidthPx: Float,
    pageHeightPx: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
): GuidedPanelCamera {
    val scale = guidedPanelScale(panel, pageWidthPx, pageHeightPx, viewportWidthPx, viewportHeightPx)
    val source = CameraRect(
        pageLeftPx + panel.left * pageWidthPx,
        pageTopPx + panel.top * pageHeightPx,
        pageLeftPx + panel.right * pageWidthPx,
        pageTopPx + panel.bottom * pageHeightPx,
    )
    val targetWidth = source.width * scale
    val targetHeight = source.height * scale
    val targetTop = (viewportHeightPx - targetHeight) / 2f
    val target = CameraRect(
        (viewportWidthPx - targetWidth) / 2f,
        targetTop,
        (viewportWidthPx + targetWidth) / 2f,
        targetTop + targetHeight,
    )
    val sourceCenterX = (source.left + source.right) / 2f
    val sourceCenterY = (source.top + source.bottom) / 2f
    val targetCenterX = (target.left + target.right) / 2f
    val targetCenterY = (target.top + target.bottom) / 2f
    val viewportCenterX = viewportWidthPx / 2f
    val viewportCenterY = viewportHeightPx / 2f
    val offset = CameraOffset(
        targetCenterX - viewportCenterX - (sourceCenterX - viewportCenterX) * scale,
        targetCenterY - viewportCenterY - (sourceCenterY - viewportCenterY) * scale,
    )
    return GuidedPanelCamera(
        scale = scale,
        offset = offset,
        sourceFrame = source,
        panelOnScreen = transformCameraRect(source, scale, offset, viewportWidthPx, viewportHeightPx),
    )
}



/** Resume at the band containing the saved vertical spot, or the nearest band if it falls in a gutter. */
internal fun panelIndexForProgress(panels: List<PageRect>, progress: Float): Int {
    if (panels.isEmpty()) return 0
    val y = progress.coerceIn(0f, 1f)
    return panels.indexOfFirst { y in it.top..it.bottom }.takeIf { it >= 0 }
        ?: panels.indices.minBy { index ->
            val panel = panels[index]
            when {
                y < panel.top -> panel.top - y
                y > panel.bottom -> y - panel.bottom
                else -> 0f
            }
        }
}

internal fun panelProgress(panel: PageRect): Float = ((panel.top + panel.bottom) / 2f).coerceIn(0f, 1f)

private const val WEBTOON_PANEL_VIEWPORT_FRACTION = 0.84f
private const val WEBTOON_PANEL_OVERLAP = 0.12f
private const val PANEL_ROW_TOP_TOLERANCE = 0.08f
private const val PANEL_EDGE_TOLERANCE = 0.02f
private const val WEBTOON_FULL_WIDTH_FRACTION = 0.92f
/** Leave a visible safety margin around the complete selected panel. */
private const val GUIDED_PANEL_FILL = 0.94f
internal const val GUIDED_PANEL_MIN_SCALE = 0.01f
internal const val GUIDED_PANEL_MAX_SCALE = 2.5f
internal const val GUIDED_PANEL_MIN_VIEWPORT_ADVANCE = 0.25f
private const val GUIDED_PANEL_MERGE_MAX_SCALE_RATIO = 1.2f
