package com.lume.app.ui.screens

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.TextButton
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.DisposableEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import coil3.size.Dimension
import coil3.size.Size
import com.lume.app.domain.pageData
import com.lume.app.domain.page.PageRect
import kotlin.math.roundToInt
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.lume.app.R
import com.lume.app.domain.ComicPage
import com.lume.app.ui.theme.AppColors
import com.lume.app.ui.theme.Motion
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// One webtoon page: loading, errors, retry, very tall strips, and sharp detail while zoomed;
// plus the zoom shared by the whole webtoon list.

/** The webtoon list's zoom: [scale] around the viewport centre, then moved by [offset]. */
internal interface ReaderZoom {
    val scale: Float
    val offset: Offset
    val viewport: IntSize
    suspend fun animateCameraTo(
        targetScale: Float,
        targetOffset: Offset,
        animate: Boolean = true,
    )
}

private class ReaderZoomState : ReaderZoom {
    private val cameraAnimationMutex = Mutex()
    override var scale by mutableFloatStateOf(1f)
    override var offset by mutableStateOf(Offset.Zero)
    override var viewport by mutableStateOf(IntSize.Zero)

    override suspend fun animateCameraTo(
        targetScale: Float,
        targetOffset: Offset,
        animate: Boolean,
    ) {
        cameraAnimationMutex.withLock {
            val fromScale = scale
            val fromOffset = offset
            val toScale = targetScale.coerceIn(GUIDED_PANEL_MIN_SCALE, GUIDED_PANEL_MAX_SCALE)
            // Guided framing is allowed to translate beyond the regular pinch clamp: the panel mask
            // hides the surrounding page, so aligning the selected frame cannot expose blank corners.
            val toOffset = targetOffset
            androidx.compose.animation.core.animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = tween(if (animate) GUIDED_PANEL_CAMERA_ANIMATION_MS else 0, easing = Motion.EmphasizedDecelerate),
            ) { fraction, _ ->
                scale = fromScale + (toScale - fromScale) * fraction
                offset = fromOffset + (toOffset - fromOffset) * fraction
            }
        }
    }

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }

    fun clamp(raw: Offset, s: Float = scale): Offset {
        if (s <= 1.01f || viewport.width == 0 || viewport.height == 0) return Offset.Zero
        val maxX = viewport.width * (s - 1f) / 2f
        val maxY = viewport.height * (s - 1f) / 2f
        return Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
    }

    fun zoomBy(zoomChange: Float, focal: Offset) {
        // Slight amplification so pinch feels responsive without jumping.
        val amplified = 1f + (zoomChange - 1f) * 1.35f
        val old = scale
        val next = (old * amplified).coerceIn(1f, 5f)
        if (next <= 1.01f) {
            reset()
            return
        }
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        offset = if (old <= 1.01f) {
            (center - focal) * (next - 1f)
        } else {
            val ratio = next / old
            offset * ratio + (focal - center) * (1f - ratio)
        }
        scale = next
        offset = clamp(offset, next)
    }

    /** Read through this (not [scale]) in composition: it changes only when crossing 1x. */
    val isZoomed: Boolean by derivedStateOf { scale > 1.01f }

    /** Double tap: glide to [target] around [focal] (or back to 1x) instead of jumping. */
    suspend fun animateZoomTo(target: Float, focal: Offset) {
        val fromScale = scale
        val fromOffset = offset
        val toScale = target.coerceIn(1f, 5f)
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        val toOffset = when {
            toScale <= 1.01f -> Offset.Zero
            fromScale <= 1.01f -> clamp((center - focal) * (toScale - 1f), toScale)
            else -> {
                val ratio = toScale / fromScale
                clamp(fromOffset * ratio + (focal - center) * (1f - ratio), toScale)
            }
        }
        animate(0f, 1f, animationSpec = Motion.medium()) { t, _ ->
            scale = fromScale + (toScale - fromScale) * t
            offset = fromOffset + (toOffset - fromOffset) * t
        }
        if (toScale <= 1.01f) reset()
    }

    suspend fun toggleZoom(focal: Offset, target: Float = 2.5f) {
        animateZoomTo(if (scale > 1.1f) 1f else target, focal)
    }
}

@Composable
internal fun ReaderZoomFrame(
    zoomEnabled: Boolean,
    resetKey: Any?,
    /** A single tap at height y of a frame [Int] pixels tall. */
    onSingleTap: (Float, Int) -> Unit,
    modifier: Modifier = Modifier,
    /** A vertical swipe in guided mode: +1 advances, -1 goes back. */
    onGuidedSwipe: ((Int) -> Unit)? = null,
    content: @Composable (zoomModifier: Modifier, isZoomed: () -> Boolean, zoom: ReaderZoom) -> Unit,
) {
    val state = remember { ReaderZoomState() }
    val scope = rememberCoroutineScope()
    // The tap handler may change (settings); the gesture detector keeps running and calls the latest.
    val tap by androidx.compose.runtime.rememberUpdatedState(onSingleTap)
    val guidedSwipe by androidx.compose.runtime.rememberUpdatedState(onGuidedSwipe)

    LaunchedEffect(resetKey) { state.reset() }

    Box(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { state.viewport = it }
            // Keys must NOT include scale — restarting mid-pinch makes zoom weak/jerky.
            .pointerInput(zoomEnabled) {
                if (zoomEnabled) {
                    detectTapGestures(
                        onTap = { pos -> tap(pos.y, size.height) },
                        onDoubleTap = { pos -> scope.launch { state.toggleZoom(pos) } },
                    )
                } else {
                    // Without a double-tap handler a single tap fires at once (no ~300 ms wait).
                    detectTapGestures(onTap = { pos -> tap(pos.y, size.height) })
                }
            }
            .pointerInput(zoomEnabled) {
                if (zoomEnabled) detectPinchAndPan(state)
            }
            .pointerInput(onGuidedSwipe != null) {
                if (onGuidedSwipe != null) {
                    var distance = 0f
                    detectVerticalDragGestures(
                        onVerticalDrag = { change, amount ->
                            distance += amount
                            change.consume()
                        },
                        onDragEnd = {
                            guidedSwipeDelta(distance)?.let { guidedSwipe?.invoke(it) }
                            distance = 0f
                        },
                        onDragCancel = { distance = 0f },
                    )
                }
            },
    ) {
        // Scale and offset are read only inside graphicsLayer, so pinching redraws the layer
        // without recomposing the list underneath.
        content(Modifier.zoomLayer(state), { state.isZoomed }, state)
    }
}

/** Applies the zoom state to the layer; reads it only at draw time, so pinching never recomposes. */
private fun Modifier.zoomLayer(state: ReaderZoomState): Modifier = graphicsLayer {
    scaleX = state.scale
    scaleY = state.scale
    translationX = state.offset.x
    translationY = state.offset.y
    transformOrigin = TransformOrigin.Center
}

/** Two fingers zoom around their centre; one finger pans while zoomed in. */
private suspend fun PointerInputScope.detectPinchAndPan(state: ReaderZoomState) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        do {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            when {
                pressed.size >= 2 -> {
                    val zoomChange = event.calculateZoom()
                    val centroid = event.calculateCentroid(useCurrent = true)
                    if (kotlin.math.abs(zoomChange - 1f) > 0.001f) {
                        state.zoomBy(zoomChange, centroid)
                    }
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
                pressed.size == 1 && state.scale > 1.01f -> {
                    val change = pressed[0]
                    val pan = change.positionChange()
                    if (pan != Offset.Zero) {
                        state.offset = state.clamp(state.offset + pan)
                        change.consume()
                    }
                }
            }
        } while (event.changes.any { it.pressed })
    }
}

@Composable
internal fun ReaderPageImage(
    page: ComicPage,
    /** Width / height when known (from this session or saved progress); sizes the placeholder. */
    aspect: Float?,
    onAspect: (Float) -> Unit,
    /** Colour filter or e-ink matrix from the reader settings. */
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    /** While the list is zoomed in: the part of this page on screen, decoded again sharply. */
    detail: PageRect? = null,
    /** The list's zoom when [detail] was worked out. */
    detailScale: Float = 1f,
    /** Upscale the page on the GPU (reader setting). */
    enhance: Boolean = false,
    /** The list is zoomed in: an enhanced copy waits until the zoom ends before replacing the page. */
    zoomed: Boolean = false,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val container = LocalWindowInfo.current.containerSize
    // The enhanced copy replaces the page once it is ready; everything below loads from [url].
    val url = rememberEnhancedUrl(page.imageUrl, enhance, hold = zoomed)
    var attempt by remember(page.imageUrl) { mutableIntStateOf(0) }
    var failed by remember(page.imageUrl) { mutableStateOf(false) }
    var loading by remember(page.imageUrl) { mutableStateOf(true) }
    // Set when the decoded page is taller than one bitmap can be drawn; it is then redrawn as tiles.
    var tallCandidate by remember(url) { mutableStateOf(false) }
    var tall by remember(url) { mutableStateOf<TallSource?>(null) }
    var pageWidthPx by remember { mutableIntStateOf(0) }
    // The bitmap on screen, kept as the placeholder while the enhanced copy decodes (no flash).
    var shownKey by remember(page.imageUrl) { mutableStateOf<MemoryCache.Key?>(null) }
    val model = remember(url, attempt, container.width) {
        ImageRequest.Builder(context)
            .data(pageData(url))
            .placeholderMemoryCacheKey(shownKey)
            .crossfade(false)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            .apply {
                // A strip shown at full width has no height limit, so Coil would decode it at full
                // size. Cap it; a page still taller than that is redrawn as tiles below.
                if (container.width > 0) {
                    size(Size(Dimension.Pixels(container.width), Dimension.Pixels(MAX_DRAW_PX)))
                }
            }
            // A different key makes Coil treat a retry as a new request.
            .apply { if (attempt > 0) memoryCacheKeyExtra("attempt", attempt.toString()) }
            .build()
    }

    LaunchedEffect(tallCandidate, attempt, url) {
        if (!tallCandidate) return@LaunchedEffect
        val source = withContext(Dispatchers.IO) { openTallSource(context, url, container.width) }
        if (source != null) {
            tall = source
            loading = false
            onAspect(source.width.toFloat() / source.height)
        }
    }
    DisposableEffect(tall) {
        val source = tall
        onDispose { source?.decoder?.recycle() }
    }

    // Without a known height, reserve most of a screen so the list does not jump when pages arrive.
    val placeholderHeight = with(density) { (container.height * 0.7f).toDp() }.coerceAtLeast(240.dp)
    Box(
        modifier = Modifier
            .then(
                when {
                    // Real height before the bitmap arrives: nothing above the reading spot moves.
                    aspect != null -> Modifier.fillMaxWidth().aspectRatio(aspect)
                    // Never seen this page: reserve a typical height (also kept on error).
                    else -> Modifier.fillMaxWidth().heightIn(min = placeholderHeight)
                },
            )
            .onSizeChanged { pageWidthPx = it.width }
            .background(AppColors.textPrimary.copy(alpha = 0.07f)),
        contentAlignment = Alignment.Center,
    ) {
        val pageModifier = Modifier
            .fillMaxWidth()
            .then(if (aspect != null) Modifier.fillMaxSize() else Modifier)
        // The normal bitmap stays underneath a tall page's slices: each slice covers it once
        // decoded, so the page never blanks out while it is being swapped for the sharp version.
        AsyncImage(
            model = model,
            contentDescription = null,
            onLoading = { loading = true },
            onSuccess = { success ->
                failed = false
                loading = false
                shownKey = success.result.memoryCacheKey
                val size = success.painter.intrinsicSize
                if (size.isSpecified && size.width > 0f && size.height > 0f) {
                    onAspect(size.width / size.height)
                    // The decoded strip is shrunk to fit the height cap, so judge by its shape.
                    if (isTallAtWidth(size.width, size.height, container.width)) tallCandidate = true
                }
            },
            onError = { failed = true; loading = false },
            modifier = pageModifier,
            contentScale = ContentScale.FillWidth,
            colorFilter = colorFilter,
        )
        tall?.let { TiledPage(it, colorFilter, pageModifier) }
        if (detail != null && !loading && !failed && pageWidthPx > 0) {
            PageDetail(url, detail, (pageWidthPx * detailScale).roundToInt(), colorFilter)
        }
        if (loading && !failed) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                color = AppColors.accent,
                strokeWidth = 3.dp,
            )
        }
        if (failed) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.page_load_failed), color = AppColors.textSecondary, fontSize = 13.sp)
                TextButton(onClick = { failed = false; attempt++ }) {
                    Text(stringResource(R.string.action_retry), color = AppColors.accentText)
                }
            }
        }
    }
}
