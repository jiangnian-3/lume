package com.lume.app.ui.screens

import com.lume.app.domain.page.PageRect
import com.lume.app.domain.page.PanelOrder
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max

class ReaderWebtoonPanelsTest {
    @Test
    fun normalizedPagedPanelTracksUnclippedTransformedImageBounds() {
        val pageBounds = Rect(-80f, -160f, 400f, 800f)
        val panel = PageRect(0.1f, 0.2f, 0.9f, 0.5f)
        val viewportRect = panelBoundsInViewport(panel, pageBounds)

        assertEquals(-32f, viewportRect.left, 0f)
        assertEquals(32f, viewportRect.top, 0f)
        assertEquals(352f, viewportRect.right, 0f)
        assertEquals(320f, viewportRect.bottom, 0f)
    }

    @Test
    fun widePanelsBecomeOverlappingViewportShapedStopsInReadingOrder() {
        val panel = PageRect(0.04f, 0.1f, 0.96f, 0.5f)
        val rtl = guidedPanelStops(
            panels = listOf(panel),
            pageAspect = 400f / 635f,
            viewportWidthPx = 320f,
            viewportHeightPx = 640f,
            order = PanelOrder.RightToLeft,
        )
        assertTrue("a wide panel must be split into camera-sized stops", rtl.size > 1)
        assertEquals(panel.right, rtl.first().right, 0.0001f)
        assertEquals(panel.left, rtl.last().left, 0.0001f)
        rtl.forEach { stop ->
            assertEquals(panel.top, stop.top, 0f)
            assertEquals(panel.bottom, stop.bottom, 0f)
            assertTrue(stop.left >= panel.left && stop.right <= panel.right)
            val aspect = (stop.width * (400f / 635f)) / stop.height
            assertEquals(0.98f * (320f / 640f), aspect, 0.002f)
        }
        assertTrue("adjacent stops overlap so artwork/text isn't skipped", rtl.zipWithNext().all { (a, b) -> b.right > a.left })

        val ltr = guidedPanelStops(
            panels = listOf(panel),
            pageAspect = 400f / 635f,
            viewportWidthPx = 320f,
            viewportHeightPx = 640f,
            order = PanelOrder.LeftToRight,
        )
        assertEquals(panel.left, ltr.first().left, 0.0001f)
        assertEquals(panel.right, ltr.last().right, 0.0001f)
    }

    @Test
    fun normalWidthPanelsRemainOneStop() {
        val panel = PageRect(0.1f, 0.1f, 0.9f, 0.9f)
        assertEquals(
            listOf(panel),
            guidedPanelStops(listOf(panel), 0.5f, 320f, 640f, PanelOrder.RightToLeft),
        )
    }

    @Test
    fun detectorBandsStayTopToBottomAndInvalidRectanglesAreDropped() {
        val ordered = orderedWebtoonPanels(
            listOf(
                PageRect(0f, 0.6f, 1f, 0.9f),
                PageRect(0.1f, 0.1f, 0.9f, 0.4f),
                PageRect(0f, 0.2f, 0f, 0.3f),
            ),
        )
        assertEquals(listOf(0.1f, 0.6f), ordered.map { it.top })
    }

    @Test
    fun noDetectedPanelsUsesOverlappingScreenHeightFallbackWithoutGaps() {
        val panels = webtoonPanelSequence(emptyList(), pageHeightPx = 4_000f, viewportHeightPx = 1_000f)
        assertTrue(panels.size > 3)
        assertEquals(0f, panels.first().top, 0f)
        assertEquals(1f, panels.last().bottom, 0f)
        panels.zipWithNext().forEach { (a, b) ->
            assertTrue("fallback slices must overlap", b.top < a.bottom)
            assertTrue("fallback slices must move forward", b.top > a.top)
        }
    }

    @Test
    fun onePanelAndShortImageStillProduceAUsableWholeImageFrame() {
        assertEquals(
            listOf(PageRect.Full),
            webtoonPanelSequence(listOf(PageRect.Full), pageHeightPx = 700f, viewportHeightPx = 1_000f),
        )
    }

    @Test
    fun tallDetectedBandsAreSlicedInsideTheirDetectedBounds() {
        val panels = webtoonPanelSequence(
            listOf(PageRect(0.2f, 0.1f, 0.8f, 0.9f), PageRect(0f, 0.92f, 1f, 1f)),
            pageHeightPx = 4_000f,
            viewportHeightPx = 1_000f,
        )
        assertTrue(panels.size > 2)
        assertEquals(0.1f, panels.first().top, 0f)
        assertEquals(0.92f, panels.last().top, 0f)
        assertTrue(panels.dropLast(1).all { it.left == 0.2f && it.right == 0.8f })
    }

    @Test
    fun onePartialPanelDoesNotCollapseToScreenHeightFallback() {
        val panel = PageRect(0.05f, 0.1f, 0.95f, 0.4f)
        assertEquals(listOf(panel), webtoonPanelSequence(listOf(panel), 2_000f, 1_000f))
    }

    @Test
    fun aSingleTallDetectedPanelUsesOverlappingSlicesInsideItsBounds() {
        val panel = PageRect(0.05f, 0.1f, 0.95f, 0.9f)
        val slices = webtoonPanelSequence(listOf(panel), pageHeightPx = 4_000f, viewportHeightPx = 1_000f)
        assertTrue(slices.size > 2)
        assertEquals(0.1f, slices.first().top, 0f)
        assertEquals(0.9f, slices.last().bottom, 0f)
        assertTrue(slices.all { it.left == panel.left && it.right == panel.right })
        assertTrue(slices.zipWithNext().all { (a, b) -> b.top < a.bottom && b.top > a.top })
    }
    @Test
    fun pageLayoutPrefersTwoDimensionalPanelsOverFullWidthBands() {
        val pagePanels = listOf(
            PageRect(0.05f, 0.05f, 0.45f, 0.4f),
            PageRect(0.55f, 0.05f, 0.95f, 0.4f),
            PageRect(0.05f, 0.45f, 0.95f, 0.9f),
        )
        val bands = listOf(
            PageRect(0.05f, 0.05f, 0.95f, 0.4f),
            PageRect(0.05f, 0.45f, 0.95f, 0.9f),
        )
        assertEquals(pagePanels, preferredWebtoonPanels(pagePanels, bands))
    }

    @Test
    fun longStripKeepsFullWidthBandsWhenThereIsNoColumnSplit() {
        val strip = listOf(
            PageRect(0f, 0f, 1f, 0.32f),
            PageRect(0f, 0.34f, 1f, 0.68f),
            PageRect(0f, 0.7f, 1f, 1f),
        )
        assertEquals(strip, preferredWebtoonPanels(strip, strip))
    }

    @Test
    fun guidedSwipeDirectionHasADeadZoneAndDoesNotTreatNonFiniteMovesAsTurns() {
        assertEquals(1, guidedSwipeDelta(-56f))
        assertEquals(-1, guidedSwipeDelta(56f))
        assertNull(guidedSwipeDelta(55.99f))
        assertNull(guidedSwipeDelta(Float.NaN))
        assertNull(guidedSwipeDelta(Float.POSITIVE_INFINITY))
    }

    @Test
    fun guidedCameraEnlargesSmallPanelsAndCanContainAWholeTallPage() {
        val small = guidedPanelScale(
            PageRect(0.2f, 0.1f, 0.8f, 0.25f),
            pageWidthPx = 1_000f,
            pageHeightPx = 2_000f,
            viewportWidthPx = 1_000f,
            viewportHeightPx = 1_000f,
        )
        assertTrue("a small panel should be enlarged", small > 1.2f)
        assertEquals(
            0.49f,
            guidedPanelScale(PageRect.Full, 1_000f, 2_000f, 1_000f, 1_000f),
            0.001f,
        )
    }

    @Test
    fun extremeAspectPanelsUseSafeCropAndCenterTheSelectedFrame() {
        val viewportWidth = 1_000f
        val viewportHeight = 1_000f
        val wide = guidedPanelCamera(
            panel = PageRect(0.05f, 0.4f, 0.95f, 0.6f),
            pageLeftPx = 0f,
            pageTopPx = -500f,
            pageWidthPx = 1_000f,
            pageHeightPx = 2_000f,
            viewportWidthPx = viewportWidth,
            viewportHeightPx = viewportHeight,
        ).panelOnScreen
        val tall = guidedPanelCamera(
            panel = PageRect(0.45f, 0.05f, 0.55f, 0.95f),
            pageLeftPx = 0f,
            pageTopPx = 0f,
            pageWidthPx = 1_000f,
            pageHeightPx = 1_000f,
            viewportWidthPx = viewportWidth,
            viewportHeightPx = viewportHeight,
        ).panelOnScreen
        listOf(wide, tall).forEach { frame ->
            assertTrue(frame.width > 0f && frame.height > 0f)
            assertTrue(
                "selected frame is centered horizontally",
                kotlin.math.abs((frame.left + frame.right) / 2f - viewportWidth / 2f) < 0.01f,
            )
            assertTrue(
                "selected frame is centered vertically",
                kotlin.math.abs((frame.top + frame.bottom) / 2f - viewportHeight / 2f) < 0.01f,
            )
            assertTrue("crop stays inside the overscan allowance", max(frame.width / viewportWidth, frame.height / viewportHeight) <= GUIDED_PANEL_MAX_OVERSCAN + 0.003f)
        }
        assertEquals(0.98f, max(wide.width / viewportWidth, wide.height / viewportHeight), 0.003f)
        assertEquals(0.98f, max(tall.width / viewportWidth, tall.height / viewportHeight), 0.003f)
    }

    @Test
    fun realBaoziPageHasFivePanelsInReadingOrder() {
        val panels = realBaoziPage3Panels()
        assertEquals("Baozi page 3 should have two top panels and three horizontal panels", 5, panels.size)
        assertTrue(panels[0].top < panels[1].top + 0.01f)
        assertTrue(panels[0].left < panels[1].left)
        assertTrue(panels[1].bottom < panels[2].top)
        assertTrue(panels[2].width > 0.9f)
        assertTrue(panels[2].top < panels[3].top && panels[3].top < panels[4].top)
        assertTrue(panels.all { it.left >= 0f && it.top >= 0f && it.right <= 1f && it.bottom <= 1f })
    }

    @Test
    fun realBaoziPageKeepsFourStoryRowsAndFivePanelStops() {
        val panels = realBaoziPage3Panels()
        val rows = orderedWebtoonPanelRows(panels)
        val bands = listOf(
            PageRect(0.0375f, panels[0].top, 0.955f, panels[0].bottom),
            PageRect(0.0375f, panels[2].top, 0.955f, panels[2].bottom),
            PageRect(0.0375f, panels[3].top, 0.955f, panels[3].bottom),
            PageRect(0.0375f, panels[4].top, 0.955f, panels[4].bottom),
        )
        val sequence = preferredWebtoonPanels(panels, bands)

        // The first story row is a true two-panel tier: it must remain two zoom stops, not be
        // merged into a single band. Together with the three lower full-width panels this is
        // four visual rows and five sequential panel stops.
        assertEquals(listOf(2, 1, 1, 1), rows.map { it.size })
        assertEquals(5, sequence.size)
        assertTrue(sequence[0].width < 0.6f && sequence[1].width < 0.6f)
        assertTrue(sequence.drop(2).all { it.width > 0.9f })
        assertTrue(sequence[0].left < sequence[1].left)
        assertTrue(sequence[2].top < sequence[3].top && sequence[3].top < sequence[4].top)

        // The five stops come from the real 400x635 Baozi fixture; check their camera placement
        // as well as ordering. Frames stay centered; only a small crop is allowed for nearly
        // viewport-shaped panels, while wider panels are contained rather than losing text.
        val viewportWidth = 917f
        val viewportHeight = 1_840f
        val pageWidth = viewportWidth
        val pageHeight = pageWidth / (400f / 635f)
        panels.forEachIndexed { index, panel ->
            val pageTop = viewportHeight / 2f - panelProgress(panel) * pageHeight
            val camera = guidedPanelCamera(
                panel = panel,
                pageLeftPx = 0f,
                pageTopPx = pageTop,
                pageWidthPx = pageWidth,
                pageHeightPx = pageHeight,
                viewportWidthPx = viewportWidth,
                viewportHeightPx = viewportHeight,
            )
            val frame = camera.panelOnScreen
            val transformed = transformCameraRect(camera.sourceFrame, camera.scale, camera.offset, viewportWidth, viewportHeight)
            assertEquals(frame.left, transformed.left, 0.01f)
            assertEquals(frame.top, transformed.top, 0.01f)
            assertEquals(frame.right, transformed.right, 0.01f)
            assertEquals(frame.bottom, transformed.bottom, 0.01f)
            assertEquals(viewportWidth / 2f, (frame.left + frame.right) / 2f, 0.01f)
            assertEquals(viewportHeight / 2f, (frame.top + frame.bottom) / 2f, 0.01f)
            assertTrue(
                "sample panel $index crop must stay inside the overscan allowance",
                max(frame.width / viewportWidth, frame.height / viewportHeight) <= GUIDED_PANEL_MAX_OVERSCAN + 0.003f,
            )

            panels.forEachIndexed { otherIndex, other ->
                if (otherIndex != index) {
                    val otherOnScreen = transformCameraRect(
                        CameraRect(
                            other.left * pageWidth,
                            pageTop + other.top * pageHeight,
                            other.right * pageWidth,
                            pageTop + other.bottom * pageHeight,
                        ),
                        camera.scale,
                        camera.offset,
                        viewportWidth,
                        viewportHeight,
                    )
                    val overlaps = otherOnScreen.left < frame.right && otherOnScreen.right > frame.left &&
                        otherOnScreen.top < frame.bottom && otherOnScreen.bottom > frame.top
                    assertTrue("sample neighbor $otherIndex must not leak into panel $index", !overlaps)
                }
            }
        }
    }

    private fun realBaoziPage3Panels(): List<PageRect> = listOf(
        PageRect(0.0375f, 0.0362f, 0.6025f, 0.4331f),
        PageRect(0.61f, 0.0362f, 0.955f, 0.4331f),
        PageRect(0.0375f, 0.4488f, 0.955f, 0.6016f),
        PageRect(0.0375f, 0.6173f, 0.955f, 0.7811f),
        PageRect(0.0375f, 0.7969f, 0.955f, 0.948f),
    )

    @Test
    fun savedProgressMapsToContainingOrNearestPanel() {
        val panels = listOf(PageRect(0f, 0f, 1f, 0.3f), PageRect(0f, 0.4f, 1f, 0.7f), PageRect(0f, 0.8f, 1f, 1f))
        assertEquals(1, panelIndexForProgress(panels, 0.55f))
        assertEquals(1, panelIndexForProgress(panels, 0.36f))
        assertEquals(2, panelIndexForProgress(panels, 1.2f))
        assertEquals(0.55f, panelProgress(panels[1]), 0f)
    }
}
