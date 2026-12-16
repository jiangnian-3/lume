package com.lume.app.ui.screens

import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.lume.app.R
import com.lume.app.domain.pageData
import com.lume.app.domain.ComicPage
import com.lume.app.domain.page.PageFit
import com.lume.app.domain.page.PageRect
import com.lume.app.ui.components.placedAt
import com.lume.app.ui.theme.AppColors
import me.saket.telephoto.ExperimentalTelephotoApi
import me.saket.telephoto.zoomable.DoubleClickToZoomListener
import me.saket.telephoto.zoomable.EnabledZoomGestures
import me.saket.telephoto.zoomable.ZoomableState
import me.saket.telephoto.zoomable.Viewport
import me.saket.telephoto.zoomable.spatial.CoordinateSpace
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.zoomable
import kotlin.math.abs
import kotlin.math.roundToInt

// Pages in the paged modes: subsampled decoding and sharp zoom (Telephoto), a region of the page
// (cropped borders, one half of a wide page) filling the screen, two-page spreads, loading and retry.

/** Double tap zooms to this factor of the page's own size (or the fitted size, if larger). */
private const val DOUBLE_TAP_ZOOM = 2.5f

/** Pinch zoom limit, as in the webtoon reader. */
internal const val PAGED_MAX_ZOOM = 5f

/** The rectangle of a page that [part] shows; null for the whole page. */
internal fun PagePart.region(): PageRect? = when (this) {
    PagePart.Whole -> null
    PagePart.LeftHalf -> PageRect(0f, 0f, 0.5f, 1f)
    PagePart.RightHalf -> PageRect(0.5f, 0f, 1f, 1f)
}

/** Load state of one page image, with a request that starts over on retry. */
private class PageLoad {
    var attempt by mutableIntStateOf(0)
    var failed by mutableStateOf(false)
    var loading by mutableStateOf(true)

    /** The bitmap on screen, kept as the placeholder while an enhanced copy decodes. */
    var shownKey: MemoryCache.Key? = null
}

@Composable
private fun rememberPageRequest(
    page: ComicPage,
    enhance: Boolean = false,
    zoomed: Boolean = false,
    onAspect: (Float) -> Unit,
): Pair<ImageRequest, PageLoad> {
    val context = LocalContext.current
    val load = remember(page.imageUrl) { PageLoad() }
    val aspectCallback by rememberUpdatedState(onAspect)
    // The enhanced copy replaces the page once it is ready (and the page isn't zoomed in).
    val url = rememberEnhancedUrl(page.imageUrl, enhance, hold = zoomed)
    val request = remember(url, load.attempt) {
        ImageRequest.Builder(context)
            .data(pageData(url))
            .placeholderMemoryCacheKey(load.shownKey)
            .crossfade(false)
            // A different key makes Coil treat a retry as a new request.
            .apply { if (load.attempt > 0) memoryCacheKeyExtra("attempt", load.attempt.toString()) }
            .listener(
                onStart = {
                    load.loading = true
                    Log.d("PagedImageLoad", "start key=${page.imageUrl.hashCode()} attempt=${load.attempt}")
                },
                onSuccess = { _, result ->
                    load.failed = false
                    load.loading = false
                    load.shownKey = result.memoryCacheKey
                    val image = result.image
                    Log.d("PagedImageLoad", "success key=${page.imageUrl.hashCode()} attempt=${load.attempt} size=${image.width}x${image.height}")
                    if (image.width > 0 && image.height > 0) aspectCallback(image.width.toFloat() / image.height)
                },
                onError = { _, result ->
                    load.failed = true
                    load.loading = false
                    Log.e("PagedImageLoad", "error key=${page.imageUrl.hashCode()} attempt=${load.attempt} type=${result.throwable::class.simpleName}")
                },
            )
            .build()
    }
    return request to load
}

/** Spinner while loading; message and Retry on failure. */
@Composable
private fun PageLoadOverlay(load: PageLoad) {
    if (load.loading && !load.failed) {
        CircularProgressIndicator(modifier = Modifier.size(28.dp), color = AppColors.accent, strokeWidth = 3.dp)
    }
    if (load.failed) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.page_load_failed), color = AppColors.textSecondary, fontSize = 13.sp)
            TextButton(onClick = { load.failed = false; load.attempt++ }) {
                Text(stringResource(R.string.action_retry), color = AppColors.accentText)
            }
        }
    }
}

@Composable
internal fun PagedPageImage(
    page: ComicPage,
    /** Width / height when known; needed to place a [region]. */
    aspect: Float?,
    onAspect: (Float) -> Unit,
    /** The part of the page to fill the screen with (crop, half page); null = the whole page. */
    region: PageRect?,
    /** Pinch and double-tap zoom with sharp detail; off = instant single taps, no zoom. */
    zoomEnabled: Boolean,
    /** Guided panel view moves [zoomState] even when the zoom gestures are off. */
    guided: Boolean,
    /** Guided view: the panel in focus (fractions of the page); the rest is covered. */
    highlight: PageRect?,
    /** Background used outside the selected panel, hiding adjacent frames completely. */
    panelBackdrop: Color,
    /** The transition may be disabled for e-ink. */
    instantDim: Boolean,
    /** The page's zoom, hoisted so guided panel view can move it. */
    zoomState: ZoomableState,
    /** Single tap at (x, viewport width). */
    onTap: (Float, Int) -> Unit,
    colorFilter: ColorFilter?,
    /** Upscale the page on the GPU when it is low-resolution (reader setting). */
    enhance: Boolean = false,
) {
    val zoomed by remember(zoomState) { derivedStateOf { (zoomState.zoomFraction ?: 0f) > 0.01f } }
    val (request, load) = rememberPageRequest(page, enhance, zoomed, onAspect)
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        val density = LocalDensity.current
        val viewportW = with(density) { maxWidth.toPx() }
        val viewportH = with(density) { maxHeight.toPx() }
        val placement = if (region != null && aspect != null) PageFit.placeRegion(viewportW, viewportH, aspect, region) else null
        val shift = placement?.left ?: 0f
        val scale = if (placement != null) ContentScale.FillBounds else ContentScale.Fit
        if (zoomEnabled || guided) {
            ZoomableAsyncImage(
                model = request,
                contentDescription = null,
                state = rememberZoomableImageState(zoomState),
                modifier = Modifier.placedAt(placement),
                gestures = if (zoomEnabled) EnabledZoomGestures.ZoomAndPan else EnabledZoomGestures.None,
                colorFilter = colorFilter,
                contentScale = scale,
                onClick = { offset -> onTap(offset.x + shift, viewportW.roundToInt()) },
                onDoubleClick = if (zoomEnabled) {
                    DoubleClickToZoomListener.cycle(maxZoomFactor = DOUBLE_TAP_ZOOM)
                } else {
                    DoubleClickToZoomListener { _, _ -> }
                },
            )
            if (guided) PanelSpotlight(zoomState, highlight, panelBackdrop, instantDim)
        } else {
            // No zoom: a plain image, and single taps fire at once (no wait for a double tap).
            val currentTap by rememberUpdatedState(onTap)
            AsyncImage(
                model = request,
                contentDescription = null,
                modifier = Modifier
                    .placedAt(placement)
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { o -> currentTap(o.x + shift, viewportW.roundToInt()) })
                    },
                contentScale = scale,
                colorFilter = colorFilter,
            )
        }
        PageLoadOverlay(load)
    }
}

/**
 * Covers everything outside [panel] with the reader backdrop, hiding adjacent frames. The hole
 * follows the page's live zoom and pan and draws without intercepting taps.
 */
internal fun panelBoundsInViewport(panel: PageRect, imageBounds: Rect): Rect = Rect(
    left = imageBounds.left + panel.left * imageBounds.width,
    top = imageBounds.top + panel.top * imageBounds.height,
    right = imageBounds.left + panel.right * imageBounds.width,
    bottom = imageBounds.top + panel.bottom * imageBounds.height,
)

/**
 * Telephoto's focal-point pan-only path requires bit-identical zoom values. A few Float ulps
 * between neighboring stops can otherwise suppress the pan while leaving the new aperture off-screen.
 */
internal fun guidedPanelZoomIsUnchanged(targetScale: Float, currentScale: Float): Boolean {
    if (!targetScale.isFinite() || !currentScale.isFinite() || targetScale <= 0f || currentScale <= 0f) return false
    val tolerance = maxOf(abs(targetScale), abs(currentScale)) * GUIDED_PANEL_SCALE_EPSILON
    return abs(targetScale - currentScale) <= tolerance
}

/** The viewport-space pan that centers [panel] using its current transformed page bounds. */
internal fun guidedPanelPanDelta(panel: PageRect, imageBounds: Rect, viewport: Size): Offset? {
    if (imageBounds.isEmpty || !viewport.width.isFinite() || !viewport.height.isFinite() ||
        viewport.width <= 0f || viewport.height <= 0f
    ) return null
    val frame = panelBoundsInViewport(panel, imageBounds)
    if (frame.isEmpty) return null
    return Offset(viewport.width / 2f - frame.center.x, viewport.height / 2f - frame.center.y)
}

private const val GUIDED_PANEL_SCALE_EPSILON = 0.0001f

/** The four disjoint scrim rectangles around a clipped spotlight aperture. */
internal fun panelSpotlightScrimRects(cut: Rect, viewport: Size): List<Rect> {
    if (viewport.width <= 0f || viewport.height <= 0f) return emptyList()
    val left = cut.left.coerceIn(0f, viewport.width)
    val top = cut.top.coerceIn(0f, viewport.height)
    val right = cut.right.coerceIn(left, viewport.width)
    val bottom = cut.bottom.coerceIn(top, viewport.height)
    return listOf(
        Rect(0f, 0f, viewport.width, top),
        Rect(0f, bottom, viewport.width, viewport.height),
        Rect(0f, top, left, bottom),
        Rect(right, top, viewport.width, bottom),
    ).filterNot(Rect::isEmpty)
}

/**
 * Covers the full page outside [panel] with the reader backdrop. The full, unclipped Telephoto
 * content bounds are required: the clipped legacy bounds shift the spotlight after zoom and can
 * dim the selected frame itself. An opaque backdrop also prevents adjacent panels from peeking.
 */
@OptIn(ExperimentalTelephotoApi::class)
@Composable
private fun PanelSpotlight(
    zoomState: ZoomableState,
    panel: PageRect?,
    backdrop: Color,
    instant: Boolean,
) {
    val strength by animateFloatAsState(
        targetValue = if (panel != null) 1f else 0f,
        animationSpec = if (instant) snap() else tween(SPOTLIGHT_FADE_MS),
        label = "panelSpotlight",
    )
    // The last panel remains the hole while the backdrop fades out.
    val last = remember { arrayOfNulls<PageRect>(1) }
    if (panel != null) last[0] = panel
    val hole = panel ?: last[0]
    val padding = with(LocalDensity.current) { SPOTLIGHT_PADDING.toPx() }
    val lastDebugSnapshot = remember { arrayOfNulls<String>(1) }
    Canvas(Modifier.fillMaxSize()) {
        if (strength <= 0f || hole == null) return@Canvas
        val page = with(zoomState.coordinateSystem) {
            contentBounds(clipToViewport = false).rectIn(CoordinateSpace.Viewport)
        }
        if (page.isEmpty) return@Canvas
        val cut = panelBoundsInViewport(hole, page).let { frame ->
            Rect(
                frame.left - padding,
                frame.top - padding,
                frame.right + padding,
                frame.bottom + padding,
            )
        }
        val scrimColor = backdrop.copy(alpha = strength)
        panelSpotlightScrimRects(cut, size).forEach { rect ->
            drawRect(scrimColor, topLeft = rect.topLeft, size = rect.size)
        }
        if (!zoomState.isAnimationRunning && strength >= 0.99f) {
            val transform = zoomState.contentTransformation
            val snapshot = "page=$page hole=$hole cut=$cut viewport=$size scale=${transform.scale} offset=${transform.offset} content=${transform.contentSize}"
            if (lastDebugSnapshot[0] != snapshot) {
                Log.d("PanelSpotlight", snapshot)
                lastDebugSnapshot[0] = snapshot
            }
        }
    }
}

/** Duration for the selected-panel outline transition. */
private const val SPOTLIGHT_FADE_MS = 220
private val SPOTLIGHT_PADDING = 4.dp

/**
 * Two pages side by side with one shared zoom: [first] on the reading side ([rightToLeft]: first
 * on the right), the pair meeting in the middle. Spread pages are plain bitmaps (no subsampling):
 * each is at most half the screen wide.
 */
@Composable
internal fun SpreadPages(
    first: ComicPage,
    second: ComicPage?,
    rightToLeft: Boolean,
    zoomEnabled: Boolean,
    zoomState: ZoomableState,
    onAspect: (ComicPage, Float) -> Unit,
    onTap: (Float, Int) -> Unit,
    colorFilter: ColorFilter?,
) {
    var width by remember { mutableIntStateOf(0) }
    Row(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { width = it.width }
            .zoomable(
                state = zoomState,
                gestures = if (zoomEnabled) EnabledZoomGestures.ZoomAndPan else EnabledZoomGestures.None,
                onClick = { offset -> onTap(offset.x, width) },
                onDoubleClick = if (zoomEnabled) DoubleClickToZoomListener.cycle(maxZoomFactor = DOUBLE_TAP_ZOOM) else null,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (second == null) {
            SpreadPage(first, Alignment.Center, onAspect, colorFilter, Modifier.fillMaxSize())
        } else {
            val left = if (rightToLeft) second else first
            val right = if (rightToLeft) first else second
            SpreadPage(left, Alignment.CenterEnd, onAspect, colorFilter, Modifier.weight(1f).fillMaxSize())
            SpreadPage(right, Alignment.CenterStart, onAspect, colorFilter, Modifier.weight(1f).fillMaxSize())
        }
    }
}

@Composable
private fun SpreadPage(
    page: ComicPage,
    alignment: Alignment,
    onAspect: (ComicPage, Float) -> Unit,
    colorFilter: ColorFilter?,
    modifier: Modifier,
) {
    val (request, load) = rememberPageRequest(page) { onAspect(page, it) }
    Box(modifier, contentAlignment = Alignment.Center) {
        AsyncImage(
            model = request,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
            alignment = alignment,
            colorFilter = colorFilter,
        )
        PageLoadOverlay(load)
    }
}
