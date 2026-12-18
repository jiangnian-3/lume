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
    fun wideDetectedPanelsStayWholeAndUseContainFramingInsteadOfHorizontalSlices() {
        val panel = PageRect(0.04f, 0.1f, 0.96f, 0.5f)
        val stops = guidedPanelStops(
            panels = listOf(panel),
            pageAspect = 400f / 635f,
            viewportWidthPx = 320f,
            viewportHeightPx = 640f,
            order = PanelOrder.RightToLeft,
        )
        assertEquals("a detected panel is one semantic unit", listOf(panel), stops)
        val camera = guidedPanelCamera(
            panel = stops.single(),
            pageLeftPx = 0f,
            pageTopPx = 0f,
            pageWidthPx = 400f,
            pageHeightPx = 635f,
            viewportWidthPx = 320f,
            viewportHeightPx = 640f,
        )
        assertTrue(camera.panelOnScreen.left >= 0f)
        assertTrue(camera.panelOnScreen.top >= 0f)
        assertTrue(camera.panelOnScreen.right <= 320f)
        assertTrue(camera.panelOnScreen.bottom <= 640f)
        assertTrue(max(camera.panelOnScreen.width / 320f, camera.panelOnScreen.height / 640f) <= 0.94f + 0.003f)
    }

    @Test
    fun subMinimumAdjacentCameraMovesAreMergedIntoOneCompleteFrame() {
        val panels = listOf(
            PageRect(0.10f, 0.10f, 0.12f, 0.20f),
            PageRect(0.14f, 0.10f, 0.16f, 0.20f),
        )
        val stops = guidedPanelStops(panels, pageAspect = 0.6f, viewportWidthPx = 400f, viewportHeightPx = 800f, order = PanelOrder.LeftToRight)
        assertEquals(listOf(PageRect(0.10f, 0.10f, 0.16f, 0.20f)), stops)

        val distinct = guidedPanelStops(
            listOf(PageRect(0.05f, 0.1f, 0.45f, 0.4f), PageRect(0.55f, 0.1f, 0.95f, 0.4f)),
            pageAspect = 0.6f,
            viewportWidthPx = 400f,
            viewportHeightPx = 800f,
            order = PanelOrder.LeftToRight,
        )
        assertEquals("a clearly different destination remains a separate step", 2, distinct.size)
    }

    @Test
    fun fallbackTailShorterThanMinimumAdvanceStaysInOneFrame() {
        val panels = fallbackPanelRects(pageHeightPx = 1_000f, viewportHeightPx = 1_000f, end = 0.85f)
        assertEquals(listOf(PageRect(0f, 0f, 1f, 0.85f)), panels)

        val longer = fallbackPanelRects(pageHeightPx = 1_300f, viewportHeightPx = 1_000f)
        assertEquals(2, longer.size)
        assertTrue((longer[1].top - longer[0].top) * 1_300f >= 250f)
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
    fun noDetectedPanelsReturnToNormalScrollInsteadOfInventingCameraSlices() {
        assertEquals(
            "analysis failure must not fabricate semantic camera cuts",
            emptyList<PageRect>(),
            webtoonPanelSequence(emptyList(), pageHeightPx = 4_000f, viewportHeightPx = 1_000f),
        )
        val knownUnsegmentedStrip = webtoonPanelSequence(listOf(PageRect.Full), pageHeightPx = 4_000f, viewportHeightPx = 1_000f)
        assertTrue("a valid full-width strip may use conservative overlapping scroll slices", knownUnsegmentedStrip.size > 1)
        assertEquals(0f, knownUnsegmentedStrip.first().top, 0f)
        assertEquals(1f, knownUnsegmentedStrip.last().bottom, 0f)
        knownUnsegmentedStrip.zipWithNext().forEach { (a, b) ->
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
    fun multipleDetectedBandsRemainWholePanels() {
        val first = PageRect(0.2f, 0.1f, 0.8f, 0.9f)
        val second = PageRect(0f, 0.92f, 1f, 1f)
        val panels = webtoonPanelSequence(
            listOf(first, second),
            pageHeightPx = 4_000f,
            viewportHeightPx = 1_000f,
        )
        assertEquals(listOf(first, second), panels)
    }

    @Test
    fun onePartialPanelDoesNotCollapseToScreenHeightFallback() {
        val panel = PageRect(0.05f, 0.1f, 0.95f, 0.4f)
        assertEquals(listOf(panel), webtoonPanelSequence(listOf(panel), 2_000f, 1_000f))
    }

    @Test
    fun aSingleTallDetectedPanelStaysWholeAndCanBeContained() {
        val panel = PageRect(0.05f, 0.1f, 0.95f, 0.9f)
        val sequence = webtoonPanelSequence(listOf(panel), pageHeightPx = 4_000f, viewportHeightPx = 1_000f)
        assertEquals(listOf(panel), sequence)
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
    fun ordinarySmallPanelsUseFifteenHundredthTargetAndDocumentedExceptionsAreCapped() {
        val smallTextPanel = PageRect(0.3f, 0.1f, 0.7f, 0.22f)
        val smallText = guidedPanelScale(
            smallTextPanel,
            pageWidthPx = 1_000f,
            pageHeightPx = 2_000f,
            viewportWidthPx = 1_000f,
            viewportHeightPx = 1_000f,
            zoomClass = GuidedPanelZoomClass.SmallText,
        )
        assertEquals(2f, guidedPanelZoomCap(GuidedPanelZoomClass.SmallText), 0f)
        assertEquals(2f, smallText, 0.001f)

        val standardPanel = PageRect(0.2f, 0.1f, 0.5f, 0.4f)
        assertEquals(1.5f, guidedPanelZoomCap(GuidedPanelZoomClass.Standard), 0f)
        assertEquals(1.5f, guidedPanelScale(standardPanel, 1_000f, 2_000f, 1_000f, 1_000f), 0.001f)
        assertEquals(0.47f, guidedPanelScale(PageRect.Full, 1_000f, 2_000f, 1_000f, 1_000f), 0.001f)

        val specialPanel = PageRect(0.1f, 0.1f, 0.2f, 0.2f)
        assertEquals(2.5f, guidedPanelZoomCap(GuidedPanelZoomClass.SpecialSpread), 0f)
        assertEquals(
            2.5f * GUIDED_PANEL_FILL,
            guidedPanelScale(specialPanel, 1_000f, 1_000f, 1_000f, 1_000f, GuidedPanelZoomClass.SpecialSpread),
            0.001f,
        )
    }

    @Test
    fun mergeThresholdUsesShortViewportAndStrictScaleRatio() {
        val viewportWidth = 400f
        val viewportHeight = 800f
        val pageAspect = 0.5f
        val scale = guidedPanelCameraScale(PageRect(0.1f, 0.1f, 0.4f, 0.4f), pageAspect, viewportWidth, viewportHeight)!!
        val fitPageWidth = pageAspect * viewportHeight
        val shiftFor = { pixels: Float -> pixels / (fitPageWidth * scale) }
        val first = PageRect(0.1f, 0.1f, 0.4f, 0.4f)
        val under = PageRect(first.left + shiftFor(99f), first.top, first.right + shiftFor(99f), first.bottom)
        val over = PageRect(first.left + shiftFor(101f), first.top, first.right + shiftFor(101f), first.bottom)
        assertTrue("99 px is below one quarter of the 400 px short viewport", guidedCameraTargetsShouldMerge(first, under, pageAspect, viewportWidth, viewportHeight))
        assertTrue("101 px is over one quarter of the 400 px short viewport", !guidedCameraTargetsShouldMerge(first, over, pageAspect, viewportWidth, viewportHeight))

        val ratioBase = PageRect(0.1f, 0.2f, 0.3f, 0.8f)
        val exactRatio = PageRect(0.1f, 0.124f, 0.3f, 0.876f)
        assertTrue("exactly 1.2x is not below the strict threshold", !guidedCameraTargetsShouldMerge(ratioBase, exactRatio, pageAspect, viewportWidth, viewportHeight))
    }

    @Test
    fun requiredPanelFrameRemainsCompletelyInsideViewport() {
        val required = PageRect(0.08f, 0.12f, 0.92f, 0.88f)
        val camera = guidedPanelCamera(
            panel = required,
            pageLeftPx = 0f,
            pageTopPx = 0f,
            pageWidthPx = 1_000f,
            pageHeightPx = 1_600f,
            viewportWidthPx = 400f,
            viewportHeightPx = 800f,
        )
        assertTrue(requiredFrameContained(camera.panelOnScreen, 400f, 800f, toleranceFraction = 0f))
        assertTrue(camera.panelOnScreen.width / 400f <= 0.94f + 0.001f)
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
            assertTrue("complete panel remains inside the viewport", frame.left >= 0f && frame.top >= 0f && frame.right <= viewportWidth && frame.bottom <= viewportHeight)
            assertTrue("panel remains below the automatic zoom/fill cap", max(frame.width / viewportWidth, frame.height / viewportHeight) <= 0.94f + 0.003f)
        }
        assertEquals(0.94f, max(wide.width / viewportWidth, wide.height / viewportHeight), 0.003f)
        assertEquals(0.94f, max(tall.width / viewportWidth, tall.height / viewportHeight), 0.003f)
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

        val required = realBaoziPage3RequiredRects()
        assertEquals("manual panel + dialogue annotations are a separate camera input", panels.size, required.size)
        val viewportWidth = 917f
        val viewportHeight = 1_840f
        val pageWidth = viewportWidth
        val pageHeight = pageWidth / (400f / 635f)
        required.forEachIndexed { index, requiredRect ->
            val pageTop = viewportHeight / 2f - panelProgress(requiredRect) * pageHeight
            val camera = guidedPanelCamera(
                panel = requiredRect,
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
                "manual required frame $index, including its associated dialogue/effects, stays wholly visible",
                requiredFrameContained(frame, viewportWidth, viewportHeight, toleranceFraction = 0f),
            )
            assertTrue("manual required frame $index stays below the 94% fill target", max(frame.width / viewportWidth, frame.height / viewportHeight) <= 0.94f + 0.003f)
            required.forEachIndexed { otherIndex, other ->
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
                    val frame = camera.panelOnScreen
                    val overlaps = otherOnScreen.left < frame.right && otherOnScreen.right > frame.left &&
                        otherOnScreen.top < frame.bottom && otherOnScreen.bottom > frame.top
                    assertTrue("manual neighbor $otherIndex must not leak into required frame $index", !overlaps)
                }
            }
        }
    }

    @Test
    fun dialogueOverflowRectIsUnionedBeforeCameraFraming() {
        val panel = PageRect(0.05f, 0.1f, 0.95f, 0.46f)
        val dialogue = PageRect(0.62f, 0.38f, 0.96f, 0.55f)
        val required = PageRect(
            left = minOf(panel.left, dialogue.left),
            top = minOf(panel.top, dialogue.top),
            right = max(panel.right, dialogue.right),
            bottom = max(panel.bottom, dialogue.bottom),
        )
        assertEquals("the required frame includes the gutter-overflow dialogue", 0.55f, required.bottom, 0f)
        val camera = guidedPanelCamera(
            panel = required,
            pageLeftPx = 0f,
            pageTopPx = 0f,
            pageWidthPx = 1_000f,
            pageHeightPx = 1_000f,
            viewportWidthPx = 400f,
            viewportHeightPx = 800f,
        )
        assertTrue(requiredFrameContained(camera.panelOnScreen, 400f, 800f, toleranceFraction = 0f))
    }

    @Test
    fun realBaoziManualRequiredBoundsIncludeItsDialogueAndEffects() {
        val annotations = realBaoziPage3RequiredRects()
        assertEquals(5, annotations.size)
        val viewportWidth = 917f
        val viewportHeight = 1_840f
        val pageWidth = viewportWidth
        val pageHeight = pageWidth / (400f / 635f)
        annotations.forEachIndexed { index, required ->
            val pageTop = viewportHeight / 2f - panelProgress(required) * pageHeight
            val camera = guidedPanelCamera(
                panel = required,
                pageLeftPx = 0f,
                pageTopPx = pageTop,
                pageWidthPx = pageWidth,
                pageHeightPx = pageHeight,
                viewportWidthPx = viewportWidth,
                viewportHeightPx = viewportHeight,
            )
            assertTrue(
                "independent required annotation $index stays visible",
                requiredFrameContained(camera.panelOnScreen, viewportWidth, viewportHeight, toleranceFraction = 0f),
            )
        }
    }

    private fun realBaoziPage3RequiredRects(): List<PageRect> {
        val panels = realBaoziPage3Panels()
        // Manual bubble box from the fixture: all text inside this balloon must remain in frame.
        val speech = PageRect(0.79f, 0.19f, 0.95f, 0.36f)
        val dialoguePanel = panels[1]
        val dialogueRequired = PageRect(
            left = minOf(dialoguePanel.left, speech.left),
            top = minOf(dialoguePanel.top, speech.top),
            right = max(dialoguePanel.right, speech.right),
            bottom = max(dialoguePanel.bottom, speech.bottom),
        )
        return panels.mapIndexed { index, panel -> if (index == 1) dialogueRequired else panel }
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
