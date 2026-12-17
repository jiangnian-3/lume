package com.lume.app.data.source

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.ServiceLoader

/** Confirms the bundled Android provider wins over JMComic's desktop-only AWT fallback. */
@RunWith(AndroidJUnit4::class)
class JmComicImageProcessorAndroidTest {
    @Test
    fun androidSupportRegistersTheOnlyImageProcessorProvider() {
        @Suppress("UNCHECKED_CAST")
        val service = Class.forName("io.github.jukomu.jmcomic.core.image.spi.ImageProcessor") as Class<Any>
        val providers = ServiceLoader.load(service).map { it.javaClass.name }.toList()

        assertEquals(
            "JMComic must use Android Bitmap processing; its AWT fallback is not available on Android",
            listOf("io.github.jukomu.jmcomic.android.support.AndroidImageProcessor"),
            providers,
        )
    }
}
