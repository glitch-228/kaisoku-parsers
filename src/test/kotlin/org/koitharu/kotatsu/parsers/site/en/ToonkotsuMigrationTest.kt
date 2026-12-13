package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.test_util.mangaOf

internal class ToonkotsuMigrationTest {
    @Test
    fun `new catalogue retains opaque upload editions and page ordering`() = runTest {
        val context = Context()
        val parser = Toonkotsu(context)
        val listed = parser.getList(0,SortOrder.UPDATED,MangaListFilter()).single()
        assertEquals("/manga/new-id",listed.url)
        assertEquals(parser.generateUid(listed.url),listed.id)
        val details = parser.getDetails(listed.copy(id=123456L))
        assertEquals(123456L,details.id)
        assertEquals(listed.url,details.url)
        val chapters = details.chapters.orEmpty()
        assertEquals(setOf("Alpha","Beta"),chapters.map { it.branch }.toSet())
        assertEquals(2,chapters.size)
        val pages = parser.getPages(chapters.first())
        assertEquals(2,pages.size)
        assertEquals("https://img.toonkotsu.com/api/page/edition-a~ch0001/data/0",pages[0].url)
        assertEquals(parser.generateUid("${chapters.first().url}/0"),pages[0].id)
    }

    @Test
    fun `chapter strings retain escaped quotes backslashes and nested bracket characters`() = runTest {
        val title = "A \"quoted\" [chapter] {with} \\ a path"
        val parser = Toonkotsu(Context(chapterTitle = title))
        val listed = parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
        val chapters = parser.getDetails(listed).chapters.orEmpty()
        assertEquals(2, chapters.size)
        assertEquals("Chapter 1: $title", chapters.first { it.branch == "Alpha" }.title)
    }

    @Test
    fun `previous catalogue requires manual relink without mutating or fetching saved records`() {
        val context = Context()
        val parser = Toonkotsu(context)
        val old = mangaOf(MangaParserSource.TOONKOTSU,"https://toonkotsu.com/title/old-hid")
        assertThrows(ParseException::class.java) { runTest { parser.getDetails(old) } }
        val chapter = MangaChapter(123L,null,1f,0,"/title/old-hid/12345",null,0,null,parser.source)
        assertThrows(ParseException::class.java) { runTest { parser.getPages(chapter) } }
        assertEquals("/title/old-hid",old.url)
        assertEquals(0,context.requests)
    }

    @Test
    fun `invalid page count cannot allocate an unbounded page list`() {
        val context = Context(pageCount=5001)
        val parser = Toonkotsu(context)
        val chapter = MangaChapter(123L,null,1f,0,"/read/edition-a~ch0001",null,0,null,parser.source)
        assertThrows(ParseException::class.java) { runTest { parser.getPages(chapter) } }
    }

    private class Context(val pageCount: Int = 2, val chapterTitle: String = "") : MangaLoaderContext() {
        var requests = 0
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request();requests++
            fun flight(json: Any) = "<script>self.__next_f.push(${JSONArray().put(1).put(json.toString())})</script>"
            val body = when {
                request.url.encodedPath == "/browse" -> """<article class='card'><a href='/manga/new-id'><span class='name-en'>Example</span></a></article>"""
                request.url.encodedPath.startsWith("/read/") -> flight(JSONObject().put("chapter",JSONObject().put("pages",pageCount)))
                else -> flight("""{"heads":["edition-a~","edition-b~"],"names":["Alpha","Beta"],"chapters":[{"id":"0|ch0001","label":"Ch. 1","title":${JSONObject.quote(chapterTitle)},"groups":[0]},{"id":"1|ch0001","label":"Ch. 1","groups":[1]}]}""")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(body.toResponseBody("text/html".toMediaType())).build()
        }.build()
        override fun getConfig(source: MangaSource) = SourceConfigMock()
        override fun getDefaultUserAgent() = "test-agent"
        override suspend fun evaluateJs(script: String): String? = error("Unexpected JS")
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = error("Unexpected JS")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("Unexpected bitmap")
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("Unexpected bitmap")
    }
}
