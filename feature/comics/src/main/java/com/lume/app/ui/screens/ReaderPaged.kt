package com.lume.app.ui.screens

import android.util.Log
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import com.lume.app.LocalAppContainer
import com.lume.app.data.page.PageLayout
import com.lume.app.data.prefs.ReaderSettings
import com.lume.app.ui.components.TapZone
import com.lume.app.ui.components.tapZoneOf
import com.lume.app.domain.ReaderMode
import com.lume.app.domain.page.PageFit
import com.lume.app.domain.page.PageRect
import com.lume.app.domain.page.PanelOrder
import com.lume.app.ui.theme.Motion
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import me.saket.telephoto.ExperimentalTelephotoApi
import me.saket.telephoto.zoomable.ZoomFocalPoint
import me.saket.telephoto.zoomable.ZoomSpec
import me.saket.telephoto.zoomable.ZoomableState
import me.saket.telephoto.zoomable.ZoomableContent
import me.saket.telephoto.zoomable.Viewport
import me.saket.telephoto.zoomable.rememberZoomableState
import me.saket.telephoto.zoomable.spatial.CoordinateSpace
import me.saket.telephoto.zoomable.spatial.SpatialOffset
import kotlin.coroutines.cancellation.CancellationException

// Guided camera moves use a short decelerating tween; the easing stays monotone (no spring overshoot).
internal const val GUIDED_PANEL_CAMERA_ANIMATION_MS = 220

/** Guided view on one strip item: the panel shown (index in reading order) and its rectangle. */
private data class PanelStep(val panel: Int, val rect: PageRect)

/**
 * Runs one page turn. An animation in it that a gesture or another animation cuts short throws
 * [CancellationException]; that ends this turn only, not the collector of all later turns.
 */
private suspend inline fun interruptible(block: () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        // Rethrown only when the reader itself is going away.
        currentCoroutineContext().ensureActive()
    }
}

@Composable
internal fun PagedReader(
    vm: ReaderViewModel,
    pageTurns: MutableSharedFlow<Int>,
    pageSeeks: MutableSharedFlow<Int>,
    colorFilter: ColorFilter?,
    readerBg: Color,
    onToggleChrome: () -> Unit,
    onUserScroll: () -> Unit,
    onEdge: (forward: Boolean) -> Unit,
) {
    val settings = vm.settings
    val analyzer = LocalAppContainer.current.pageAnalyzer
    val session = remember { vm.session }
    val pagerState = remember {
        PagerState(currentPage = stripIndexOf(vm.strip, vm.anchor).coerceAtLeast(0)) { vm.strip.size.coerceAtLeast(1) }
    }
    val rtl = settings.mode == ReaderMode.Rtl
    /** Zoom of each composed pager page by strip item key, for guided panel view. */
    val zoomStates = remember { HashMap<String, ZoomableState>() }
    /** Guided view: the panel shown on each strip item (by key); none = the whole page. */
    val steps = remember { mutableStateMapOf<String, PanelStep>() }

    // Split pages or spreads changed under the pager: stay on the page that was on screen.
    LaunchedEffect(pagerState) {
        snapshotFlow { vm.strip }
            .distinctUntilChanged()
            .collect { strip ->
                val wanted = stripIndexOf(strip, vm.anchor)
                if (wanted >= 0 && wanted != pagerState.currentPage && !pagerState.isScrollInProgress) {
                    pagerState.scrollToPage(wanted)
                }
            }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage to vm.strip }
            .distinctUntilChanged()
            .collect { (page, strip) ->
                val anchor = anchorAt(strip, page) ?: return@collect
                val finished = when (val item = strip.getOrNull(page)) {
                    is ReaderStripItem.Page ->
                        if (item.indexInChapter == item.chapterPageCount - 1 && (item.part == PagePart.Whole || item.secondPart)) {
                            setOf(item.chapter.id)
                        } else {
                            emptySet()
                        }
                    is ReaderStripItem.Spread ->
                        if (item.lastIndexInChapter == item.first.chapterPageCount - 1) setOf(item.chapter.id) else emptySet()
                    is ReaderStripItem.Divider -> setOf(item.previous.id)
                    null -> emptySet()
                }
                vm.onPosition(session, anchor, finished, page, page)
            }
    }
    // Guided view: a page left behind (by a tap or a swipe) starts whole when it comes back, and
    // a page arriving with no panel step shows whole even if its zoom was kept (the zoom state
    // outlives the step: seekbar jumps, pages recomposed off screen, rotation).
    LaunchedEffect(pagerState) {
        var shown: String? = null
        snapshotFlow { vm.strip.getOrNull(pagerState.settledPage)?.key() }
            .distinctUntilChanged()
            .collect { key ->
                val left = shown
                shown = key
                val guided = vm.settings.guidedPanels
                if (left != null && left != key) {
                    steps.remove(left)
                    if (guided) zoomStates[left]?.let { interruptible { it.resetGuidedPageView() } }
                }
                if (guided && key != null && steps[key] == null) {
                    zoomStates[key]?.let { interruptible { it.resetGuidedPageView() } }
                }
            }
    }
    val chromeHider = rememberChromeHider(settings.immersive, onUserScroll)
    LaunchedEffect(pagerState) {
        pageTurns.collect { delta ->
            onUserScroll()
            interruptible {
                val current = pagerState.currentPage
                val key = vm.strip.getOrNull(current)?.key()
                // Guided view: step through the panels of this page before turning it.
                if (vm.settings.guidedPanels && key != null) {
                    val moved = stepPanel(vm, analyzer, current, key, delta, zoomStates[key], steps, animate = !vm.settings.eInk)
                    if (moved) return@interruptible
                }
                val wanted = current + delta
                val target = wanted.coerceIn(0, pagerState.pageCount - 1)
                if (target != wanted) onEdge(delta > 0)
                if (key != null && vm.settings.guidedPanels) {
                    steps.remove(key)
                    zoomStates[key]?.resetGuidedPageView()
                }
                if (vm.settings.eInk) pagerState.scrollToPage(target) else pagerState.animateScrollToPage(target)
            }
        }
    }
    LaunchedEffect(pagerState) {
        pageSeeks.collect { page ->
            val index = stripIndexOf(vm.strip, vm.currentChapterId, page)
            if (index >= 0) pagerState.scrollToPage(index)
        }
    }
    val edgeNotifier = rememberEdgeNotifier(
        horizontal = true,
        forwardIsNegative = !rtl,
        canForward = { pagerState.canScrollForward },
        canBackward = { pagerState.canScrollBackward },
        onEdge = onEdge,
    )
    val onPagerTap: (Float, Int) -> Unit = { x, width ->
        val zone = when (tapZoneOf(x, width.toFloat(), vm.settings.tapZones)) {
            TapZone.Previous -> -1
            TapZone.Next -> 1
            TapZone.Menu -> 0
        }
        // In RTL the left side is "forward".
        if (zone == 0) onToggleChrome() else pageTurns.tryEmit(if (rtl) -zone else zone)
    }
    val tap by rememberUpdatedState(onPagerTap)
    HorizontalPager(
        state = pagerState,
        reverseLayout = rtl,
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(chromeHider)
            .nestedScroll(edgeNotifier),
        key = { index -> vm.strip.getOrNull(index)?.key() ?: index },
    ) { index ->
        val zoom = rememberZoomableState(
            ZoomSpec(
                maxZoomFactor = PAGED_MAX_ZOOM,
                minZoomFactor = if (settings.guidedPanels) GUIDED_PANEL_MIN_SCALE else 1f,
            ),
        )
        val itemKey = vm.strip.getOrNull(index)?.key()
        DisposableEffect(itemKey, zoom) {
            if (itemKey != null) zoomStates[itemKey] = zoom
            onDispose { if (itemKey != null && zoomStates[itemKey] === zoom) zoomStates.remove(itemKey) }
        }
        when (val item = vm.strip.getOrNull(index)) {
            is ReaderStripItem.Page -> {
                val aspect = vm.aspectOf(item.chapter.id, item.indexInChapter)
                val wantLayout = aspect != null && (settings.cropBorders || settings.guidedPanels)
                val layout by produceState(analyzer.cached(item.page.imageUrl), item.page.imageUrl, wantLayout) {
                    if (wantLayout && value == null) value = analyzer.analyze(item.page.imageUrl)
                }
                PagedPageImage(
                    page = item.page,
                    aspect = aspect,
                    onAspect = { vm.reportAspect(item.chapter.id, item.indexInChapter, it) },
                    region = pageRegion(item, layout, settings.cropBorders, settings.guidedPanels),
                    zoomEnabled = settings.doubleTapZoom,
                    guided = settings.guidedPanels,
                    highlight = if (settings.guidedPanels && itemKey != null) steps[itemKey]?.rect else null,
                    panelBackdrop = readerBg,
                    instantDim = settings.eInk,
                    zoomState = zoom,
                    onTap = { x, w -> tap(x, w) },
                    colorFilter = colorFilter,
                    enhance = settings.enhancePages,
                )
            }
            is ReaderStripItem.Spread -> SpreadPages(
                first = item.first.page,
                second = item.second?.page,
                rightToLeft = rtl,
                zoomEnabled = settings.doubleTapZoom,
                zoomState = zoom,
                onAspect = { page, aspect ->
                    val p = if (page == item.first.page) item.first else item.second ?: item.first
                    vm.reportAspect(p.chapter.id, p.indexInChapter, aspect)
                },
                onTap = { x, w -> tap(x, w) },
                colorFilter = colorFilter,
            )
            is ReaderStripItem.Divider -> Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures(onTap = { o -> tap(o.x, size.width) }) },
            ) {
                ChapterDividerBand(title = item.chapter.title, fillViewport = true)
            }
            null -> Box(Modifier.fillMaxSize())
        }
    }
}

/**
 * The part of a page that fills the screen: half of a split page, and its content without the
 * border when cropping. Guided view shows whole pages uncropped, so panels line up with the screen.
 */
private fun pageRegion(item: ReaderStripItem.Page, layout: PageLayout?, crop: Boolean, guided: Boolean): PageRect? {
    val half = item.part.region()
    if (guided && half == null) return null
    val bounds = if (crop) layout?.contentBounds else null
    return when {
        half != null && bounds != null -> PageFit.intersect(half, bounds) ?: half
        else -> half ?: bounds
    }
}

/**
 * Moves guided view one panel by [delta] on strip item [index] (key [key]). Each page goes whole
 * page, then its panels in reading order; true when it moved, false when the page should turn.
 * The step is recorded before the zoom animates, so a cut-short animation leaves it consistent.
 */
@OptIn(ExperimentalTelephotoApi::class)
private suspend fun stepPanel(
    vm: ReaderViewModel,
    analyzer: com.lume.app.data.page.PageAnalyzer,
    index: Int,
    key: String,
    delta: Int,
    zoom: ZoomableState?,
    steps: MutableMap<String, PanelStep>,
    animate: Boolean,
): Boolean {
    val item = vm.strip.getOrNull(index) as? ReaderStripItem.Page ?: return false
    if (item.part != PagePart.Whole || zoom == null) return false
    // Panel order is the reader's choice, apart from the page-turn direction.
    val order = if (vm.settings.panelOrder == ReaderSettings.PANELS_LTR) PanelOrder.LeftToRight else PanelOrder.RightToLeft
    val layout = analyzer.cached(item.page.imageUrl) ?: return false
    val panels = layout.requiredBounds(order)
    if (panels.size <= 1) return false
    val viewport = zoom.coordinateSystem.viewportSize
    val content = zoom.contentTransformation.contentSize
    val stops = guidedPanelStops(
        panels = panels,
        pageAspect = layout.aspect,
        viewportWidthPx = viewport.width,
        viewportHeightPx = viewport.height,
        order = order,
    )
    // One stop (or no measured split): the page is its own panel.
    if (stops.size <= 1) return false
    val current = steps[key]?.panel ?: -1
    val next = current + delta
    return when {
        next in stops.indices -> {
            // The target is already expressed in this page's normalized coordinate space.
            val panel = stops[next]
            val move = zoom.panelMove(panel) ?: return false
            steps[key] = PanelStep(next, panel)
            val transformation = zoom.contentTransformation
            val imageBounds = with(zoom.coordinateSystem) {
                contentBounds(clipToViewport = false).rectIn(CoordinateSpace.Viewport)
            }
            // Telephoto's moveToViewportCenter can pan at an unchanged zoom only when its Float
            // zoom values are exactly equal. Slices of one wide panel can differ by a few ulps,
            // so explicitly pan for a near-equal scale to avoid leaving the next stop off-screen.
            val panDelta = if (guidedPanelZoomIsUnchanged(move.first, transformation.scale.scaleX)) {
                guidedPanelPanDelta(panel, imageBounds, viewport)
            } else {
                null
            }
            val zoomClass = GuidedPanelZoomClass.Standard
            val targetCenterX = (panel.left + panel.right) * 0.5f * content.width
            val targetCenterY = (panel.top + panel.bottom) * 0.5f * content.height
            Log.d(
                "GuidedPanelCamera",
                "mode=paged page=$index stop=${next + 1}/${stops.size} panel=$panel required=$panel zoomClass=${zoomClass.name.lowercase()} center=${targetCenterX},${targetCenterY} scale=${move.first} currentScale=${transformation.scale.scaleX} panOnly=${panDelta != null} content=$content viewport=$viewport",
            )
            if (panDelta != null) {
                if (animate) {
                    zoom.panBy(
                        panDelta,
                        animationSpec = tween(GUIDED_PANEL_CAMERA_ANIMATION_MS, easing = Motion.EmphasizedDecelerate),
                    )
                } else {
                    zoom.panBy(panDelta, animationSpec = snap())
                }
            } else if (animate) {
                zoom.zoomTo(
                    move.first,
                    move.second,
                    animationSpec = tween(GUIDED_PANEL_CAMERA_ANIMATION_MS, easing = Motion.EmphasizedDecelerate),
                )
            } else {
                zoom.zoomTo(move.first, move.second, animationSpec = snap())
            }
            true
        }
        next == -1 -> {
            steps.remove(key)
            if (animate) zoom.resetGuidedPageView(animate = true) else zoom.resetGuidedPageView()
            true
        }
        else -> {
            steps.remove(key)
            false
        }
    }
}

/** Zoom relative to the page's pixels while keeping the selected panel's crop bounded. */
@OptIn(ExperimentalTelephotoApi::class)
private fun ZoomableState.panelMove(panel: PageRect): Pair<Float, ZoomFocalPoint>? {
    val transformation = contentTransformation
    if (!transformation.isSpecified) return null
    val content = transformation.contentSize
    val viewport = coordinateSystem.viewportSize
    if (content.width <= 0f || content.height <= 0f || viewport.width <= 0f || viewport.height <= 0f) return null
    if (panel.width <= 0f || panel.height <= 0f) return null
    // The fit scale may be below 1x for a wide/tall panel. Guided mode permits that so the
    // complete selected frame can fit; the old pageCover floor forced a crop even after containment.
    val target = guidedPanelScale(panel, content.width, content.height, viewport.width, viewport.height)

    val centre = Offset((panel.left + panel.width / 2f) * content.width, (panel.top + panel.height / 2f) * content.height)
    return target to ZoomFocalPoint.moveToViewportCenter(SpatialOffset(centre, CoordinateSpace.ZoomableContent))
}

/** Reset a guided page to its contained whole-page framing; resetZoom() goes to the tiny minZoom. */
@OptIn(ExperimentalTelephotoApi::class)
private suspend fun ZoomableState.resetGuidedPageView(animate: Boolean = false) {
    val move = panelMove(PageRect.Full) ?: return
    val animation = if (animate) {
        tween<Float>(GUIDED_PANEL_CAMERA_ANIMATION_MS, easing = Motion.EmphasizedDecelerate)
    } else {
        snap<Float>()
    }
    zoomTo(move.first, move.second, animationSpec = animation)
    Log.d("PagedGuidedReset", "scale=${move.first} minimum=${GUIDED_PANEL_MIN_SCALE} animate=$animate")
}
