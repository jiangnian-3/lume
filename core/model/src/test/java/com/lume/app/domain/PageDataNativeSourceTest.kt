package com.lume.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PageDataNativeSourceTest {
    @Test
    fun `native source page request stays a Coil uri instead of becoming a local file`() {
        val url = "lume-source-image://page/jmcomic/album-1/chapter-1/0"

        assertEquals(url, pageData(url))
    }

    @Test
    fun `unrecognized page paths retain existing file behavior`() {
        assertTrue(pageData("/data/page.jpg") is File)
    }
}
