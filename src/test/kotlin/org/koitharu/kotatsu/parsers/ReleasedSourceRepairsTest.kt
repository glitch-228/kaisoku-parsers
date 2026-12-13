package org.koitharu.kotatsu.parsers

import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.en.AsuraScansParser
import org.koitharu.kotatsu.parsers.site.en.Webnex
import org.koitharu.kotatsu.parsers.site.likemanga.en.LikeManga
import org.koitharu.kotatsu.parsers.site.madara.ar.HizoManga
import org.koitharu.kotatsu.parsers.site.madara.en.ArvenScans
import org.koitharu.kotatsu.parsers.site.madara.en.Zinmanga
import org.koitharu.kotatsu.parsers.site.vi.YuriGarden
import org.koitharu.kotatsu.parsers.util.generateUid
import java.util.concurrent.CopyOnWriteArrayList

internal class ReleasedSourceRepairsTest {
    @Test fun `Asura uses the API while preserving canonical stored references and paid exclusion`() = runTest {
        val ctx = Context { request -> when {
            request.url.encodedPath.endsWith("/chapters/1") -> """{"data":{"chapter":{"pages":[{"url":"https://cdn.test/page.jpg"}]}}}"""
            request.url.encodedPath.endsWith("/chapters") -> """{"data":[{"number":"2","is_locked":true},{"number":"1","title":"One","published_at":"2020-01-01T00:00:00"}]}"""
            request.url.encodedPath == "/api/series" -> """{"data":[{"slug":"fixture","title":"Title","rating":8}]}"""
            else -> """{"series":{"slug":"fixture","title":"Title","rating":8}}"""
        } }
        val parser = AsuraScansParser(ctx)
        val listed = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter(query = "a & b")).single()
        assertEquals(parser.generateUid("/comics/fixture"), listed.id)
        assertEquals("a & b", ctx.requests.first().url.queryParameter("search"))
        val saved = listed.copy(id = 91, url = "/comics/fixture-1234abcd")
        val details = parser.getDetails(saved)
        assertEquals(saved.id, details.id); assertEquals(saved.url, details.url)
        val chapter = details.chapters!!.single()
        assertEquals(parser.generateUid("/comics/fixture/chapter/1"), chapter.id)
        assertEquals(1f, chapter.number)
        assertEquals("https://cdn.test/page.jpg", parser.getPages(chapter).single().url)
        assertTrue(ctx.requests.all { it.url.host == "api.asurascans.com" })
    }

    @Test fun `Zinmanga paginated API retains chapter IDs and historical absolute title paths`() = runTest {
        val ctx = Context { request ->
            if (!request.url.encodedPath.startsWith("/api/")) return@Context "<div class='listing-chapters_wrap'></div><div class='summary__content'>Synopsis</div>"
            val n = if (request.url.queryParameter("page") == "1") 2 else 1
            """{"data":{"chapters":[{"chapter_slug":"chapter-$n","chapter_num":$n,"chapter_name":"Chapter $n"}],"last_page":2}}"""
        }
        val parser = Zinmanga(ctx)
        val chapters = parser.getDetails(manga(parser.source, "https://zinmanga.net/manga/fixture")).chapters!!
        assertEquals(listOf(1f, 2f), chapters.map { it.number })
        assertEquals(parser.generateUid("/manga/fixture/chapter-1"), chapters.first().id)
        assertTrue(ctx.requests.filter { it.url.encodedPath.startsWith("/api/") }.all { it.url.queryParameter("per_page") == "100" })
        assertEquals("www.zinmanga.net", ctx.requests.last().url.host)
    }

    @Test fun `LikeManga decodes encrypted lazy images and canvas images without a browser`() = runTest {
        val key = ByteArray(32) { it.toByte() }; val iv = ByteArray(16) { (it + 1).toByte() }
        val canvas = java.util.Base64.getEncoder().encodeToString("https://cdn.test/b.jpg".toByteArray().reversedArray())
        val html = "<img data-original-src='https://cdn.test/a.jpg'><canvas data-enc='$canvas'></canvas>"
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        }
        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
        val payload = JSONObject().put("cid", 7).put("e", 1).put("g", "grant").put("iv", iv.hex())
            .put("ciphertext", java.util.Base64.getEncoder().encodeToString(cipher.doFinal(html.toByteArray())))
        val ctx = Context { request -> if (request.method == "POST") """{"key":"${key.hex()}"}""" else "<script>const payload=$payload;</script>" }
        val alias = object : java.security.Provider("FixturePKCS7", "1.0", "JDK PKCS7 alias for Android parser fixture") {
            init { put("Cipher.AES/CBC/PKCS7PADDING", Pkcs7Cipher::class.java.name) }
        }
        java.security.Security.addProvider(alias)
        val parser = LikeManga(ctx)
        val pages = try { parser.getPages(chapter(parser.source, "/manga/fixture/chapter-1/")) } finally { java.security.Security.removeProvider(alias.name) }
        assertEquals(listOf("https://cdn.test/a.jpg", "https://cdn.test/b.jpg"), pages.map { it.url })
        assertEquals(0, ctx.jsCalls)
        assertEquals(2, ctx.requests.size)
    }

    @Test fun `Arven preserves saved title identity resolves old slugs and bounds chapter pages`() = runTest {
        val ctx = Context { request -> when {
            request.url.encodedPath.contains("/resolve/") -> """{"work_id":"w1"}"""
            request.url.encodedPath.endsWith("/genres") -> """{"data":[]}"""
            request.url.encodedPath.endsWith("/chapters") -> """{"data":[{"id":"c1","chapter_number":1,"coins":0}],"meta":{"total_pages":1}}"""
            request.url.encodedPath.startsWith("/chapters/") -> """{"images":["/uploads/page.jpg"]}"""
            else -> """{"id":"w1","title":"Title","description":"Text"}"""
        } }
        val parser = ArvenScans(ctx); val saved = manga(parser.source, "/comic/old-slug/")
        val details = parser.getDetails(saved)
        assertEquals(saved.id, details.id); assertEquals(saved.url, details.url)
        assertEquals("/resolve/work/old-slug", ctx.requests.first().url.encodedPath)
        assertEquals("https://api.arventoons.com/uploads/page.jpg", parser.getPages(details.chapters!!.single()).single().url)
    }

    @Test fun `Arven retired preset routes to current API and custom mirrors stay independent`() = runTest {
        for ((configured, expected) in listOf("arvenscans.net" to "api.arventoons.com", "custom.test" to "api.custom.test")) {
            val ctx = Context(configured) { """{"images":["/uploads/page.jpg"]}""" }
            val parser = ArvenScans(ctx)
            val page = parser.getPages(chapter(parser.source,"chapter-id")).single()
            assertEquals(configured,parser.domain)
            assertEquals(expected,ctx.requests.single().url.host)
            assertEquals("https://$expected/uploads/page.jpg",page.url)
            assertEquals(parser.generateUid("chapter-id/0"),page.id)
        }
    }

    @Test fun `YuriGarden tolerates missing order without changing source or chapter identity`() = runTest {
        val ctx = Context { request -> if (request.url.encodedPath.contains("/chapters/")) {
            """[{"id":12,"name":"Chapter","lastUpdated":100}]"""
        } else """{"description":"Synopsis"}""" }
        val parser = YuriGarden(ctx); val saved = manga(parser.source, "/comics/7")
        val details = parser.getDetails(saved)
        assertEquals(saved.id, details.id)
        assertEquals(parser.generateUid(12L), details.chapters!!.single().id)
        assertEquals(0f, details.chapters!!.single().number)
    }

    @Test fun `Hizo requests only manga and avoids the site's WebView redirect loop`() = runTest {
        val ctx = Context { """<div class='page-item-detail'><div class='post-title'><h3><a href='/manga/fixture/'>Title</a></h3></div></div>""" }
        val parser = HizoManga(ctx)
        parser.getListPage(0, SortOrder.UPDATED, MangaListFilter())
        val body = okio.Buffer().also { ctx.requests.single().body!!.writeTo(it) }.readUtf8()
        assertTrue(body.contains("_wp_manga_chapter_type")); assertTrue(body.contains("manga"))
        assertFalse(parser.getRequestHeaders()["User-Agent"].orEmpty().contains("; wv"))
        assertEquals(MangaParserSource.HIZOMANGA, parser.source)
    }

    @Test fun `Webnex uses current metadata and keeps query bearing chapter and page identity`() = runTest {
        val ctx = Context { """<h1 class='series-title'>Updated</h1><div class='series-desc'>Synopsis</div>
          <ul class='series-badges'><li><span class='dot'></span>Completed</li></ul><span class='series-alt-name'>Alias</span>
          <div class='cover-score'><strong>8.5</strong></div><li class='ch-row'><a class='ch-link' href='/read/upload?group=team'>
          <span class='ch-num'><span>Ch.</span>1</span><span class='ch-title'>Start</span></a><span class='ch-source'>Team</span></li>""" }
        ctx.js = JSONObject().put("body", """{"pages":["https://cdn.test/page.jpg"]}""").toString()
        val parser = Webnex(ctx); val saved = manga(parser.source, "/series/fixture")
        val details = parser.getDetails(saved)
        assertEquals(saved.id, details.id); assertEquals(.85f, details.rating)
        assertEquals(MangaState.FINISHED, details.state)
        val chapter = details.chapters!!.single()
        assertEquals(parser.generateUid("/read/upload?group=team"), chapter.id)
        assertEquals("/read/upload?group=team", chapter.url)
        assertEquals(1f, chapter.number)
        assertEquals(parser.generateUid("${chapter.url}/0"), parser.getPages(chapter).single().id)
        assertTrue(ctx.lastJsUrl!!.endsWith("/read/upload"))
    }

    private fun manga(source: MangaSource, url: String) = Manga(42, "Saved", emptySet(), url, "https://fixture.test/",
        RATING_UNKNOWN, null, null, tags = emptySet(), state = null, authors = emptySet(), source = source)
    private fun chapter(source: MangaSource, url: String) = MangaChapter(1, "Chapter", 1f, 0, url, null, 0, null, source)
    private class Context(private val configuredDomain: String? = null, private val body: (Request) -> String) : MangaLoaderContext() {
        val requests = CopyOnWriteArrayList<Request>(); var jsCalls = 0
        var js: String? = null; var lastJsUrl: String? = null
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request).toResponseBody()).build()
        }.build()
        override fun getConfig(source: MangaSource) = object : org.koitharu.kotatsu.parsers.config.MangaSourceConfig {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(key: org.koitharu.kotatsu.parsers.config.ConfigKey<T>): T =
                if (key is org.koitharu.kotatsu.parsers.config.ConfigKey.Domain && configuredDomain != null) configuredDomain as T else key.defaultValue
        }
        override fun getDefaultUserAgent() = "fixture"
        override suspend fun evaluateJs(script: String): String? { jsCalls++; return null }
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? { jsCalls++; lastJsUrl = baseUrl; return js }
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap) = error("Not an image request")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("Not an image request")
    }
}

class Pkcs7Cipher : javax.crypto.CipherSpi() {
    private val delegate = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
    override fun engineSetMode(mode: String) = Unit
    override fun engineSetPadding(padding: String) = Unit
    override fun engineGetBlockSize() = delegate.blockSize
    override fun engineGetOutputSize(inputLen: Int) = delegate.getOutputSize(inputLen)
    override fun engineGetIV() = delegate.iv
    override fun engineGetParameters() = delegate.parameters
    override fun engineInit(opmode: Int, key: java.security.Key, random: java.security.SecureRandom) = delegate.init(opmode, key, random)
    override fun engineInit(opmode: Int, key: java.security.Key, params: java.security.spec.AlgorithmParameterSpec, random: java.security.SecureRandom) = delegate.init(opmode, key, params, random)
    override fun engineInit(opmode: Int, key: java.security.Key, params: java.security.AlgorithmParameters, random: java.security.SecureRandom) = delegate.init(opmode, key, params, random)
    override fun engineUpdate(input: ByteArray, offset: Int, length: Int): ByteArray? = delegate.update(input, offset, length)
    override fun engineUpdate(input: ByteArray, offset: Int, length: Int, output: ByteArray, outOffset: Int) = delegate.update(input, offset, length, output, outOffset)
    override fun engineDoFinal(input: ByteArray, offset: Int, length: Int): ByteArray = delegate.doFinal(input, offset, length)
    override fun engineDoFinal(input: ByteArray, offset: Int, length: Int, output: ByteArray, outOffset: Int) = delegate.doFinal(input, offset, length, output, outOffset)
}
