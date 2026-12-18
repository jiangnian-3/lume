package com.lume.app.ui.screens

import com.lume.app.domain.page.PageRect
import com.lume.app.domain.page.PanelOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Design inspiration only: Chika's platform-independent planner uses adjacency-aware merges and
 * a whole-page fallback. Lume keeps its own gutter analysis and camera math; no third-party source
 * or model is copied or bundled here.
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

/** Explicit zoom classes: callers must opt into exceptions with a trusted annotation. */
internal enum class GuidedPanelZoomClass(val maxScale: Float) {
    Standard(GUIDED_PANEL_STANDARD_MAX_SCALE),
    SmallText(GUIDED_PANEL_SMALL_TEXT_MAX_SCALE),
    SpecialSpread(GUIDED_PANEL_SPECIAL_MAX_SCALE),
}

/**
 * The detector has no OCR, so small panel area is a conservative small-lettering proxy. Only an
 * unusually wide page with a substantial frame can use the special-spread ceiling.
 */
internal fun guidedPanelZoomCap(zoomClass: GuidedPanelZoomClass): Float = zoomClass.maxScale

/** True when the complete transformed required frame stays in the viewport. */
internal fun requiredFrameContained(
    frame: CameraRect,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    toleranceFraction: Float = 0.01f,
): Boolean {
    if (!frame.left.isFinite() || !frame.top.isFinite() || !frame.right.isFinite() || !frame.bottom.isFinite() ||
        !viewportWidthPx.isFinite() || !viewportHeightPx.isFinite() || viewportWidthPx <= 0f || viewportHeightPx <= 0f ||
        frame.right <= frame.left || frame.bottom <= frame.top
    ) return false
    val tolerance = toleranceFraction.coerceIn(0f, 0.01f)
    val toleranceX = viewportWidthPx * tolerance
    val toleranceY = viewportHeightPx * tolerance
    return frame.left >= -toleranceX && frame.top >= -toleranceY &&
        frame.right <= viewportWidthPx + toleranceX && frame.bottom <= viewportHeightPx + toleranceY
}

/**
 * Keep each detected semantic panel whole. A verified, unsegmented full-width strip may use
 * overlapping screen-height scroll slices; an empty failed analysis is left to normal scrolling.
 */
internal fun webtoonPanelSequence(
    detected: List<PageRect>,
    pageHeightPx: Float,
    viewportHeightPx: Float,
): List<PageRect> {
    // Empty means analysis failed; leave it empty so the webtoon reader can use ordinary scrolling.
    if (detected.isEmpty()) return emptyList()
    val ordered = orderedWebtoonPanels(detected)
    if (ordered.isEmpty()) return emptyList()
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
    zoomClass: GuidedPanelZoomClass = GuidedPanelZoomClass.Standard,
    fitToWidth: Boolean = false,
): Float? {
    if (!pageAspect.isFinite() || pageAspect <= 0f ||
        !viewportWidthPx.isFinite() || viewportWidthPx <= 0f ||
        !viewportHeightPx.isFinite() || viewportHeightPx <= 0f ||
        !panel.width.isFinite() || !panel.height.isFinite() || panel.width <= 0f || panel.height <= 0f
    ) return null
    val viewportAspect = viewportWidthPx / viewportHeightPx
    val pageFitScale = if (fitToWidth) 1f else min(1f, viewportAspect / pageAspect)
    val basePageWidth = if (fitToWidth) viewportWidthPx else pageAspect * pageFitScale * viewportHeightPx
    val basePageHeight = if (fitToWidth) viewportWidthPx / pageAspect else pageFitScale * viewportHeightPx
    val widthFit = viewportWidthPx / (basePageWidth * panel.width)
    val heightFit = viewportHeightPx / (basePageHeight * panel.height)
    val containScale = min(widthFit, heightFit)
    if (!containScale.isFinite() || containScale <= 0f) return null
    return min(containScale * GUIDED_PANEL_FILL, guidedPanelZoomCap(zoomClass))
}

internal fun guidedCameraTargetsShouldMerge(
    a: PageRect,
    b: PageRect,
    pageAspect: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    zoomClassA: GuidedPanelZoomClass = GuidedPanelZoomClass.Standard,
    zoomClassB: GuidedPanelZoomClass = GuidedPanelZoomClass.Standard,
    fitToWidth: Boolean = false,
): Boolean {
    if (!pageAspect.isFinite() || pageAspect <= 0f ||
        !viewportWidthPx.isFinite() || viewportWidthPx <= 0f ||
        !viewportHeightPx.isFinite() || viewportHeightPx <= 0f
    ) return false
    val scaleA = guidedPanelCameraScale(a, pageAspect, viewportWidthPx, viewportHeightPx, zoomClassA, fitToWidth) ?: return false
    val scaleB = guidedPanelCameraScale(b, pageAspect, viewportWidthPx, viewportHeightPx, zoomClassB, fitToWidth) ?: return false
    val smallerScale = min(scaleA, scaleB)
    if (!smallerScale.isFinite() || smallerScale <= 0f) return false
    val scaleRatio = max(scaleA, scaleB) / smallerScale
    if (!scaleRatio.isFinite() || scaleRatio >= GUIDED_PANEL_MERGE_MAX_SCALE_RATIO) return false

    val viewportAspect = viewportWidthPx / viewportHeightPx
    val pageFitScale = if (fitToWidth) 1f else min(1f, viewportAspect / pageAspect)
    val basePageWidth = if (fitToWidth) viewportWidthPx else pageAspect * pageFitScale * viewportHeightPx
    val basePageHeight = if (fitToWidth) viewportWidthPx / pageAspect else pageFitScale * viewportHeightPx
    val deltaX = abs((a.left + a.right - b.left - b.right) * 0.5f) * basePageWidth * smallerScale
    val deltaY = abs((a.top + a.bottom - b.top - b.bottom) * 0.5f) * basePageHeight * smallerScale
    val centerShiftPx = sqrt(deltaX * deltaX + deltaY * deltaY)
    return centerShiftPx < GUIDED_PANEL_MIN_VIEWPORT_ADVANCE * min(viewportWidthPx, viewportHeightPx)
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
    zoomClass: GuidedPanelZoomClass = GuidedPanelZoomClass.Standard,
    fitToWidth: Boolean = false,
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
    // Estimate target zoom at the base scale used to fit the page inside its viewport.
    val result = ArrayList<PageRect>(ordered.size)
    for (panel in ordered) {
        var merged = panel
        while (result.isNotEmpty() && guidedCameraTargetsShouldMerge(
                result.last(), merged, pageAspect, viewportWidthPx, viewportHeightPx, zoomClass, zoomClass, fitToWidth,
            )
        ) {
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
    zoomClass: GuidedPanelZoomClass = GuidedPanelZoomClass.Standard,
): Float {
    if (!pageWidthPx.isFinite() || !pageHeightPx.isFinite() || pageWidthPx <= 0f || pageHeightPx <= 0f ||
        !viewportWidthPx.isFinite() || !viewportHeightPx.isFinite() || viewportWidthPx <= 0f || viewportHeightPx <= 0f ||
        !panel.width.isFinite() || !panel.height.isFinite() || panel.width <= 0f || panel.height <= 0f
    ) return 1f
    val widthFit = viewportWidthPx / (pageWidthPx * panel.width).coerceAtLeast(1f)
    val heightFit = viewportHeightPx / (pageHeightPx * panel.height).coerceAtLeast(1f)
    val containScale = min(widthFit, heightFit)
    if (!containScale.isFinite() || containScale <= 0f) return 1f
    return min(containScale * GUIDED_PANEL_FILL, guidedPanelZoomCap(zoomClass))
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
    val zoomClass: GuidedPanelZoomClass,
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
    zoomClass: GuidedPanelZoomClass = GuidedPanelZoomClass.Standard,
): GuidedPanelCamera {
    val scale = guidedPanelScale(panel, pageWidthPx, pageHeightPx, viewportWidthPx, viewportHeightPx, zoomClass)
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
        zoomClass = zoomClass,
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
/** Leave a 3% safety margin after contain-fitting the complete required frame. */
private const val GUIDED_PANEL_FILL = 0.94f
internal const val GUIDED_PANEL_MIN_SCALE = 0.0001f
internal const val GUIDED_PANEL_STANDARD_MAX_SCALE = 1.5f
internal const val GUIDED_PANEL_SMALL_TEXT_MAX_SCALE = 2f
internal const val GUIDED_PANEL_SPECIAL_MAX_SCALE = 2.5f
/** Compatibility ceiling for a special spread; ordinary panels use the 1.5x class cap. */
internal const val GUIDED_PANEL_MAX_SCALE = GUIDED_PANEL_SPECIAL_MAX_SCALE
internal const val GUIDED_PANEL_MIN_VIEWPORT_ADVANCE = 0.25f
private const val GUIDED_PANEL_MERGE_MAX_SCALE_RATIO = 1.2f
