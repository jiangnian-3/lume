package com.lume.app.data.source

import com.lume.app.domain.SourceManifest
import io.github.jukomu.jmcomic.api.model.JmImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JmComicBrowseTest {
    @Test
    fun browseSectionsMapToSdkBackedRandomLatestAndRankingFilters() {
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
                listOf("recommendations", "latest-updates", "ranking-views", "ranking-images", "ranking-likes"),
                sections.map { it.id },
            )
            assertEquals("recommendations", sections[0].filters.selected("jm_browse"))
            assertEquals("latest", sections[1].filters.selected("jm_browse"))
            assertEquals("ranking", sections[2].filters.selected("jm_browse"))
            assertEquals("views", sections[2].filters.sort("sort")?.selectedValue)
            assertEquals("images", sections[3].filters.sort("sort")?.selectedValue)
            assertEquals("likes", sections[4].filters.sort("sort")?.selectedValue)
            assertTrue(source.getFilters().filters.isNotEmpty())
        } finally {
            source.close()
        }
    }

    @Test
    fun imageCandidatesOnlyRewriteTrustedJmMediaPathsAndPreserveQuery() {
        val image = JmImage(
            "123",
            "421926",
            "00001.webp",
            "https://cdn-original.example/media/photos/123/00001.webp",
            "v=7",
            1,
        )

        val candidates = JmComicMapping.imageCandidates(
            image,
            listOf("cdn-fallback.example", "not a host", "cdn-third.example"),
            maxAttempts = 4,
        )

        assertEquals(3, candidates.size)
        assertEquals("https://cdn-original.example/media/photos/123/00001.webp?v=7", candidates[0].getDownloadUrl())
        assertEquals("https://cdn-fallback.example/media/photos/123/00001.webp?v=7", candidates[1].getDownloadUrl())
        assertEquals("https://cdn-third.example/media/photos/123/00001.webp?v=7", candidates[2].getDownloadUrl())
    }

    @Test
    fun imageCandidateLimitIncludesOriginalHost() {
        val image = JmImage(
            "123", "421926", "00001.webp",
            "https://cdn-original.example/media/photos/123/00001.webp", "v=7", 1,
        )

        val candidates = JmComicMapping.imageCandidates(
            image,
            listOf("cdn-fallback.example", "cdn-third.example"),
            maxAttempts = 2,
        )

        assertEquals(2, candidates.size)
        assertEquals("https://cdn-fallback.example/media/photos/123/00001.webp?v=7", candidates[1].getDownloadUrl())
    }

    @Test
    fun imageCandidatesDoNotRewriteUntrustedPath() {
        val image = JmImage(
            "123",
            "421926",
            "00001.webp",
            "https://cdn-original.example/not-jm-media/123/00001.webp",
            "v=7",
            1,
        )

        val candidates = JmComicMapping.imageCandidates(
            image = image,
            imageDomains = listOf("cdn-fallback.example"),
            maxAttempts = 4,
        )

        assertEquals(listOf(image), candidates)
    }
}
