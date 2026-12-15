package com.lume.app.ui.screens

import com.lume.app.domain.page.PageRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderWebtoonPanelsTest {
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
    fun guidedCameraScaleEnlargesSmallPanelsButDoesNotUpscaleWholePage() {
        val small = guidedPanelScale(
            PageRect(0.2f, 0.1f, 0.8f, 0.25f),
            pageWidthPx = 1_000f,
            pageHeightPx = 2_000f,
            viewportWidthPx = 1_000f,
            viewportHeightPx = 1_000f,
        )
        assertTrue("a small panel should be enlarged", small > 1.2f)
        assertEquals(
            1f,
            guidedPanelScale(PageRect.Full, 1_000f, 2_000f, 1_000f, 1_000f),
            0f,
        )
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
