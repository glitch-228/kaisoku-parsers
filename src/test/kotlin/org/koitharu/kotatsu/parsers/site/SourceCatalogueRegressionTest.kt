package org.koitharu.kotatsu.parsers.site

import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.all.Manhwa210
import org.koitharu.kotatsu.parsers.site.all.PixivTarget
import org.koitharu.kotatsu.parsers.site.all.pixivRating
import org.koitharu.kotatsu.parsers.site.en.MangaPill
import org.koitharu.kotatsu.parsers.site.all.QToonParser
import org.koitharu.kotatsu.parsers.site.all.XComic
import org.koitharu.kotatsu.parsers.site.madara.id.LumosKomik
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.site.en.MangaKatana
import org.koitharu.kotatsu.parsers.site.madara.en.AllPornComic
import org.koitharu.kotatsu.parsers.site.madara.fr.MangaScantrad
import org.koitharu.kotatsu.parsers.site.mangareader.id.YuriLab

internal class SourceCatalogueRegressionTest {

	@Test
	fun pixivTargetsAndRestrictions() {
		assertEquals(PixivTarget.Series("123"), PixivTarget.fromUri("https://www.pixiv.net/en/user/7/series/123"))
		assertEquals(null, PixivTarget.fromUri("https://www.pixiv.net/artworks/bad"))
		assertEquals(null, PixivTarget.fromUri("https://example.org/artworks/123"))
		assertEquals(ContentRating.SAFE, pixivRating(org.json.JSONObject().put("x_restrict", 0)))
		assertEquals(ContentRating.ADULT, pixivRating(org.json.JSONObject().put("x_restrict", 2)))
		assertEquals(ContentRating.ADULT, pixivRating(org.json.JSONObject()))
	}

	@Test
	fun mangaPillDetailsPreserveUploadGroups() = runTest {
		val context = MockContext { request ->
			htmlResponse(request, """
				<div class="container"><h1>Title</h1></div>
				<div id="chapters"><a href="/abc">Group 1 Chapter 2</a></div>
			""".trimIndent())
		}
		val parser = MangaPill(context)
		val details = parser.getDetails(seedManga().copy(url = "/manga/example", source = parser.source))
		assertEquals("Title", details.title)
		assertEquals("Group 1", details.chapters.orEmpty().single().branch)
	}

	@Test
	fun manhwa210OnlySupportsOneGenre() {
		val parser = Manhwa210(MockContext { error("Unexpected request") })
		assertEquals(false, parser.filterCapabilities.isMultipleTagsSupported)
	}

	@Test
	fun mangaKReadsBothImageListsAndPageObjects() = runTest {
		for (pages in listOf(""""images":["https://img.example/1.jpg"]""", """"images":[],"pages":[{"url":"https://img.example/1.jpg"}]""")) {
			val context = MockContext { request ->
				htmlResponse(request, """<script id="__NEXT_DATA__">{"props":{"pageProps":{"initialChapter":{$pages}}}}</script>""")
			}
			val parser = org.koitharu.kotatsu.parsers.site.en.MangaK(context)
			val chapter = MangaChapter(1L, null, 1f, 0, "/titles/book/chapter", null, 0L, null, parser.source)
			assertEquals("https://img.example/1.jpg", parser.getPages(chapter).single().url)
		}
	}

	@Test
	fun exactSearchRedirectUsesCanonicalKatanaPath() = runTest {
		val context = MockContext { request ->
			assertEquals("One & Two", request.url.queryParameter("search"))
			assertEquals("m_name", request.url.queryParameter("search_by"))
			val redirected = request.newBuilder().url("https://mangakatana.com/manga/one-two.123").build()
			htmlResponse(redirected, "<div id='single_book'><h1>One and Two</h1></div>")
		}
		val result = MangaKatana(context).getList(0, SortOrder.UPDATED, MangaListFilter(query = "One & Two"))
		assertEquals("/manga/one-two.123", result.single().url)
		assertEquals("One and Two", result.single().title)
	}

	@Test
	fun scantradPrefersReaderImageAndFallsBackToOrdinarySource() = runTest {
		val context = MockContext { request ->
			htmlResponse(request, """
				<div class="main-col-inner"><div class="reading-content">
					<div class="page-break"><img src="/placeholder" data-mst-reader-src="/first.jpg"></div>
					<div class="page-break"><img src="/second.jpg"></div>
				</div></div>
			""".trimIndent())
		}
		val parser = MangaScantrad(context)
		val chapter = MangaChapter(1L, null, 1f, 0, "/manga/test/", null, 0L, null, parser.source)
		assertEquals(listOf("/first.jpg", "/second.jpg"), parser.getPages(chapter).map { it.url })
	}

	@Test
	fun qtoonOnlyOffersChaptersInSelectedLanguage() = runTest {
		val context = MockContext { request ->
			assertEquals("es", request.url.queryParameter("lang"))
			htmlResponse(request, """
				<ul id="episode-list">
					<li data-ep-num="2"><div class="ch-langs"><a data-lang="en" href="/en-2">Two</a></div></li>
					<li data-ep-num="1"><div class="ch-langs">
						<a data-lang="en" href="/en-1">One</a><a data-lang="es" href="/es-1">Uno</a>
					</div></li>
				</ul>
			""".trimIndent())
		}
		val details = QToonParser.Spanish(context).getDetails(seedManga())
		assertEquals("/es-1", details.chapters?.single()?.url)
	}

	@Test
	fun yuriLabCombinesGenreFiltersWithSearchAndUsesTheCurrentHost() = runTest {
		val context = MockContext { request ->
			assertEquals("yurilab.top", request.url.host)
			assertEquals("/page/2/", request.url.encodedPath)
			assertEquals("A & B", request.url.queryParameter("s"))
			assertEquals(setOf("12", "21"), request.url.queryParameterValues("genre[]").toSet())
			assertEquals("1", request.url.queryParameter("op"))
			htmlResponse(request, """
				<div class="manga__item"><div class="post-title">
					<h3><a href="/series/one/">One</a></h3><p>Excerpt</p>
				</div></div>
			""".trimIndent())
		}
		val parser = YuriLab(context)
		val tags = setOf(MangaTag("A", "12", parser.source), MangaTag("B", "21", parser.source))
		val filter = MangaListFilter(query = "A & B", tags = tags)
		val item = parser.getList(30, SortOrder.UPDATED, filter).single()
		assertEquals("One", item.title)
		assertEquals(ContentRating.ADULT, item.contentRating)
	}

	@Test
	fun archiveAndSearchUseTheSameIdForTheSameComic() = runTest {
		val context = MockContext { request ->
			if (request.method == "POST") {
				assertEquals("/wp-admin/admin-ajax.php", request.url.encodedPath)
				htmlResponse(request, """
					<div class="item" data-id="7"><h3>
						<a class="asp_res_url" href="https://allporncomic.com/porncomic/one/">One</a>
					</h3></div>
				""".trimIndent())
			} else {
				assertEquals("/porncomic/", request.url.encodedPath)
				htmlResponse(request, """
					<div class="page-item-detail"><h3 class="mdr-cg-title">
						<a href="/porncomic/one/">One</a>
					</h3></div>
				""".trimIndent())
			}
		}
		val parser = AllPornComic(context)
		val listed = parser.getList(0, SortOrder.UPDATED, MangaListFilter.EMPTY).single()
		val found = parser.getList(0, SortOrder.UPDATED, MangaListFilter(query = "One")).single()
		assertEquals("One", listed.title)
		assertEquals(listed.id, found.id)
		assertEquals(ContentRating.ADULT, found.contentRating)
	}

	@Test
	fun sharedXComicTitlesKeepLocaleIdentityAndRejectAmbiguousLinks() {
		val parser = XComic(MockContext { error("Unexpected request") })
		fun key(path: String) = parser.titleKey("https://xcomic.me/$path".toHttpUrl())
		assertEquals("abc12", key("title/abc12-name/"))
		assertEquals("abc12:pt_br", key("title/abc12?tl=pt-BR"))
		assertEquals(null, key("title/abc12?tl=en,fr"))
		assertEquals(null, key("title/abc12?tl=unknown"))
		assertEquals(null, key("title/abc12/1"))
		assertEquals(null, parser.titleKey("https://example.org/title/abc12".toHttpUrl()))
	}

	@Test
	fun retiredLumosEntriesNeverRefreshAgainstUnrelatedTitles() = runTest {
		val parser = LumosKomik(MockContext { error("Unexpected request for a retired URL") })
		val saved = seedManga().copy(url = "/komik/example/", source = parser.source)
		val chapter = MangaChapter(2L, null, 1f, 0, "/example-chapter-1/", null, 0L, null, parser.source)
		check(runCatching { parser.getDetails(saved) }.exceptionOrNull() is ParseException)
		check(runCatching { parser.getPages(chapter) }.exceptionOrNull() is ParseException)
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
		source = MangaParserSource.QTOON_ES,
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
