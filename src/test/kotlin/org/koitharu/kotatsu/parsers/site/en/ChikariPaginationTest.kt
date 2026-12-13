package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.koitharu.kotatsu.parsers.util.generateUid
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.test_util.mangaOf
import java.util.Collections

internal class ChikariPaginationTest {

	@Test
	fun `fetches every server-capped chapter page`() = runTest {
		val context = ChikariContext()
		val parser = Chikari(context)
		val details = parser.getDetails(
			mangaOf(MangaParserSource.CHIKARI, "https://chikari.moe/series/test-series"),
		)

		val chapters = checkNotNull(details.chapters)
		assertEquals(401, chapters.size)
		assertEquals(1f, chapters.first().number)
		assertEquals(401f, chapters.last().number)
		assertEquals(setOf(0, 200, 400), context.chapterOffsets)
	}

    @Test
    fun `retains default chapter identities while adding named editions and oneshots`() = runTest {
        val context = ChikariContext { request -> when (request.url.encodedPath) {
            "/api/series/test-series" -> """{"data":{"title":"Test series"}}"""
            "/api/series/test-series/chapters" -> """{"total":3,"items":[
                {"number":1,"scans":[{"slug":"alpha","name":"Alpha"},{"slug":"beta","name":"Beta"}]},
                {"number":1.5},{"number":null}]}"""
            "/api/series/test-series/chapters/1" -> {
                assertEquals("beta", request.url.queryParameter("scan"))
                """{"pages":["https://images.example/beta.jpg"]}"""
            }
            else -> error("Unexpected request: ${request.url}")
        } }
        val parser = Chikari(context)
        val seed = mangaOf(MangaParserSource.CHIKARI, "https://chikari.moe/series/test-series")
        val details = parser.getDetails(seed)
        assertEquals(seed.id, details.id)
        val chapters = checkNotNull(details.chapters)
        val legacy = chapters.single { it.number == 1f && it.branch == null }
        assertEquals(parser.generateUid("test-series-1.0"), legacy.id)
        assertEquals("https://chikari.moe/reader/test-series/1.0", legacy.url)
        assertEquals(setOf("alpha", "beta"), chapters.filter { it.number == 1f }.mapNotNull { it.branch }.toSet())
        assertTrue(chapters.any { it.url.endsWith("/oneshot") })
        val beta = chapters.single { it.branch == "beta" }
        assertEquals("https://images.example/beta.jpg", parser.getPages(beta).single().url)
    }

    @Test
    fun `invalid unbounded TOC is an error instead of a partial teaser`() {
        val parser = Chikari(ChikariContext { request ->
            if (request.url.encodedPath.endsWith("/chapters")) """{"total":20001,"items":[]}"""
            else """{"data":{"title":"Test series","chapters_head":[{"number":1}]}}"""
        })
        assertThrows(IllegalArgumentException::class.java) {
            runTest { parser.getDetails(mangaOf(MangaParserSource.CHIKARI, "https://chikari.moe/series/test-series")) }
        }
    }

    @Test
    fun `explicit detail refresh can discover newly published chapters`() = runTest {
        var total = 1
        val parser = Chikari(ChikariContext { request ->
            if (request.url.encodedPath.endsWith("/chapters"))
                JSONObject().put("total",total).put("items",JSONArray((1..total).map { JSONObject().put("number",it) })).toString()
            else """{"data":{"title":"Test series"}}"""
        })
        val seed = mangaOf(MangaParserSource.CHIKARI,"https://chikari.moe/series/test-series")
        assertEquals(1, parser.getDetails(seed).chapters?.size)
        total = 2
        assertEquals(2, parser.getDetails(seed).chapters?.size)
    }

	private class ChikariContext(val handler: ((okhttp3.Request) -> String)? = null) : MangaLoaderContext() {

		val chapterOffsets = Collections.synchronizedSet(LinkedHashSet<Int>())

		override val cookieJar: CookieJar = CookieJar.NO_COOKIES

		override val httpClient: OkHttpClient = OkHttpClient.Builder()
			.addInterceptor(Interceptor { chain ->
				val request = chain.request()
				val body = handler?.invoke(request) ?: when (request.url.encodedPath) {
					"/api/series/test-series" -> """{"data":{"title":"Test series"}}"""
					"/api/series/test-series/chapters" -> chapterPage(request.url.queryParameter("offset")?.toInt())
					else -> error("Unexpected request: ${request.url}")
				}
				Response.Builder()
					.request(request)
					.protocol(Protocol.HTTP_1_1)
					.code(200)
					.message("OK")
					.body(body.toResponseBody("application/json".toMediaType()))
					.build()
			})
			.build()

		private fun chapterPage(offset: Int?): String {
			val resolvedOffset = requireNotNull(offset)
			chapterOffsets += resolvedOffset
			val items = JSONArray()
			for (number in resolvedOffset + 1..minOf(resolvedOffset + 200, 401)) {
				items.put(JSONObject().put("number", number).put("title", "Chapter $number"))
			}
			return JSONObject().put("total", 401).put("items", items).toString()
		}

		override fun getConfig(source: MangaSource): MangaSourceConfig = SourceConfigMock()

		override fun getDefaultUserAgent(): String = "test-agent"

		@Deprecated("Provide a base url")
		override suspend fun evaluateJs(script: String): String? = error("Unexpected JavaScript evaluation")

		override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? =
			error("Unexpected JavaScript evaluation")

		override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response =
			error("No image operation expected")

		override fun createBitmap(width: Int, height: Int): Bitmap =
			error("No image operation expected")
	}
}
