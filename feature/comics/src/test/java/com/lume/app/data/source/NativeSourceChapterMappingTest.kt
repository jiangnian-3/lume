package com.lume.app.data.source

import io.github.jukomu.jmcomic.api.model.JmPhotoMeta
import io.github.jukomu.picacomic.api.model.PicaImage
import io.github.jukomu.picacomic.api.model.PicaPhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class NativeSourceChapterMappingTest {
    @Test
    fun `JM preserves stable photo ids and uses page indices only for ordering`() {
        val chapters = JmComicMapping.chapters(
            engine = "jmcomic",
            albumId = "album-1",
            metas = listOf(
                JmPhotoMeta("photo-new", "New", 2),
                JmPhotoMeta("photo-old", "Old", 1),
            ),
        )

        assertEquals(listOf("photo-old", "photo-new"), chapters.map { it.id })
        assertEquals("1", chapters.first().number)
        val ref = NativeSourceImageUrls.parseChapter(chapters.first().url)
        assertEquals("jmcomic", ref?.engine)
        assertEquals("album-1", ref?.titleId)
        assertEquals("photo-old", ref?.chapterId)

        val pages = JmComicMapping.pages("jmcomic", "album-1", "photo-old", 2)
        assertEquals(listOf(0, 1), pages.map { it.index })
        assertEquals(
            NativeSourceImageRequest.ChapterPage("jmcomic", "album-1", "photo-old", 1),
            NativeSourceImageUrls.parseImage(pages[1].imageUrl),
        )
    }

    @Test
    fun `Pica chapters use photo id rather than the mutable display order`() {
        val chapters = PicaComicMapping.chapters(
            engine = "picacomic",
            albumId = "album-2",
            photos = listOf(
                PicaPhoto("album-2", "photo-later", "Later", "2026-12-01", 2, emptyList(), false),
                PicaPhoto("album-2", "photo-first", "First", "2026-11-01", 1, emptyList(), false),
            ),
        )

        assertEquals(listOf("photo-first", "photo-later"), chapters.map { it.id })
        assertEquals("2026-11-01", chapters.first().dateLabel)
        val ref = NativeSourceImageUrls.parseChapter(chapters.first().url)
        assertEquals("picacomic", ref?.engine)
        assertEquals("album-2", ref?.titleId)
        assertEquals("photo-first", ref?.chapterId)

        val cover = NativeSourceImageUrls.remote("picacomic", "https://images.example.test/cover.jpg?token=opaque")
        assertEquals(
            NativeSourceImageRequest.RemoteImage("picacomic", "https://images.example.test/cover.jpg?token=opaque"),
            NativeSourceImageUrls.parseImage(cover),
        )

        val pages = PicaComicMapping.pages(
            "picacomic",
            "album-2",
            "photo-first",
            listOf(PicaImage("page.jpg", "page.jpg", "https://images.picacomic.com", null)),
        )
        assertEquals(1, pages.size)
        assertEquals(
            NativeSourceImageRequest.ChapterPage("picacomic", "album-2", "photo-first", 0),
            NativeSourceImageUrls.parseImage(pages.single().imageUrl),
        )
    }

    @Test
    fun `native image urls reject mismatched and malformed references`() {
        assertEquals(null, NativeSourceImageUrls.parseChapter("lume-source-chapter://jmcomic/album"))
        assertEquals(null, NativeSourceImageUrls.parseImage("lume-source-image://page/jmcomic/album/chapter/-1"))
        assertNotNull(NativeSourceImageUrls.parseImage(NativeSourceImageUrls.page("picacomic", "album", "chapter", 0)))
    }
}
