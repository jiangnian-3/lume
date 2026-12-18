package com.lume.app.data.source

import com.lume.app.domain.FilterList
import io.github.jukomu.picacomic.api.enums.TimeOption
import io.github.jukomu.picacomic.api.model.PicaContentPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PicaComicBrowseTest {
    @Test
    fun `browse sections expose each supported leaderboard period and recommendations`() {
        val sections = PicaComicBrowseMapping.sections()

        assertEquals(
            listOf(
                PicaComicBrowseMapping.LEADERBOARD_DAY1_ID,
                PicaComicBrowseMapping.LEADERBOARD_DAY7_ID,
                PicaComicBrowseMapping.LEADERBOARD_DAY30_ID,
                PicaComicBrowseMapping.RANDOM_ALBUMS_ID,
            ),
            sections.map { it.id },
        )
        assertEquals(
            listOf(
                PicaBrowseOperation.Leaderboard(TimeOption.DAY1),
                PicaBrowseOperation.Leaderboard(TimeOption.DAY7),
                PicaBrowseOperation.Leaderboard(TimeOption.DAY30),
                PicaBrowseOperation.RandomAlbums,
            ),
            sections.map { PicaComicBrowseMapping.operationFor(it.filters) },
        )
        assertNull(PicaComicBrowseMapping.operationFor(FilterList()))
    }

    @Test
    fun `section ids map to the pinned leaderboard options and random endpoint`() {
        assertEquals(
            PicaBrowseOperation.Leaderboard(TimeOption.DAY1),
            PicaComicBrowseMapping.operationFor(PicaComicBrowseMapping.LEADERBOARD_DAY1_ID),
        )
        assertEquals(
            PicaBrowseOperation.Leaderboard(TimeOption.DAY7),
            PicaComicBrowseMapping.operationFor(PicaComicBrowseMapping.LEADERBOARD_DAY7_ID),
        )
        assertEquals(
            PicaBrowseOperation.Leaderboard(TimeOption.DAY30),
            PicaComicBrowseMapping.operationFor(PicaComicBrowseMapping.LEADERBOARD_DAY30_ID),
        )
        assertEquals(
            PicaBrowseOperation.RandomAlbums,
            PicaComicBrowseMapping.operationFor(PicaComicBrowseMapping.RANDOM_ALBUMS_ID),
        )
        assertNull(PicaComicBrowseMapping.operationFor("not-a-pica-section"))
    }

    @Test
    fun `pageless API feed response never advertises another page`() {
        val response = PicaContentPage(1, 5, 100, 20, emptyList())
        val result = PicaComicMapping.singlePage(1, response, listOf("first", "second"))

        assertEquals(1, result.page)
        assertEquals(listOf("first", "second"), result.items)
        assertFalse(result.hasNext)

        val laterPage = PicaComicMapping.singlePage(2, response, listOf("first", "second"))
        assertEquals(2, laterPage.page)
        assertEquals(emptyList<String>(), laterPage.items)
        assertFalse(laterPage.hasNext)
    }
}
