package com.lume.app.ui.screens

import com.lume.app.domain.page.PageRect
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
internal fun orderedWebtoonPanels(panels: List<PageRect>): List<PageRect> = panels
    .filter { it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() && it.width > 0f && it.height > 0f }
    .sortedWith(compareBy<PageRect> { it.top }.thenBy { it.left }.thenBy { it.bottom })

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
    if (ordered.size <= 1) return fallbackPanelRects(pageHeightPx, viewportHeightPx)
    return ordered.flatMap { panel ->
        if (panel.height * pageHeightPx > viewportHeightPx * WEBTOON_PANEL_VIEWPORT_FRACTION) {
            fallbackPanelRects(pageHeightPx, viewportHeightPx, panel.top, panel.bottom)
                .map { it.copy(left = panel.left, right = panel.right) }
        } else {
            listOf(panel)
        }
    }.sortedWith(compareBy<PageRect> { it.top }.thenBy { it.left })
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
