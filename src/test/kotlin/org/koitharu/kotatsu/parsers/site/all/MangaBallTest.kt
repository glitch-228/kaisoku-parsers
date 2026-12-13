package org.koitharu.kotatsu.parsers.site.all

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.generateUid

internal class MangaBallTest {
    @Test
    fun `new chapter endpoint retains Kaisoku ids metadata and language registrations`() = runTest {
        val parser = MangaBallParser.English(Context())
        val manga = parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
        assertEquals("0123456789abcdef01234567", manga.url)
        assertEquals(parser.generateUid("0123456789abcdef01234567"), manga.id)
        assertEquals(ContentRating.ADULT, manga.contentRating)
        assertEquals(0.8f, manga.rating)
        val details = parser.getDetails(manga)
        assertEquals(manga.id, details.id)
        assertEquals(manga.url, details.url)
        assertEquals(setOf("Author", "Artist"), details.authors)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("chapter-id"), chapter.id)
        assertEquals("chapter-id", chapter.url)
        assertEquals(1.5f, chapter.number)
        assertEquals("Team", chapter.scanlator)
        assertEquals("https://cdn.example/page.webp", parser.getPages(chapter).single().url)
        for (name in listOf("MANGABALL_KA", "MANGABALL_LT", "MANGABALL_MN", "MANGABALL_MY")) {
            assertNotNull(MangaParserSource.valueOf(name))
        }
    }

    private class Context : MangaLoaderContext() {
        override val cookieJar: CookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val json = when (request.url.encodedPath) {
                "/api/v1/title/search-advanced" -> {
                    assertEquals("en", request.url.queryParameter("chapterLanguage"))
                    """{"data":[{"id":"0123456789abcdef01234567","slug":"example-title","name":"Example", "ratings":{"rating_average":8}, "tags":[{"id":"a","name":"adult"}]}]}"""
                }
                "/api/v1/title/detail/0123456789abcdef01234567" -> """
                    {"data":{"id":"0123456789abcdef01234567","name":"Example", "author":[{"name":"Author"}],
                    "artist":[{"name":"Artist"}]}}
                """.trimIndent()
                "/api/v1/chapter/chapter-listing-by-title-id" -> {
                    assertEquals("POST", request.method)
                    assertEquals("application/json", request.body?.contentType().toString())
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    assertEquals("0123456789abcdef01234567", JSONObject(buffer.readUtf8()).getString("title_id"))
                    """{"data":[{"id":"chapter-id","number":1.5,"lang":"en","group":{"name":"Team"}},
                    {"id":"other-language","number":1.5,"lang":"ru"}]}"""
                }
                "/api/v1/chapter-detail" -> {
                    assertEquals("chapter-id", request.url.queryParameter("chapter_id"))
                    """{"data":{"chapter":{"pages":["https://cdn.example/page.webp"]}}}"""
                }
                else -> error("Unexpected request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json.toResponseBody("application/json".toMediaType())).build()
        }.build()
        override fun getConfig(source: MangaSource): MangaSourceConfig = SourceConfigMock()
        override fun getDefaultUserAgent() = "test-agent"
        override suspend fun evaluateJs(script: String): String? = null
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null
        override fun createBitmap(width: Int, height: Int): Bitmap = MangaLoaderContextMock.createBitmap(width, height)
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response =
            MangaLoaderContextMock.redrawImageResponse(response, redraw)
    }
}
