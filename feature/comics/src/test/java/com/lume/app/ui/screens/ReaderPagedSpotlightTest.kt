package com.lume.app.ui.screens

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPagedSpotlightTest {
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
