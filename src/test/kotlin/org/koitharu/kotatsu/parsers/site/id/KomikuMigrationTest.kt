package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.mangareader.id.Komiku
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

internal class KomikuMigrationTest {

	@Test fun loadsAllChaptersAndMetadataWithoutChangingSavedTitleOrChapterIdentities() = runTest {
		val context = Context { request -> when (request.url.encodedPath) {
			"/api/comics/overgeared-new" -> details().toString()
			"/api/comics/overgeared-new/chapters" -> chapters(355).toString()
			else -> error("Unexpected request ${request.url}")
		} }
		val parser = Komiku(context)
		val original = seed(parser).copy(authors = setOf("Saved author"))
		val result = parser.getDetails(original)
		assertEquals(original.id, result.id)
		assertEquals(original.url, result.url)
		assertEquals(original.publicUrl, result.publicUrl)
		assertEquals(setOf("Saved author"), result.authors)
		assertEquals("Overgeared New", result.title)
		assertEquals("A synthetic synopsis for the metadata fixture.", result.description)
		assertEquals(setOf("Alternate title"), result.altTitles)
		assertEquals(MangaState.ONGOING, result.state)
		assertEquals("https://images.example/cover.webp", result.coverUrl)
		val list = requireNotNull(result.chapters)
		assertEquals(355, list.size)
		assertEquals("Chapter 0", list.first().title)
		assertEquals("Chapter 354", list.last().title)
		assertEquals(parser.generateUid("/overgeared-new-chapter-130/"), list[130].id)
		assertEquals("/overgeared-new-chapter-130/", list[130].url)
		assertEquals(Instant.parse("2025-03-23T03:40:07Z").toEpochMilli(), list[130].uploadDate)
		assertEquals(355, list.map { it.id }.toSet().size)
		assertEquals(2, context.requests.size)
		assertTrue(context.requests.all { it.header("Accept") == "application/json" })
	}

	@Test fun newCatalogueAndSearchRetainTheOldSlashTerminatedTitleId() = runTest {
		val context = Context { listing(1).toString() }
		val parser = Komiku(context)
		val item = parser.getListPage(2, SortOrder.UPDATED, MangaListFilter(query = "Overgeared & New")).single()
		assertEquals("/manga/overgeared-new/", item.url)
		assertEquals(parser.generateUid("/manga/overgeared-new/"), item.id)
		assertNotEquals(5093L, item.id)
		val url = context.requests.single().url
		assertEquals("komiku.to", url.host)
		assertEquals("/api/search", url.encodedPath)
		assertEquals("Overgeared & New", url.queryParameter("q"))
		assertEquals("2", url.queryParameter("page"))
		assertNull(url.queryParameter("orderby"))
	}

	@Test fun shortServerPagesStillAdvanceThroughTheActualPaginator() = runTest {
		val context = Context { request ->
			val page = request.url.queryParameter("page")!!.toInt()
			val rows = JSONArray()
			repeat(if (page == 1) 21 else 1) { index ->
				rows.put(comic().put("slug", "series-$page-$index").put("title", "Series $page $index"))
			}
			JSONObject().put("items", rows).put("page", page).put("per_page", 24).put("total", 25).toString()
		}
		val parser = Komiku(context)
		val first = parser.getList(0, SortOrder.UPDATED, MangaListFilter.EMPTY)
		assertEquals(21, first.size)
		val second = parser.getList(first.size, SortOrder.UPDATED, MangaListFilter.EMPTY)
		assertEquals(1, second.size)
		assertEquals(listOf("1", "2"), context.requests.map { it.url.queryParameter("page") })
	}

	@Test fun savedGenreSlugsRemainUnchangedWhileCurrentFilterParametersAreUsed() = runTest {
		val context = Context { listing(1).put("filters", filters()).toString() }
		val parser = Komiku(context)
		val savedTags = linkedSetOf(
			MangaTag("Action", "action", parser.source), MangaTag("Josei", "josei", parser.source),
		)
		parser.getListPage(2, SortOrder.ALPHABETICAL, MangaListFilter(
			tags = savedTags, types = setOf(ContentType.MANHWA), states = setOf(MangaState.FINISHED),
		))
		val url = context.requests.single().url
		assertEquals("title", url.queryParameter("sort"))
		assertEquals("action,josei", url.queryParameter("genre"))
		assertEquals("all", url.queryParameter("match"))
		assertEquals("manhwa", url.queryParameter("tipe"))
		assertEquals("completed", url.queryParameter("status"))
		assertEquals(mapOf("action" to "Action", "josei" to "Josei"),
			parser.getFilterOptions().availableTags.associate { it.key to it.title })
		assertEquals(1, context.requests.size, "The catalogue response also supplies filter options")
	}

	@Test fun removedGenreKeysDoNotSilentlyTurnIntoAnUnfilteredCatalogue() = runTest {
		val parser = Komiku(Context { listing(1).put("filters", filters()).toString() })
		val failure = runCatching { parser.getListPage(1, SortOrder.UPDATED,
			MangaListFilter(tags = setOf(MangaTag("Removed", "removed", parser.source)))) }.exceptionOrNull()
		assertTrue(failure is IllegalArgumentException)
	}

	@Test fun readerFindsOnlyPageImagesAndRetainsHistoricalImageIds() = runTest {
		val context = Context { """
			<main><img src="https://images.example/cover.webp">
			<div data-reader><section data-chapter="250969">
			<div data-page="1"><picture><img src="https://images.example/page1.jpg"></picture></div>
			<div data-page="2"><picture><img data-src="https://images.example/page2.jpg" src="/placeholder.gif"></picture></div>
			</section></div><img src="https://ads.example/banner.jpg"></main>
		""".trimIndent() }
		val parser = Komiku(context)
		val pages = parser.getPages(chapter(parser))
		assertEquals(listOf("https://images.example/page1.jpg", "https://images.example/page2.jpg"), pages.map { it.url })
		assertEquals(parser.generateUid("https://images.example/page1.jpg"), pages.first().id)
		assertEquals("/overgeared-new-chapter-130/", context.requests.single().url.encodedPath)
	}

	@Test fun cachedLegacyReaderMarkupRemainsReadable() = runTest {
		val parser = Komiku(Context { "<div id='Baca_Komik'><img src='https://images.example/old.jpg'></div>" })
		assertEquals("https://images.example/old.jpg", parser.getPages(chapter(parser)).single().url)
	}

	@Test fun missingReaderMarkupFailsInsteadOfReportingASuccessfulEmptyPageList() = runTest {
		val parser = Komiku(Context { "<main><img src='/cover.jpg'></main>" })
		assertTrue(runCatching { parser.getPages(chapter(parser)) }.exceptionOrNull() is IllegalArgumentException)
	}

	@Test fun incompleteOrRedirectedChapterListsAreNotAcceptedAsComplete() = runTest {
		for (payload in listOf(chapters(2).put("total", 355), chapters(2).put("redirect", "/manga/other"))) {
			val parser = Komiku(Context { request ->
				if (request.url.encodedPath.endsWith("/chapters")) payload.toString() else details().toString()
			})
			assertTrue(runCatching { parser.getDetails(seed(parser)) }.exceptionOrNull() is IllegalArgumentException)
		}
	}

	@Test fun aDifferentReturnedMangaDoesNotReplaceTheSavedTitle() = runTest {
		val context = Context { details().put("comic", comic().put("slug", "other-title")).toString() }
		val parser = Komiku(context)
		assertTrue(runCatching { parser.getDetails(seed(parser)) }.exceptionOrNull() is IllegalArgumentException)
		assertEquals(1, context.requests.size)
	}

	@Test fun sharedOldAndNewDomainLinksResolveToTheSameHistoricalIdentity() = runTest {
		val context = Context { request -> when {
			request.url.encodedPath.endsWith("/chapters") -> chapters(2).toString()
			request.url.encodedPath == "/api/search" -> listing(1).toString()
			else -> details().toString()
		} }
		val parser = Komiku(context)
		for (address in listOf("https://komiku.org/manga/overgeared-new/", "https://komiku.to/manga/overgeared-new")) {
			assertEquals(MangaParserSource.KOMIKU, context.newLinkResolver(address).getSource())
			val link = address.toHttpUrl()
			val result = requireNotNull(parser.resolveLink(LinkResolver(context, link), link))
			assertEquals(parser.generateUid("/manga/overgeared-new/"), result.id)
			assertEquals("/manga/overgeared-new/", result.url)
		}
		val before = context.requests.size
		val unrelated = "https://unrelated.example/manga/overgeared-new".toHttpUrl()
		assertNull(parser.resolveLink(LinkResolver(context, unrelated), unrelated))
		assertEquals(before, context.requests.size)
	}

	@Test fun existingDomainPreferenceIsRetained() = runTest {
		for (domain in listOf("komiku.org", "custom.komiku.example")) {
			val context = Context(domain = domain) { listing(1).toString() }
			val parser = Komiku(context)
			val result = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter(query = "Overgeared New")).single()
			assertEquals(domain, context.requests.single().url.host)
			assertEquals(parser.generateUid("/manga/overgeared-new/"), result.id)
		}
	}

	@Test fun explicitSiteAgeRatingsRemainAvailableToTheAppsContentPolicy() = runTest {
		val rows = JSONArray()
		for (age in listOf(0, 13, 16, 18, 99)) rows.put(comic().put("age_rating", age))
		val parser = Komiku(Context { JSONObject().put("items", rows).toString() })
		assertEquals(listOf(ContentRating.SAFE, ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT, null),
			parser.getListPage(1, SortOrder.UPDATED, MangaListFilter.EMPTY).map { it.contentRating })
	}

	private fun comic() = JSONObject("""{
		"id":5093,"slug":"overgeared-new","title":"Overgeared New","alt_titles":["Alternate title"],
		"synopsis":"A synthetic synopsis for the metadata fixture.","status":{"slug":"ongoing"},
		"thumbnail":{"variants":{"w160":"https://images.example/small.webp","w596":"https://images.example/cover.webp"}},
		"genres":[{"id":4,"slug":"action","name":"Action"}],"stats":{"rating_avg":4.9}
	}""")
	private fun details() = JSONObject().put("comic", comic())
	private fun listing(count: Int) = JSONObject().put("items", JSONArray().apply { repeat(count) { put(comic()) } })
	private fun filters() = JSONObject("""{"genres":[
		{"id":4,"slug":"action","name":"Action"},{"id":35,"slug":"josei","name":"Josei"}],
		"statuses":[{"id":1,"slug":"ongoing","name":"Ongoing"}],"types":[],"fields":[]}""")
	private fun chapters(count: Int) = JSONObject().put("redirect", JSONObject.NULL).put("total", count)
		.put("chapters", JSONArray().apply {
			repeat(count) { index -> put(JSONObject().put("id", 250839 + index).put("number", index)
				.put("slug", "chapter-$index").put("published_at", "2025-03-23T03:40:07Z")) }
		})
	private fun seed(parser: Komiku) = Manga(
		id = parser.generateUid("/manga/overgeared-new/"), title = "Saved title", altTitles = emptySet(),
		url = "/manga/overgeared-new/", publicUrl = "https://komiku.org/manga/overgeared-new/",
		rating = RATING_UNKNOWN, contentRating = null, coverUrl = null, tags = emptySet(), state = null,
		authors = emptySet(), source = parser.source,
	)
	private fun chapter(parser: Komiku) = MangaChapter(
		id = parser.generateUid("/overgeared-new-chapter-130/"), title = "Chapter 130", number = 131f,
		volume = 0, url = "/overgeared-new-chapter-130/", scanlator = null, uploadDate = 0,
		branch = null, source = parser.source,
	)

	private class Context(private val domain: String? = null, responder: (Request) -> String) : MangaLoaderContext() {
		val requests = CopyOnWriteArrayList<Request>()
		override val cookieJar = CookieJar.NO_COOKIES
		override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
			val request = chain.request().also(requests::add)
			val body = responder(request)
			Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
				.body(body.toResponseBody((if (body.startsWith('<')) "text/html" else "application/json").toMediaType()))
				.build()
		}.build()
		override fun getConfig(source: MangaSource): MangaSourceConfig = object : MangaSourceConfig {
			@Suppress("UNCHECKED_CAST")
			override fun <T> get(key: ConfigKey<T>): T = if (key is ConfigKey.Domain && domain != null) domain as T else key.defaultValue
		}
		override fun getDefaultUserAgent() = "TestAgent/1.0"
		override suspend fun evaluateJs(script: String): String? = error("No JavaScript execution is needed")
		override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = error("No JavaScript execution is needed")
		override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response
		override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
	}
}
