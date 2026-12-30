package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.generateUid

internal class AtsumaruSearchTest {
    @Test
    fun `all listing orders use accepted rating filter and one sort parameter`() = runTest {
        val context = Context()
        val parser = Atsumaru(context)
        val sorts = mapOf(
            SortOrder.POPULARITY to "trending:desc",
            SortOrder.UPDATED to "released:desc",
            SortOrder.ADDED to "dateAdded:desc",
            SortOrder.RELEVANCE to "chapterCount:desc",
        )
        for ((order, sort) in sorts) {
            val manga = parser.getListPage(1, order, MangaListFilter()).single()
            val url = context.requests.last().url
            assertEquals(listOf(sort), url.queryParameterValues("sort_by"))
            assertTrue(url.queryParameter("filter_by").orEmpty().contains("mbContentRating:!=`Pornographic`"))
            assertEquals(parser.generateUid("fixture"), manga.id)
            assertEquals("/manga/fixture", manga.url)
            assertEquals("https://atsu.moe/manga/fixture", manga.publicUrl)
        }
    }

    @Test
    fun `search preserves explicit safe and adult choices`() = runTest {
        val context = Context()
        val parser = Atsumaru(context)
        for ((ratings, selected) in listOf(
            setOf(ContentRating.SAFE) to "isAdult:=false",
            setOf(ContentRating.ADULT) to "isAdult:=true",
            setOf(ContentRating.SAFE, ContentRating.ADULT) to null,
        )) {
            parser.getListPage(2, SortOrder.UPDATED, MangaListFilter(query = "Fixture", contentRating = ratings))
            val url = context.requests.last().url
            val filter = url.queryParameter("filter_by").orEmpty()
            if (selected == null) assertFalse(filter.contains("isAdult")) else assertTrue(filter.contains(selected))
            assertTrue(filter.contains("mbContentRating:!=`Pornographic`"))
            assertEquals("Fixture", url.queryParameter("q"))
            assertEquals("2", url.queryParameter("page"))
        }
    }

    @Test
    fun `both Atsu adapters use the advertised Manhwa type`() = runTest {
        val context = Context()
        for (parser in listOf(Atsumaru(context), AtsuMoe(context))) {
            val result = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter(types = setOf(ContentType.MANHWA)))
            assertEquals(1, result.size)
            val filter = context.requests.last().url.queryParameter("filter_by").orEmpty()
            assertTrue(filter.contains("type:=[`Manhwa`]"))
            assertFalse(filter.contains("Manwha"))
        }
    }

    private class Context : MangaLoaderContext() {
        val requests = mutableListOf<Request>()
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request().also(requests::add)
            val invalid = request.url.queryParameter("filter_by").orEmpty().contains("mbContentRating:!=*")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (invalid) 400 else 200).message(if (invalid) "Bad Request" else "OK")
                .body((if (invalid) """{"message":"Filter value cannot be empty."}"""
                    else """{"hits":[{"document":{"id":"fixture","title":"Fixture"}}]}""").toResponseBody())
                .build()
        }.build()
        override fun getConfig(source: MangaSource) = SourceConfigMock()
        override fun getDefaultUserAgent() = "test"
        override suspend fun evaluateJs(script: String): String? = null
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("unused")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
    }
}
