package org.koitharu.kotatsu.parsers.site.all

import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.*
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.*

internal class MangaParkTvTest {
    @Test fun `released catalogue remains distinct from old MangaPark and supports reading`() = runTest {
        val parser = MangaParkTv(Context())
        assertNotEquals(MangaParserSource.MANGAPARK, parser.source)
        val title = parser.getList(0, SortOrder.POPULARITY, MangaListFilter()).single()
        assertEquals(ContentRating.ADULT, title.contentRating)
        val details = parser.getDetails(title)
        assertEquals(title.id, details.id)
        assertTrue(details.description!!.contains("Synopsis"))
        val chapter = details.chapters!!.single()
        assertTrue(chapter.url.startsWith("/manhwa/fixture/chapter-1"))
        val page = parser.getPages(chapter).single()
        assertTrue(parser.getPageUrl(page).endsWith("page.webp"))
        val search = parser.getList(0, SortOrder.POPULARITY, MangaListFilter(query = "Fixture"))
        assertEquals(title.id, search.single().id)
    }
    private class Context : MangaLoaderContext() {
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val html = """<h1>Fixture</h1><div class='page-item-detail'><a href='/manhwa/fixture/'><img src='/cover.webp'></a><div class='item-summary'><h3>Fixture</h3></div></div>
                <div class='description-summary'><div class='summary__content'>Synopsis</div></div>
                <div class='listing-chapters_wrap'><li class='wp-manga-chapter'><a href='/manhwa/fixture/chapter-1'>Chapter 1</a></li></div>
                <div class='main-col-inner'><div class='reading-content'><div class='page-break'><img src='https://mangapark.tv/page.webp'></div></div></div>"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(html.toResponseBody()).build()
        }.build()
        override fun getConfig(source: MangaSource) = SourceConfigMock()
        override fun getDefaultUserAgent() = "test"
        override suspend fun evaluateJs(script: String): String? = null
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap) = error("unused")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
    }
}
