package org.koitharu.kotatsu.parsers

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.all.FSIComicsEN
import org.koitharu.kotatsu.parsers.site.ar.DespairManga
import org.koitharu.kotatsu.parsers.site.madara.ar.RocksManga
import org.koitharu.kotatsu.parsers.site.madara.ar.LekManga
import org.koitharu.kotatsu.parsers.site.mangareader.id.WestmangaParser
import org.koitharu.kotatsu.parsers.site.vmp.es.VerComicsPorno
import org.koitharu.kotatsu.parsers.util.generateUid
import java.util.concurrent.CopyOnWriteArrayList

internal class NovemberStablePortsTest {
    @Test fun `Rocks keeps old and current reader geometry identities`() = runTest {
        for (cls in listOf("preload-image", "page-img")) {
            val parser = RocksManga(Context { "<div id='ch-images'><img class='$cls' src='https://cdn.test/one.webp'></div>" })
            val page = parser.getPages(chapter(parser.source)).single()
            assertEquals("https://cdn.test/one.webp", page.url)
            assertEquals(parser.generateUid(page.url), page.id)
        }
    }

    @Test fun `Rocks still rejects an empty reader instead of inventing a page`() = runTest {
        val parser = RocksManga(Context { "<div id='ch-images'></div>" })
        assertThrows(org.koitharu.kotatsu.parsers.exception.ParseException::class.java) {
            kotlinx.coroutines.runBlocking { parser.getPages(chapter(parser.source)) }
        }
    }

    @Test fun `Spanish layout keeps saved title chapter and image identities`() = runTest {
        val ctx = Context { request -> if (request.url.encodedPath.contains("/page/")) {
            """<section class='pp-section'><article class='pp-card'><a class='pp-card-link' href='/saved-title/'>
            <h3 class='pp-card-title'>Saved</h3><img src='/cover.jpg'></a></article></section>"""
        } else """<article class='pp-single'><div class='pp-comic-content'>
            <img data-src='' src='https://cdn.test/one.webp'></div></article>""" }
        val parser = VerComicsPorno(ctx)
        val entry = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).single()
        assertEquals(parser.generateUid("/saved-title/"), entry.id)
        assertEquals("/sex-comics/page/1", ctx.requests.first().url.encodedPath)
        val details = parser.getDetails(entry)
        val chapter = details.chapters!!.single()
        assertEquals(entry.id, chapter.id)
        assertEquals(1f, chapter.number)
        val page = parser.getPages(chapter).single()
        assertEquals(parser.generateUid("https://cdn.test/one.webp"), page.id)
        assertEquals(ContentRating.ADULT, details.contentRating)
    }

    @Test fun `Spanish pinned random entries and missing image attributes do not enter reading`() = runTest {
        val parser = VerComicsPorno(Context {
            """<section class='pp-section'><article class='pp-card pp-card-pinned'><a class='pp-card-link' href='/ad/'>
            <h3 class='pp-card-title'>Ad</h3></a></article></section>
            <article class='pp-single'><div class='pp-comic-content'><img><img src='data:image/png;base64,AA'></div></article>"""
        })
        assertTrue(parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).isEmpty())
        assertTrue(parser.getPages(chapter(parser.source)).isEmpty())
    }

    @Test fun `FSI search normalizes rendered punctuation and keeps filters under popularity`() = runTest {
        val ctx = Context { "[]" }
        val parser = FSIComicsEN(ctx)
        parser.getListPage(2, SortOrder.POPULARITY, MangaListFilter(query = "Dreaming Of Mom – Jackerman",
            tags = setOf(MangaTag("Genre", "3,4", parser.source))))
        val url = ctx.requests.single().url
        assertEquals("Dreaming Of Mom   Jackerman", url.queryParameter("search"))
        assertEquals("3,4", url.queryParameter("categories"))
        assertEquals("2", url.queryParameter("page"))
        assertTrue(url.encodedPath.endsWith("/posts"))
    }

    @Test fun `FSI IDs remain path based and known adult content stays classified`() = runTest {
        val parser = FSIComicsEN(Context {
            """[{"link":"https://fsicomics.com/saved/","title":{"rendered":"Title &amp; Name"},"categories":[]}]"""
        })
        val entry = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).single()
        assertEquals("Title & Name", entry.title)
        assertEquals(parser.generateUid("/saved/"), entry.id)
        assertEquals(ContentRating.ADULT, entry.contentRating)
    }

    @Test fun `Despair explicit chapter limits preserve UUID identities and fractional numbers`() = runTest {
        val ctx = Context { request -> if (request.url.encodedPath.endsWith("/manga_works")) {
            """[{"id":"work-id","slug":"saved","title_ar":"Title"}]"""
        } else """[{"id":"chapter-uuid","chapter_number":1.5,"title":"Part"}]""" }
        val parser = DespairManga(ctx)
        val saved = manga(parser.source)
        val details = parser.getDetails(saved)
        assertEquals(saved.id, details.id)
        val chapter = details.chapters!!.single()
        assertEquals(parser.generateUid("chapter-uuid"), chapter.id)
        assertEquals(1.5f, chapter.number)
        assertEquals("1000", ctx.requests.last().url.queryParameter("limit"))
    }

    @Test fun `WestManga coalesces the session token while retaining slug and image identities`() = runTest {
        val ctx = Context { request -> when (request.url.encodedPath) {
            "/api/visit-token" -> """{"token":"anonymous-fixture","expires_at":4102444800}"""
            "/api/v/old-chapter" -> """{"data":{"images":["https://cdn.test/first.webp"]}}"""
            else -> """{"data":[{"slug":"old-title","title":"Saved","cover":"/cover.jpg"}]}"""
        } }
        val parser = WestmangaParser(ctx)
        val entry = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter(query = "Saved")).single()
        assertEquals(parser.generateUid("old-title"), entry.id)
        assertEquals("/manga/old-title/", entry.url)
        assertEquals("updated_at", ctx.requests.last().url.queryParameter("sort"))
        assertEquals("anonymous-fixture", ctx.requests.last().header("X-WM-Visit"))
        val page = parser.getPages(chapter(parser.source).copy(url = "/old-chapter/")).single()
        assertEquals(parser.generateUid("https://cdn.test/first.webp"), page.id)
        assertEquals(1, ctx.requests.count { it.url.encodedPath == "/api/visit-token" })
    }

    @Test fun `WestManga does not continue discovery after cancelling token acquisition`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val ctx = Context {
            entered.complete(Unit)
            Thread.sleep(200)
            """{"token":"anonymous-fixture","expires_at":4102444800}"""
        }
        val parser = WestmangaParser(ctx)
        val request = async { parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()) }
        entered.await()
        request.cancelAndJoin()
        assertTrue(request.isCancelled)
        assertEquals(listOf("/api/visit-token"), ctx.requests.map { it.url.encodedPath })
    }

    @Test fun `FSI malformed category cycles terminate without recursive stack growth`() = runTest {
        val parser = FSIComicsEN(Context {
            """[{"id":1,"parent":318,"name":"Root","slug":"root"},
            {"id":2,"parent":1,"name":"Child","slug":"child"},
            {"id":1,"parent":2,"name":"Root","slug":"root"}]"""
        })
        val tags = parser.getFilterOptions().availableTags
        assertTrue(tags.any { it.title == "Root" && it.key == "1,2" })
    }

    @Test fun `Mangalek keeps the known title when an injected denial heading precedes valid metadata`() = runTest {
        val parser = LekManga(Context { """<h1>Access Denied</h1><li class='wp-manga-chapter'>
            <a href='/manga/saved/1/'>Chapter 1</a></li>""" })
        val saved = manga(parser.source)
        val details = parser.getDetails(saved)
        assertEquals(saved.title, details.title)
        assertEquals(saved.id, details.id)
    }

    @Test fun `Mangalek rejects a real denial instead of publishing an empty chapter refresh`() {
        val parser = LekManga(Context { "<h1>Access Denied</h1>" })
        assertThrows(org.koitharu.kotatsu.parsers.exception.ParseException::class.java) {
            kotlinx.coroutines.runBlocking { parser.getDetails(manga(parser.source)) }
        }
    }

    private fun manga(source: MangaSource) = Manga(id = 42, title = "Saved", altTitles = emptySet(),
        url = "/series/saved", publicUrl = "https://fixture.test/series/saved", rating = RATING_UNKNOWN,
        contentRating = null, coverUrl = null, tags = emptySet(), state = null, authors = emptySet(), source = source)
    private fun chapter(source: MangaSource) = MangaChapter(9, "Chapter", 1f, 0, "/chapter", null, 0, null, source)

    private class Context(private val body: (Request) -> String) : MangaLoaderContext() {
        val requests = CopyOnWriteArrayList<Request>()
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(chain.request()).toResponseBody()).build()
        }.build()
        override fun getConfig(source: MangaSource) = SourceConfigMock()
        override fun getDefaultUserAgent() = "test"
        override suspend fun evaluateJs(script: String): String? = null
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap) = error("unused")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
    }
}
