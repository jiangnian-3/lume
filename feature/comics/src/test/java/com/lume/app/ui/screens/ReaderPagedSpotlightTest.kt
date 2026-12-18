package com.lume.app.ui.screens

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.lume.app.domain.page.PageRect
import com.lume.app.ui.theme.Motion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPagedSpotlightTest {
    @Test
    fun guidedCameraUsesShortMonotoneNoOvershootMotion() {
        assertEquals(220, GUIDED_PANEL_CAMERA_ANIMATION_MS)
        val easing = Motion.EmphasizedDecelerate
        var previous = easing.transform(0f)
        var firstStep = 0f
        var lastStep = 0f
        for (index in 1..100) {
            val value = easing.transform(index / 100f)
            assertTrue("easing must stay in the camera's 0..1 interpolation range", value in 0f..1f)
            assertTrue("easing must be monotone, with no overshoot", value >= previous)
            val delta = value - previous
            if (index == 1) firstStep = delta
            if (index == 100) lastStep = delta
            previous = value
        }
        assertTrue("deceleration reduces the final step", lastStep < firstStep)
    }

    @Test
    fun floatRoundingBetweenWidePanelStopsUsesPanWithoutChangingZoom() {
        assertTrue(guidedPanelZoomIsUnchanged(0.89635843f, 0.8963586f))
        assertTrue(guidedPanelZoomIsUnchanged(1.2403101f, 1.2403101f))
        assertFalse(guidedPanelZoomIsUnchanged(0.896f, 0.9f))
        assertFalse(guidedPanelZoomIsUnchanged(Float.NaN, 0.9f))
    }

    @Test
    fun panOnlyMoveRecentersTheSelectedPanelInViewportSpace() {
        val page = Rect(-368f, -32.2f, 349.1f, 1106.1f)
        val panel = PageRect(0.1590684f, 0.028346457f, 0.59639347f, 0.5905512f)
        val viewport = Size(320f, 640f)
        val before = panelBoundsInViewport(panel, page)
        val delta = guidedPanelPanDelta(panel, page, viewport) ?: error("valid camera bounds must produce a pan")
        val after = Rect(
            before.left + delta.x,
            before.top + delta.y,
            before.right + delta.x,
            before.bottom + delta.y,
        )

        assertTrue("the failing telemetry placed this panel off-screen", before.center.x < 64f)
        assertEquals(viewport.width / 2f, after.center.x, 0.001f)
        assertEquals(viewport.height / 2f, after.center.y, 0.001f)
        assertEquals(before.width, after.width, 0.001f)
        assertEquals(before.height, after.height, 0.001f)
    }

    @Test
    fun scrimLeavesTheSelectedPanelApertureUnpainted() {
        val viewport = Size(320f, 640f)
        val cut = Rect(20f, 30f, 300f, 400f)
        val scrim = panelSpotlightScrimRects(cut, viewport)

        assertEquals(4, scrim.size)
        assertEquals(
            (viewport.width * viewport.height - cut.width * cut.height).toDouble(),
            scrim.sumOf { (it.width * it.height).toDouble() },
            0.01,
        )
        scrim.forEach { rect ->
            val overlapsCut = rect.left < cut.right && rect.right > cut.left && rect.top < cut.bottom && rect.bottom > cut.top
            assertFalse("scrim rectangle $rect must not paint the selected aperture $cut", overlapsCut)
        }
    }

    @Test
    fun scrimClipsAnApertureThatExtendsPastTheViewport() {
        val viewport = Size(320f, 640f)
        val cut = Rect(-20f, 100f, 340f, 700f)
        val scrim = panelSpotlightScrimRects(cut, viewport)

        assertEquals(1, scrim.size)
        assertEquals(Rect(0f, 0f, 320f, 100f), scrim.single())
        assertTrue(scrim.all { it.left >= 0f && it.top >= 0f && it.right <= viewport.width && it.bottom <= viewport.height })
    }
}
