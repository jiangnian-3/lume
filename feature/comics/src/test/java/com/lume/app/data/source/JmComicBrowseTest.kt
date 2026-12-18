package com.lume.app.data.source

import com.lume.app.domain.SourceManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JmComicBrowseTest {
    @Test
    fun browseSectionsMapToSdkBackedRandomSeriesAndRankingFilters() {
        val source = JmComicEngine(
            SourceManifest(
                id = "jmcomic-test",
                name = "JMComic test",
                engine = "jmcomic",
                baseUrl = "https://18comic.vip",
            ),
        )
        try {
            val sections = source.browseSections()
            assertEquals(
                listOf("recommendations", "serializations", "ranking-views", "ranking-images", "ranking-likes"),
                sections.map { it.id },
            )
            assertEquals("recommendations", sections[0].filters.selected("jm_browse"))
            assertEquals("serialization", sections[1].filters.selected("jm_browse"))
            assertEquals("ranking", sections[2].filters.selected("jm_browse"))
            assertEquals("views", sections[2].filters.sort("sort")?.selectedValue)
            assertEquals("images", sections[3].filters.sort("sort")?.selectedValue)
            assertEquals("likes", sections[4].filters.sort("sort")?.selectedValue)
            assertTrue(source.getFilters().filters.isNotEmpty())
        } finally {
            source.close()
        }
    }
}
