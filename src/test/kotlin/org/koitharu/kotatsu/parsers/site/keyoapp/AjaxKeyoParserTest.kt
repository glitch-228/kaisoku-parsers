package org.koitharu.kotatsu.parsers.site.keyoapp

import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.en.GenzToons
import org.koitharu.kotatsu.parsers.site.en.MistScans
import org.koitharu.kotatsu.parsers.site.keyoapp.en.SuryaScans
import org.koitharu.kotatsu.parsers.site.keyoapp.en.TimelessToons
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.exception.ParseException

internal class AjaxKeyoParserTest {
    @Test
    fun `legacy title chapter and page identities survive domain migrations`() = runTest {
        for (factory in listOf<(Context) -> MangaParser>(::GenzToons, ::SuryaScans, ::MistScans, ::TimelessToons)) {
            val context = Context()
            val parser = factory(context)
            val listed = parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
            val absolute = parser is GenzToons || parser is MistScans
            val oldDomain = if (parser.source == MangaParserSource.MISTSCANS) "mistscans.com" else "genztoons.org"
            val prefix = if (absolute) "https://$oldDomain" else ""
            val titleUrl = "$prefix/series/example/"
            assertEquals(titleUrl, listed.url)
            assertEquals(parser.generateUid(titleUrl), listed.id)
            val saved = listed.copy(id = 123456L)
            val details = parser.getDetails(saved)
            assertEquals(saved.id, details.id)
            assertEquals(saved.url, details.url)
            val chapter = details.chapters.orEmpty().single()
            val chapterUrl = "$prefix/chapter/abc123-def456/"
            assertEquals(chapterUrl, chapter.url)
            assertEquals(parser.generateUid(chapterUrl), chapter.id)
            assertEquals(1.5f, chapter.number)
            val page = parser.getPages(chapter).single()
            assertEquals("https://cdn.example/page.jpg", page.url)
            assertEquals(parser.generateUid(if (absolute) "${chapter.id}-0" else page.url), page.id)
            val expectedHost = when (parser) {
                is MistScans -> "mistscans.org"
                is TimelessToons -> "timelesstoons.net"
                else -> "genztoons.net"
            }
            assertTrue(context.requests.all { it.host == expectedHost })
        }
    }

    @Test
    fun `search filters and pagination go to the server without a second catalogue download`() = runTest {
        val context = Context()
        val parser = GenzToons(context)
        parser.getList(20, SortOrder.RATING, MangaListFilter(query = "exact phrase",
            tags = setOf(MangaTag("Action", "action", parser.source)), states = setOf(MangaState.FINISHED)))
        val request = context.requests.single()
        assertEquals("20", request.queryParameter("offset"))
        assertEquals("exact phrase", request.queryParameter("q"))
        assertEquals("action", request.queryParameter("tag[]"))
        assertEquals("completed", request.queryParameter("status"))
        assertEquals("rating", request.queryParameter("sort"))
    }

    @Test
    fun `missing stable chapter identity fails instead of remapping saved progress`() {
        val parser = GenzToons(Context(chapterUid = ""))
        assertThrows(ParseException::class.java) {
            runTest {
                val seed = parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
                parser.getDetails(seed)
            }
        }
    }

    @Test
    fun `incomplete chapter response fails without returning a teaser`() {
        val parser = GenzToons(Context(chapterCount = 100))
        assertThrows(ParseException::class.java) {
            runTest { parser.getDetails(parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()) }
        }
    }

    @Test
    fun `foreign cards and prose are excluded without a title match merge`() = runTest {
        val context = Context(extraCards = card("https://foreign.example/example", "manga") + card("/novel", "novel"))
        assertEquals(1, GenzToons(context).getList(0, SortOrder.UPDATED, MangaListFilter()).size)
    }

    private class Context(
        val chapterUid: String = "def456",
        val chapterCount: Int = 2,
        val extraCards: String = "",
    ) : MangaLoaderContext() {
        val requests = mutableListOf<HttpUrl>()
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url
            val body = when {
                request.url.queryParameter("_ajax") != null -> JSONObject().put("html", card("/example", "manga") + extraCards).toString()
                request.url.queryParameter("_chapters_html") != null -> JSONObject()
                    .put("success", true).put("chapter_count", chapterCount)
                    .put("rows_html", """<a class='chapter-row' href='/example-chapter-2' data-ch-url='/example-chapter-2' data-ch-label='Chapter 2' data-ch-uid='paid' data-ch-paid='1'></a>
                        <a class='chapter-row' href='/example-chapter-1.5' data-ch-url='/example-chapter-1.5' data-ch-label='Chapter 1.5' data-ch-uid='$chapterUid'></a>""").toString()
                request.url.encodedPath.startsWith("/chapter/") -> """<img class='reader-page' data-src='https://cdn.example/page.jpg'>"""
                else -> """<h1>Example</h1><link rel='canonical' href='https://${request.url.host}/example'>
                    <div id='chapters-list' data-series-uid='abc123' data-series-slug='example'></div>"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/html".toMediaType())).build()
        }.build()
        override fun getConfig(source: MangaSource): MangaSourceConfig = SourceConfigMock()
        override fun getDefaultUserAgent() = "test-agent"
        override suspend fun evaluateJs(script: String): String? = error("Unexpected JS")
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = error("Unexpected JS")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("Unexpected bitmap")
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("Unexpected bitmap")
    }

    companion object {
        private fun card(url: String, type: String) = """<a href='$url' data-type='$type' data-status='ongoing'><h2>Example</h2><img src='https://cdn.example/cover.jpg'></a>"""
    }
}
