package com.lume.app.data.source

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BaoziParsingTest {
    @Test
    fun parsesSearchCardsAndCoverUrls() {
        val html = """<div><a href="/comic/demo" title="作品甲"><img data-src="https://img.example/cover.jpg"></a></div>"""
        val rows = BaoziParsing.list(Jsoup.parse(html), "https://mirror.example")
        assertEquals(1, rows.size)
        assertEquals("作品甲", rows.single().title)
        assertEquals("/comic/demo", rows.single().id)
        assertEquals("https://img.example/cover.jpg", rows.single().coverUrl)
    }

    @Test
    fun skipsAmpMustacheTemplatesAndUnresolvedCoverUrls() {
        val html = """<template type="amp-mustache">
          <div class="comics-card"><a href="/comic/{{comic_id}}" title="{{name}}">
            <amp-img src="https://static-tw.baozimh.com/cover/{{comic_id}}.jpg?w=285&amp;h=375&amp;q=100"></amp-img>
          </a></div>
        </template>
        <div class="comics-card"><a href="/comic/concrete-title" title="具体作品">
          <amp-img src="https://static-tw.baozimh.com/cover/{{comic_id}}.jpg?w=285&amp;h=375&amp;q=100"></amp-img>
        </a></div>"""

        val rows = BaoziParsing.list(Jsoup.parse(html), "https://www.webmota.com")

        assertEquals(1, rows.size)
        assertEquals("具体作品", rows.single().title)
        assertEquals("/comic/concrete-title", rows.single().id)
        assertNull(rows.single().coverUrl)
    }

    @Test
    fun parsesPopularAmpCoverFromOuterImageInsteadOfItsPlaceholder() {
        val html = """<div class="comics-card"><a href="/comic/demo" title="作品甲">
          <amp-img src="https://static-tw.baozimh.com/cover/demo.jpg?w=285&amp;h=375&amp;q=100">
            <amp-img placeholder src="https://static-tw.baozimh.com/cover/default_cover.png">
              <img src="https://static-tw.baozimh.com/cover/default_cover.png">
            </amp-img>
            <amp-img fallback src="https://static-tw.baozimh.com/cover/default_cover.png"></amp-img>
            <img src="https://static-tw.baozimh.com/cover/demo.jpg?w=285&amp;h=375&amp;q=100">
          </amp-img>
        </a></div>"""
        val row = BaoziParsing.list(Jsoup.parse(html), "https://www.webmota.com").single()
        assertEquals("https://static-tw.baozimh.com/cover/demo.jpg?w=285&h=375&q=100", row.coverUrl)
    }

    @Test
    fun parsesAmpDetailPosterWithoutChoosingItsPlaceholder() {
        val detail = Jsoup.parse("""<h1 class="comics-detail__title">作品甲</h1>
          <div class="comics-detail__poster">
            <amp-img src="https://static-tw.baozimh.com/cover/demo.jpg">
              <amp-img placeholder src="https://static-tw.baozimh.com/cover/default_cover.png">
                <img src="https://static-tw.baozimh.com/cover/default_cover.png">
              </amp-img>
            </amp-img>
          </div>""")
        val title = BaoziParsing.details(detail, "/comic/demo", "https://www.webmota.com")!!
        assertEquals("https://static-tw.baozimh.com/cover/demo.jpg", title.coverUrl)
    }

    @Test
    fun parsesDetailsChaptersAndReaderImages() {
        val detail = Jsoup.parse("""<h1 class="comics-detail__title">一人之下</h1>
          <meta property="og:image" content="https://img.example/cover.jpg">
          <div class="comics-detail__author">作者甲</div><div class="comics-detail"><div class="tag-list"><span class="tag">冒险</span></div></div>
          <div class="comics-detail__desc">作品简介</div>
          <a class="comics-chapters__item" href="/user/page_direct?comic_id=demo&amp;section_slot=0&amp;chapter_slot=7">第8话</a>""")
        val title = BaoziParsing.details(detail, "/comic/demo", "https://mirror.example")!!
        assertEquals("一人之下", title.title)
        assertEquals("https://img.example/cover.jpg", title.coverUrl)
        assertTrue(title.genres.isNotEmpty())
        val chapters = BaoziParsing.chapters(detail, "/comic/demo", "https://mirror.example/comic/demo")
        assertEquals(1, chapters.size)
        assertEquals("第8话", chapters.single().title)
        assertEquals("/comic/chapter/demo/0_7.html", chapters.single().url)

        val pages = BaoziParsing.pages(
            Jsoup.parse("""<amp-img class="comic-contain__item" data-src="https://img.example/1.jpg"></amp-img>
              <img class="comic-contain__item" src="https://img.example/2.jpg">"""),
            "https://mirror.example",
        )
        assertEquals(2, pages.size)
        assertEquals("https://img.example/1.jpg", pages.first().imageUrl)
        val mirrored = BaoziParsing.pages(
            Jsoup.parse("""<img class="comic-contain__item" src="https://s2.bzcdn.net/scomic/demo/0/1.jpg">"""),
            "https://www.webmota.com",
        )
        assertEquals("https://static-tw.baozimh.com/scomic/demo/0/1.jpg", mirrored.single().imageUrl)
    }
}
