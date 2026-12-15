package com.lume.app.ui.screens

import com.lume.app.domain.page.PageRect
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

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
 * Screen-height slices for a full-bleed strip or an unusually tall detected band. Neighboring
 * slices overlap slightly so text near a boundary is never lost between camera stops.
 */
internal fun fallbackPanelRects(
    pageHeightPx: Float,
    viewportHeightPx: Float,
    start: Float = 0f,
    end: Float = 1f,
    overlap: Float = WEBTOON_PANEL_OVERLAP,
): List<PageRect> {
    if (!pageHeightPx.isFinite() || pageHeightPx <= 0f || viewportHeightPx <= 0f) return listOf(PageRect.Full)
    val top = start.coerceIn(0f, 1f)
    val bottom = end.coerceIn(top, 1f)
    val spanPx = (bottom - top) * pageHeightPx
    val slicePx = min(spanPx, viewportHeightPx * WEBTOON_PANEL_VIEWPORT_FRACTION)
    if (slicePx <= 0f || spanPx <= slicePx) return listOf(PageRect(0f, top, 1f, bottom))
    val sliceFraction = slicePx / pageHeightPx
    val step = sliceFraction * (1f - overlap.coerceIn(0f, 0.4f))
    val count = ceil(((bottom - top - sliceFraction) / step).toDouble()).toInt()
    val lastStart = bottom - sliceFraction
    return (0..count).map { index ->
        val sliceTop = min(top + index * step, lastStart)
        PageRect(0f, sliceTop, 1f, min(sliceTop + sliceFraction, bottom))
    }.distinctBy { it.top to it.bottom }
}

/**
 * Build a readable camera sequence from detected vertical bands, splitting bands taller than one
 * screen. If detection returned no useful split, use overlapping viewport-height fallbacks.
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
        val needsFallback = wholePage || panel.height * pageHeightPx > viewportHeightPx * WEBTOON_PANEL_VIEWPORT_FRACTION
        return if (needsFallback) {
            fallbackPanelRects(pageHeightPx, viewportHeightPx, panel.top, panel.bottom)
                .map { it.copy(left = panel.left, right = panel.right) }
        } else {
            listOf(panel)
        }
    }
    return ordered.flatMap { panel ->
        if (panel.height * pageHeightPx > viewportHeightPx * WEBTOON_PANEL_VIEWPORT_FRACTION) {
            fallbackPanelRects(pageHeightPx, viewportHeightPx, panel.top, panel.bottom)
                .map { it.copy(left = panel.left, right = panel.right) }
        } else {
            listOf(panel)
        }
    }.sortedWith(compareBy<PageRect> { it.top }.thenBy { it.left })
}

/** Scale needed to contain one detected panel, with a small breathing margin around its frame. */
internal fun guidedPanelScale(
    panel: PageRect,
    pageWidthPx: Float,
    pageHeightPx: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
): Float {
    if (!pageWidthPx.isFinite() || !pageHeightPx.isFinite() || pageWidthPx <= 0f || pageHeightPx <= 0f ||
        !viewportWidthPx.isFinite() || !viewportHeightPx.isFinite() || viewportWidthPx <= 0f || viewportHeightPx <= 0f
    ) return 1f
    val widthFit = viewportWidthPx / (pageWidthPx * panel.width).coerceAtLeast(1f)
    val heightFit = viewportHeightPx / (pageHeightPx * panel.height).coerceAtLeast(1f)
    return (min(widthFit, heightFit) * GUIDED_PANEL_FILL).coerceIn(1f, 4.5f)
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
private const val GUIDED_PANEL_FILL = 0.94f
