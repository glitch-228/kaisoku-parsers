package org.koitharu.kotatsu.parsers

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.en.Kagane
import org.koitharu.kotatsu.parsers.site.en.MangagoParser
import org.koitharu.kotatsu.parsers.site.en.SanaScans
import org.koitharu.kotatsu.parsers.site.id.Voratoon
import org.koitharu.kotatsu.parsers.site.likemanga.en.LikeManga
import org.koitharu.kotatsu.parsers.site.madara.ar.LekMangaCom
import org.koitharu.kotatsu.parsers.site.madara.ar.LekMangaOrg
import org.koitharu.kotatsu.parsers.site.madara.en.AquaManga
import org.koitharu.kotatsu.parsers.site.mangareader.id.Komiku
import org.koitharu.kotatsu.parsers.util.generateUid
import java.util.concurrent.CopyOnWriteArrayList

internal class RedoStablePortsTest {

    @Test
    fun `Mangago reads the descrambling key from chapter js without a WebView`() {
        val parser = MangagoParser(Context { "" })
        val script = """
            var renImg = function(img,width,height,id){
            var key = "1a2a3a0";
            _imgkeys_["abc123"] = "3a2a1a0";
            _imgkeys_["fff999"] = "0a1a2a3";
            key = key.split("a");}
        """.trimIndent()
        val read = MangagoParser::class.java.getDeclaredMethod(
            "getDescramblingKey", String::class.java, String::class.java,
        ).apply { isAccessible = true }
        assertEquals("1a2a3a0", read.invoke(parser, script, "https://img.test/cspiclink/zzz.jpg"))
        assertEquals("3a2a1a0", read.invoke(parser, script, "https://img.test/cspiclink/abc123.jpg"))
        assertEquals("0a1a2a3", read.invoke(parser, script, "https://img.test/cspiclink/fff999.jpg"))
    }

    @Test
    fun `Kagane lists on the working host with the current age rating filter`() = runTest {
        val ctx = Context { """{"content":[{"series_id":"s1","title":"T","age_rating":"EighteenPlus","cover_image_id":"c"}]}""" }
        val parser = Kagane(ctx)
        val entry = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).single()
        val request = ctx.requests.first { it.method == "POST" }
        assertEquals("kagane.moe", request.url.host)
        assertEquals("https://kagane.moe", request.header("Origin"))
        val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        assertEquals(listOf("Safe", "FifteenPlus", "EighteenPlus"), body.getJSONArray("age_rating").let { a ->
            List(a.length()) { a.getString(it) }
        })
        assertFalse(body.has("content_rating"))
        assertEquals(ContentRating.ADULT, entry.contentRating)
    }

    @Test
    fun `Kagane moves a saved dead host to the working one`() = runTest {
        for (saved in listOf("kagane.si", "kagane.to", "kagane.org")) {
            val ctx = Context(domain = saved) { """{"content":[]}""" }
            Kagane(ctx).getListPage(1, SortOrder.UPDATED, MangaListFilter())
            assertEquals("kagane.moe", ctx.requests.first { it.method == "POST" }.url.host)
        }
        val chosen = Context(domain = "kagane.cx") { """{"content":[]}""" }
        Kagane(chosen).getListPage(1, SortOrder.UPDATED, MangaListFilter())
        assertEquals("kagane.cx", chosen.requests.first { it.method == "POST" }.url.host)
    }

    @Test
    fun `Kagane page images carry the site origin on the cache host`() {
        val ctx = Context { "ok" }
        val parser = Kagane(ctx)
        val image = Request.Builder()
            .url("https://cache.example.net/api/v2/books/page/chapter1/page1.jxl?token=abc")
            .build()
        val seen = CopyOnWriteArrayList<Request>()
        val chain = FakeChain(image) { request -> seen += request; response(request, 200) }
        parser.intercept(chain)
        assertEquals("https://kagane.moe", seen.single().header("Origin"))
        assertEquals("https://kagane.moe/", seen.single().header("Referer"))
        assertTrue(seen.single().header("Accept")!!.startsWith("image/avif"))
    }

    @Test
    fun `LikeManga moves saved entries from the old layout`() {
        val parser = LikeManga(Context { "" })
        val manga = LikeManga::class.java.superclass.getDeclaredMethod("toCurrentMangaUrl", String::class.java)
            .apply { isAccessible = true }
        val chapter = LikeManga::class.java.superclass.getDeclaredMethod("toCurrentChapterUrl", String::class.java)
            .apply { isAccessible = true }
        assertEquals("mgread.io", parser.domain)
        assertEquals("/manga/one-punch-man/", manga.invoke(parser, "/one-punch-man-8328/"))
        assertEquals("/manga/one-punch-man/", manga.invoke(parser, "/manga/one-punch-man/"))
        assertEquals(
            "/manga/one-punch-man/chapter-231/",
            chapter.invoke(parser, "/one-punch-man-8328/chapter-231-2210/"),
        )
        assertEquals("/manga/one-punch-man/chapter-231/", chapter.invoke(parser, "/manga/one-punch-man/chapter-231/"))
    }

    @Test
    fun `Voratoon moves a saved dead frontend to the working site`() {
        for (saved in listOf("api.voratoon.com", "v1.voratoon.com", "v8.voratoon.com", "voratoon.id")) {
            val parser = Voratoon(Context(domain = saved) { "" })
            assertEquals("https://voratoon.co/", parser.getRequestHeaders()["Referer"], saved)
        }
        assertEquals("https://voratoon.co/", Voratoon(Context { "" }).getRequestHeaders()["Referer"])
    }

    @Test
    fun `Lekmanga duplicates follow the current hosts`() {
        assertEquals("lekmanga.site", LekMangaCom(Context { "" }).domain)
        assertEquals("manga-leko.site", LekMangaOrg(Context { "" }).domain)
    }

    @Test
    fun `Aqua details drop the SEO heading from the synopsis`() = runTest {
        val parser = AquaManga(Context {
            """<h1 class='aqua-series-info__title'>Title</h1><img class='aqua-series-cover__img' src='https://c.test/x.webp'>
            <div class='aqua-series-synopsis'><h2 class="ai-optimize-6">Read Title</h2><p>Plot.</p></div>"""
        })
        val manga = Manga(1, "Title", emptySet(), "/manga/title/", "", 0f, null, null, emptySet(), null, emptySet(), source = parser.source)
        val details = parser.getDetails(manga)
        assertEquals("<p>Plot.</p>", details.description)
    }

    @Test
    fun `Mangago asks again when the site hands out partner-reader links and keeps ids stable`() = runTest {
        fun page(href1: String, href2: String) = """
            <div class="w-title"><h1>Test</h1></div><div id="information"><img src="/cover.jpg"></div>
            <table id="chapter_table"><tbody>
            <tr><td><a class="chico" href="$href1">Chapter 2</a></td><td class="no"><a>Team</a></td><td>1 Jan 2026</td></tr>
            <tr><td><a class="chico" href="$href2">Chapter 1</a></td><td class="no"><a>Team</a></td><td>1 Jan 2026</td></tr>
            </tbody></table>"""
        val own = page("https://www.mangago.me/read-manga/t/uu/nml_chapter-2/pg-1/", "https://www.mangago.me/read-manga/t/uu/nml_chapter-1/pg-1/")
        val partner = page("https://www.mangago.zone/chapter/84380/2382390/", "https://www.youhim.me/chapter/84380/2382389/")
        var calls = 0
        val ctx = Context { if (++calls <= 2) partner else own }
        val parser = MangagoParser(ctx)
        val seed = Manga(1, "Test", emptySet(), "https://www.mangago.me/read/test", "", 0f, null, null, emptySet(), null, emptySet(), source = parser.source)
        val chapters = parser.getDetails(seed).chapters!!
        assertEquals(3, calls)
        assertEquals(
            listOf(parser.generateUid("https://www.mangago.me/read-manga/t/uu/nml_chapter-1/pg-1/"),
                parser.generateUid("https://www.mangago.me/read-manga/t/uu/nml_chapter-2/pg-1/")),
            chapters.map { it.id },
        )

        // Every attempt partner-linked: the last page is used, with host-independent ids
        calls = 0
        val stubborn = MangagoParser(Context { calls++; partner })
        val fallback = stubborn.getDetails(seed).chapters!!
        assertEquals(5, calls)
        assertEquals(
            setOf(stubborn.generateUid("/chapter/84380/2382390/"), stubborn.generateUid("/chapter/84380/2382389/")),
            fallback.mapTo(HashSet()) { it.id },
        )
    }

    @Test
    fun `Sana marks only adult titles, not hot ones, as adult`() = runTest {
        val parser = SanaScans(Context {
            """{"posts":[{"slug":"hot-one","postTitle":"Hot","hot":true},{"slug":"adult-one","postTitle":"Adult","adult":true}]}"""
        })
        val ratings = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter()).associate { it.title to it.contentRating }
        assertEquals(mapOf("Hot" to null, "Adult" to ContentRating.ADULT), ratings)
    }

    @Test
    fun `Komiku genres skip empty entries and keep the larger duplicate`() = runTest {
        val parser = Komiku(Context {
            """<select name='genre'><option value=''>Genre</option>
            <option value='action'>Action (4.179)</option><option value='josei'>Josei (120)</option>
            <option value='josei-2'>Josei (3)</option><option value='empty'>Empty (0)</option><option value='none'>None</option></select>"""
        })
        val tags = parser.getFilterOptions().availableTags.associate { it.key to it.title }
        assertEquals(mapOf("action" to "Action", "josei" to "Josei"), tags)
    }

    private fun response(request: Request, code: Int) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(code).message("x").body("".toResponseBody()).build()

    private class FakeChain(
        private val request: Request,
        private val onProceed: (Request) -> Response,
    ) : okhttp3.Interceptor.Chain {
        override fun request() = request
        override fun proceed(request: Request) = onProceed(request)
        override fun connection() = null
        override fun call() = throw UnsupportedOperationException()
        override fun connectTimeoutMillis() = 0
        override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun readTimeoutMillis() = 0
        override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun writeTimeoutMillis() = 0
        override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
    }

    private class Context(private val domain: String? = null, private val body: (Request) -> String) :
        MangaLoaderContext() {
        val requests = CopyOnWriteArrayList<Request>()
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(chain.request()).toResponseBody()).build()
        }.build()

        override fun getConfig(source: MangaSource): MangaSourceConfig {
            val saved = domain ?: return SourceConfigMock()
            return object : MangaSourceConfig {
                @Suppress("UNCHECKED_CAST")
                override fun <T> get(key: ConfigKey<T>): T = if (key is ConfigKey.Domain) saved as T else key.defaultValue
            }
        }

        override fun getDefaultUserAgent() = "test"
        override suspend fun evaluateJs(script: String): String? = null
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap) = error("unused")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
    }
}
