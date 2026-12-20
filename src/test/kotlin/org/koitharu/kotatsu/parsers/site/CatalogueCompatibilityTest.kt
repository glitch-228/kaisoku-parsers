package org.koitharu.kotatsu.parsers.site

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.mangahub.mangaHubChapter
import org.koitharu.kotatsu.parsers.site.mangahub.mangaHubPages
import org.koitharu.kotatsu.parsers.site.en.Mangadotnet
import org.koitharu.kotatsu.parsers.site.es.nsfw.Submanhwa
import org.koitharu.kotatsu.parsers.site.fr.AnimeSama

internal class CatalogueCompatibilityTest {
	@Test fun oldAndCurrentPlainMangaHubShapes() {
		assertEquals("demo" to 2.5f, mangaHubChapter("demo::2.5"))
		assertEquals("demo" to 2.5f, mangaHubChapter("/chapter/demo/chapter-2.5/"))
		assertEquals(null, mangaHubChapter("demo::NaN"))
		for (pages in listOf("""{"p":"a/","i":["1.jpg"]}""", """{"0":"a/1.jpg"}""", """["a/1.jpg"]""")) {
			assertEquals(listOf("a/1.jpg"), mangaHubPages(pages))
		}
	}

	@Test fun numericChaptersAndCyclicReferences() = runTest {
		val parser = Mangadotnet(MockContext { request ->
			val data = if ("chapters/list" in request.url.encodedPath) {
				"""[{"id":123,"chapter_number":1}]"""
			} else {
				"""[{"pages/MangaDetailPage":1},{"data":2},{"mangaData":3},{"manga":4},{"title":5,"cycle":6},"Demo",[6]]"""
			}
			htmlResponse(request, data)
		})
		val details = parser.getDetails(seedManga().copy(url = "10", source = parser.source))
		assertEquals("Demo", details.title)
		assertEquals("123", org.json.JSONObject(details.chapters!!.single().url).getString("id"))
	}

	@Test fun newAnimeSamaCardsProduceCanonicalPaths() = runTest {
		val parser = AnimeSama(MockContext { request ->
			htmlResponse(request, """<div id="containerAjoutsScans"><div data-url="/catalogue/demo/scan/vf/" data-nom="Demo"></div></div>""")
		})
		val title = parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
		assertEquals("/catalogue/demo/", title.url)
		assertEquals("Demo", title.title)
	}

	@Test fun submanhwaSearchUsesLibraryFilters() = runTest {
		val parser = Submanhwa(MockContext { request ->
			assertEquals("/biblioteca", request.url.encodedPath)
			assertEquals("A & B", request.url.queryParameter("search"))
			assertEquals("5", request.url.queryParameter("genre"))
			htmlResponse(request, """<a class="lib-card" href="/serie/demo"><span class="lib-title">Demo</span></a>""")
		})
		val tag = MangaTag("Demo", "5", parser.source)
		val title = parser.getList(0, SortOrder.UPDATED, MangaListFilter(query = "A & B", tags = setOf(tag))).single()
		assertEquals("/serie/demo", title.url)
		assertEquals("Demo", title.title)
		assertEquals(ContentRating.ADULT, title.contentRating)
	}

	private fun seedManga() = Manga(
		id = 1L,
		title = "Detail Manga",
		altTitles = emptySet(),
		url = "/manga/test",
		publicUrl = "https://qtoon.org/manga/test",
		rating = RATING_UNKNOWN,
		contentRating = null,
		coverUrl = null,
		tags = emptySet(),
		state = null,
		authors = emptySet(),
		source = MangaParserSource.MANGADOTNET,
	)

	private class MockContext(
		private val handler: (Request) -> Response,
	) : MangaLoaderContext() {

		override val httpClient: OkHttpClient = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val request = chain.request()
				handler(request)
			}
			.build()

		override val cookieJar: CookieJar = CookieJar.NO_COOKIES

		@Deprecated("Provide a base url")
		override suspend fun evaluateJs(script: String): String? = throw UnsupportedOperationException()

		override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? =
			throw UnsupportedOperationException()

		override fun getDefaultUserAgent(): String = "TestAgent/1.0"

		override fun getConfig(source: MangaSource) = SourceConfigMock()

		override fun createBitmap(width: Int, height: Int): Bitmap = throw UnsupportedOperationException()

		override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response
	}

	private fun htmlResponse(request: Request, body: String): Response = Response.Builder()
		.request(request)
		.protocol(Protocol.HTTP_1_1)
		.code(200)
		.message("OK")
		.body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
		.build()
}
