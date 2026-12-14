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
    fun savedProgressMapsToContainingOrNearestPanel() {
        val panels = listOf(PageRect(0f, 0f, 1f, 0.3f), PageRect(0f, 0.4f, 1f, 0.7f), PageRect(0f, 0.8f, 1f, 1f))
        assertEquals(1, panelIndexForProgress(panels, 0.55f))
        assertEquals(1, panelIndexForProgress(panels, 0.36f))
        assertEquals(2, panelIndexForProgress(panels, 1.2f))
        assertEquals(0.55f, panelProgress(panels[1]), 0f)
    }
}
