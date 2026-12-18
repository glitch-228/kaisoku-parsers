package org.koitharu.kotatsu.parsers.site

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

import org.json.JSONObject
import org.koitharu.kotatsu.parsers.site.fr.RimuScans
import org.koitharu.kotatsu.parsers.site.madara.es.YuriOnline
import org.koitharu.kotatsu.parsers.site.madara.fr.MangasOrigines
import org.koitharu.kotatsu.parsers.util.generateUid

internal class CatalogueMigrationTest {
    @Test
    fun rimuReadsTheEntireOrderedChapterBeyondTheFirstImage() = runTest {
        val images = """{"images":[],"current":{"images":[{"url":"/2.webp","order":2},{"url":"/1.webp","order":1}]}}"""
        val html = """<img src="/uploads/mangas/x/chapters/1/1.webp">
            <script>self.__next_f.push([1,${JSONObject.quote(images)}])</script>"""
        val parser = RimuScans(Context { html })
        val chapter = MangaChapter(1L, null, 1f, 0, "/read/1", null, 0L, null, MangaParserSource.RIMUSCANS)
        val pages = parser.getPages(chapter)
        assertEquals(2, pages.size)
        assertTrue(pages[0].url.contains("%2F1.webp"))
        assertTrue(pages[1].url.contains("%2F2.webp"))
    }

    @Test
    fun oldOriginesIdsSurviveTheMoveAndLegacyPageQueriesStillWork() = runTest {
        val parser = MangasOrigines(Context { path ->
            when (path) {
                "/wp/oeuvres" -> """{"types":["manga"],"s":[[1,"Exemple","example","cover.jpg",0,0]]}"""
                "/wp/fiche/example" -> """{"s":{"chapitres":[{"slug":"chapitre-1"}]}}"""
                "/wp/chapitre/example/chapitre-1" -> """{"pages":[{"u":"1.webp"}]}"""
                else -> error(path)
            }
        })
        val manga = parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
        assertEquals(parser.generateUid("/oeuvre/example/"), manga.id)
        val details = parser.getDetails(manga)
        assertEquals(manga.id, details.id)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("/oeuvre/example/chapitre-1/"), chapter.id)
        val old = chapter.copy(url = chapter.url + "?style=list")
        assertEquals("https://mangaskai.com/i/w/1.webp", parser.getPages(old).single().url)
    }

    @Test
    fun yuriOnlineDeduplicatesTagKeys() = runTest {
        val tag = """<div class="checkbox"><input name="genre[]" value="action"><label>acción</label></div>"""
        val parser = YuriOnline(Context { """<div class="form-group checkbox-group">$tag$tag</div>""" })
        assertEquals("action", parser.getFilterOptions().availableTags.single().key)
    }

    private class Context(private val payload: (String) -> String) : MangaLoaderContext() {
        override val cookieJar: CookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val text = payload(request.url.encodedPath)
            val mime = if (text.startsWith("<")) "text/html" else "application/json"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(text.toResponseBody(mime.toMediaType())).build()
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
