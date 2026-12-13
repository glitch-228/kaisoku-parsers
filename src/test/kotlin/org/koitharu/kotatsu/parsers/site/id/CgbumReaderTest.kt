package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.generateUid
import java.security.MessageDigest
import java.util.Base64

internal class CgbumReaderTest {
    private val source = MangaParserSource.CGBUM
    private val chapter = MangaChapter(123L, "Chapter 1", 1f, 0, "/baca/fixture/chapter/1", null, 0, null, source)
    private val signature = "a".repeat(64)
    private val ticket get() = "fixture.$signature"

    @Test fun `negotiates bounded challenge resources and reuses the granted session`() = runTest {
        var posts = 0
        val images = listOf("https://images.example/one.webp", "https://images.example/two.webp")
        val packed = JSONArray().put(JSONArray(listOf("https://images.example/")))
            .put(JSONArray().put(JSONArray(listOf(0,"one.webp"))).put(JSONArray(listOf(0,"two.webp"))))
            .put(signature).toString().toByteArray(Charsets.ISO_8859_1)
        val resources = "2." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(packed.size) { (packed[it].toInt() xor 0xaa).toByte() })
        val parser = Cgbum(Context { request ->
            if (request.method == "GET") return@Context readerHtml("/reader-access.php")
            posts++
            assertEquals("/reader-access.php", request.url.encodedPath)
            assertEquals("1", request.header("X-Reader-Access"))
            val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
            val input = JSONObject(buffer.readUtf8())
            assertTrue(input.getString("sid").matches(Regex("[0-9a-f]{48}")))
            assertEquals(ticket, input.getString("page"))
            when (posts) {
                1 -> """{"challenge":{"seed":"fixture","difficulty":1,"ticket":"challenge"}}"""
                2 -> {
                    assertEquals("challenge", input.getString("ticket"))
                    val proof = MessageDigest.getInstance("SHA-256").digest(("fixture"+input.getString("nonce")).toByteArray())
                    assertTrue(proof[0].toInt() and 0x80 == 0)
                    JSONObject().put("resources",resources).put("grant",JSONObject().put("token","session-grant")).toString()
                }
                else -> {
                    assertEquals("session-grant", input.getString("token"))
                    JSONObject().put("images",JSONArray(images)).toString()
                }
            }
        })
        val pages = parser.getPages(chapter)
        assertEquals(images, pages.map { it.url })
        assertEquals(images.map { parser.generateUid(it) }, pages.map { it.id })
        assertEquals(images, parser.getPages(chapter).map { it.url })
        assertEquals(3, posts)
    }

    @Test fun `keeps existing static pages and their identities`() = runTest {
        val parser = Cgbum(Context { request ->
            assertEquals("GET",request.method)
            """<div class="page-container" data-url="https://images.example/old.webp"></div>"""
        })
        val page = parser.getPages(chapter).single()
        assertEquals(parser.generateUid("https://images.example/old.webp"), page.id)
        assertEquals(source,page.source)
    }

    @Test fun `rejects another origin before sending its page ticket`() {
        val parser = Cgbum(Context { request ->
            assertEquals("GET",request.method)
            readerHtml("https://unrelated.example/collect")
        })
        assertThrows(IllegalArgumentException::class.java) { runTest { parser.getPages(chapter) } }
    }

    @Test fun `rejects excessive proof difficulty without starting a busy loop`() {
        val parser = Cgbum(Context { request ->
            if (request.method == "GET") readerHtml("/reader-access.php")
            else """{"challenge":{"seed":"fixture","difficulty":100,"ticket":"challenge"}}"""
        })
        assertThrows(IllegalArgumentException::class.java) { runTest { parser.getPages(chapter) } }
    }

    private fun readerHtml(endpoint: String) = """<script>window.__READER_ACCESS = {"endpoint":"$endpoint","page":"$ticket"};</script>"""

    private class Context(val response: (Request) -> String) : MangaLoaderContext() {
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response(request).toResponseBody("text/html; charset=utf-8".toMediaType())).build()
        }.build()
        override fun getConfig(source: MangaSource): MangaSourceConfig = SourceConfigMock()
        override fun getDefaultUserAgent() = "fixture"
        override suspend fun evaluateJs(script: String): String? = error("No browser in reader fixture")
        override suspend fun evaluateJs(baseUrl: String,script: String,timeout: Long): String? = error("No browser in reader fixture")
        override fun createBitmap(width: Int,height: Int): Bitmap = error("No bitmap operation")
        override fun redrawImageResponse(response: Response,redraw: (Bitmap) -> Bitmap): Response = error("No image operation")
    }
}
