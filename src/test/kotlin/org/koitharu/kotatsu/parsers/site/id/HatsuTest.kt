package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*

internal class HatsuTest {
    @Test
    fun `catalogue details filters and reader retain native identities and page order`() = runTest {
        val parser = Hatsu(Context())
        val options = parser.getFilterOptions()
        val action = options.availableTags.single { it.title == "Action" }
        assertEquals("genre-1", action.key)
        val manga = parser.getList(0, SortOrder.POPULARITY, MangaListFilter(tags = setOf(action))).single()
        assertEquals("/manga/example", manga.url)
        val details = parser.getDetails(manga)
        assertEquals(manga.id, details.id)
        assertEquals("Synopsis", details.description)
        assertEquals(setOf(action), details.tags)
        assertEquals(listOf(1f, 1.5f), details.chapters.orEmpty().map { it.number })
        val chapter = details.chapters.orEmpty().last()
        assertEquals("/manga/example/chapter-1.5", chapter.url)
        assertEquals(listOf("https://new.hatsu.to/images/first.webp", "https://cdn.example/second.webp"),
            parser.getPages(chapter).map { it.url })
    }

    private class Context : MangaLoaderContext() {
        override val cookieJar: CookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            val json = when (url.encodedPath) {
                "/api/user/genres" -> """{"success":true,"data":{"allGenres":[{"id":"genre-1","name":"Action"}]}}"""
                "/api/public/library/search" -> {
                    assertEquals("1", url.queryParameter("page"))
                    assertEquals("genre-1", url.queryParameter("genre"))
                    """{"success":true,"data":{"mangas":[{"slug":"example","title":"Example"}]}}"""
                }
                "/api/public/manga/example" -> """
                    {"success":true,"data":{"title":"Example","description":"<p>Synopsis</p>",
                    "metadata":{"genre":[{"id":"genre-1","name":"Action"}]},
                    "chapters":{"chapters":[{"number":1.5},{"number":1}]}}}
                """.trimIndent()
                "/api/public/chapter/1.5" -> {
                    assertEquals("example", url.queryParameter("mangaSlug"))
                    """{"success":true,"data":{"medias":[
                        {"pageNumber":2,"filePath":"https://cdn.example/second.webp"},
                        {"pageNumber":1,"filePath":"/images/first.webp"}]}}
                    """.trimIndent()
                }
                else -> error("Unexpected request: $url")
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
