package org.koitharu.kotatsu.parsers.site.galleryadults.all

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.HttpUrl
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
import org.koitharu.kotatsu.parsers.site.madara.en.HentaixYuri

internal class ReleasedGallerySourcesTest {
    @Test
    fun `detail refresh does not erase a bracketed gallery title`() = runTest {
        val parser = Hentai3(Context { url ->
            if (url.encodedPath.startsWith("/d/")) """<div class='desc'><h1>[Only title]</h1></div>
                <a class='main-cover' href='/d/2/1'>Read</a>"""
            else """<div class='doujin'><a href='/d/2/'><span class='title'>[Only title]</span></a></div>"""
        })
        val seed = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).single()
        val details = parser.getDetails(seed)
        assertEquals(seed.title, details.title)
        assertEquals(seed.id, details.id)
    }

    @Test
    fun `latest galleries exclude teasers preserve IDs and retain bracketed titles`() = runTest {
        val requests = mutableListOf<HttpUrl>()
        fun card(id: Int, title: String) = """<div class='doujin'><a href='/d/$id/'>
            <img src='https://cdn.example/$id.jpg'><span class='title'>$title</span></a></div>"""
        val parser = Hentai3(Context { url ->
            requests += url
            """<div class='listing-container text-center'>${card(1, "Teaser")}</div>
                <div class='listing-container'>${card(2, "[Only title]")}${card(2, "[Only title]")}</div>"""
        })
        val latest = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).single()
        assertEquals("/d/2/", latest.url)
        assertEquals("[Only title]", latest.title)
        val search = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter(query = "exact phrase"))
        assertEquals(setOf("Teaser", "[Only title]"), search.map { it.title }.toSet())
        assertEquals(latest.id, search.last().id)
        assertEquals("exact phrase", requests.last().queryParameter("q"))
        assertNull(requests.first().queryParameter("q"))
    }

    @Test
    fun `typed tags retain old keys authors and working search fields`() = runTest {
        val requests = mutableListOf<HttpUrl>()
        val gallery = """{"id":42,"title":{"english":"Example"},"tags":[
            {"type":"tag","name":"action"},{"type":"artist","name":"Artist","slug":"artist-slug"},
            {"type":"parody","name":"Example Series","slug":"example-series"},
            {"type":"character","name":"person one","slug":"person-one"},
            {"type":"language","name":"english"}]}"""
        val parser = NHentaiParser(Context { url ->
            requests += url
            when {
                url.encodedPath.endsWith("/config") -> "{}"
                url.encodedPath.contains("/galleries/") -> gallery
                else -> """{"result":[$gallery]}"""
            }
        })
        val manga = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).single()
        val details = parser.getDetails(manga)
        assertEquals(manga.id, details.id)
        assertEquals(listOf("character:person-one", "parody:example-series", "artist:artist-slug", "action", "english"),
            details.tags.map { it.key })
        assertEquals(setOf("Artist"), details.authors)
        assertEquals("English", details.chapters.orEmpty().single().branch)
        parser.getListPage(1, SortOrder.UPDATED, MangaListFilter(tags = details.tags.filter { it.key.startsWith("artist:") }.toSet()))
        assertEquals("artist:\"artist-slug\"", requests.last().queryParameter("query"))
    }

    @Test
    fun `rebuilt search starts on the first page without skipping results`() = runTest {
        val requests = mutableListOf<HttpUrl>()
        val parser = HentaixYuri(Context { url ->
            requests += url
            """<div class='type-wp-manga'><div class='c-blog_item'>
                <h4><a href='/manga/example/'>Example</a></h4><img src='https://cdn.example/cover.webp'>
                </div></div>""".trimIndent()
        })
        val filter = MangaListFilter(query = "example")
        val first = parser.getListPage(1, SortOrder.UPDATED, filter).single()
        parser.getListPage(2, SortOrder.UPDATED, filter)
        assertEquals(listOf("/", "/page/2/"), requests.map { it.encodedPath })
        assertEquals("/manga/example/", first.url)
        assertEquals(ContentRating.ADULT, first.contentRating)
    }

    private class Context(response: (HttpUrl) -> String) : MangaLoaderContext() {
        override val cookieJar: CookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response(request.url).toResponseBody("text/html".toMediaType())).build()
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
