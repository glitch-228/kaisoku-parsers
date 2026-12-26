@file:OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)
package org.koitharu.kotatsu.parsers.modules

import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.modules.api.*
import org.koitharu.kotatsu.parsers.modules.impl.NativeSourceModuleV2
import org.koitharu.kotatsu.parsers.modules.impl.BundledProtectionModuleV2
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig
import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import java.util.Locale

internal class SourceModuleV2Test {
    @Test fun cataloguePreservesNativeNamesAndNovelClassificationWithoutCreatingClients() {
        val catalogue = NativeSourceModuleV2().catalogue()
        assertEquals(catalogue.size, catalogue.map { it.id }.toSet().size)
        assertEquals(MangaParserSource.entries.map { it.name }.toSet(), catalogue.filterNot { it.isTextNovel }.map { it.id }.toSet())
        assertEquals(setOf("native-novel:NOVELROLL", "native-novel:NOVELNUKU", "native-novel:LUNOVEL",
            "native-novel:SCROLLERSPUB", "native-novel:KATNOVELS", "native-novel:NOVELPING", "native-novel:CHIKARI_NOVELS",
            "native-novel:WETRIEDTLS"),
            catalogue.filter { it.isTextNovel }.map { it.id }.toSet())
        assertEquals(SourceAudienceV2.ADULT, catalogue.single { it.id == "native-novel:KATNOVELS" }.audience)
        assertEquals(SourceAudienceV2.MIXED, catalogue.single { it.id == "native-novel:NOVELROLL" }.audience)
    }

    @Test fun mangaResultsAndHttpTagsCrossTheBoundaryAsCanonicalHostObjects() = runTest {
        val host = Host { request ->
            assertSame(source("DESUME"), request.tag(MangaSource::class.java))
            """<base href="https://desu.uno/"><li class="AniMangaSearchCard">
                <a class="AniMangaSearchCard__link" href="manga/homeless.6294/">
                <span class="AniMangaSearchCard__title">Homeless</span></a></li>"""
        }
        val client = NativeSourceModuleV2().create("DESUME", host)
        val title = client.getList(0, SortOrder.UPDATED, MangaListFilter(query = "Homeless")).single()
        assertSame(host.source("DESUME"), title.source)
        assertEquals("/manga/homeless.6294/", title.url)
        assertTrue(host.requests.isNotEmpty())
        assertSame(host.configuration, client.config)
    }

    @Test fun novelTextAndIllustrationsRetainChapterIdentityAndHostSource() = runTest {
        val host = Host { "<article><p>Chapter text</p><img src='https://images.example.test/art.jpg'><button>Ignore me</button></article>" }
        val client = NativeSourceModuleV2().create("native-novel:NOVELROLL", host)
        val chapter = MangaChapter(29, "Chapter", 1f, 0, "https://novelroll.com/book/test/chapter-1", null, 0, null,
            host.source(client.sourceId))
        val page = client.getPages(chapter).single()
        assertEquals(chapter.id, page.id)
        assertSame(chapter.source, page.source)
        assertTrue(page.url.contains("Chapter text"))
        assertTrue(page.url.contains("https://images.example.test/art.jpg"))
        assertFalse(page.url.contains("Ignore me"))
        assertEquals(page.url, client.getChapterHtml(chapter))
    }

    @Test fun protectionPolicyRecognizesStructuralChallengesAndRetainsPendingProofOfWork() {
        val policy = BundledProtectionModuleV2()
        val challenge = "<script type='application/json' id='anubis_challenge'>{}</script>" +
            "<script type='application/json' id='anubis_version'>1</script>"
        for (code in listOf(200, 403, 503)) assertEquals(ProtectionState.CHALLENGE,
            policy.inspectResponse(code, Headers.Builder().build(), challenge))
        assertEquals(ProtectionState.NONE, policy.inspectResponse(200, Headers.Builder().build(), "A story about anubis_challenge"))
        assertFalse(policy.mayRestartPendingBrowser("anubis"))
        assertTrue(policy.isClearanceCookie("techaro.lol-anubis-1234abcd"))
        assertFalse(policy.isClearanceCookie("session"))
        assertTrue(policy.browserProbeScript().contains("anubis_challenge"))
    }

    @Test fun releasedNovelPingCatalogueDetailsAndTextUseExistingCanonicalBoundary() = runTest {
        val host = Host { request -> when (request.url.encodedPath) {
            "/book/hero" -> """<h3 class='title'>Hero</h3><div id='rating' data-novel-id='7'></div>
                <ul class='info-meta'><li><h3>Author</h3><a>Writer</a></li>
                <li><h3>Genre</h3><a href='/novelping-genres/fantasy'>Fantasy</a></li></ul>"""
            "/ajax/chapter-archive" -> """<ul class='list-chapter'><li><a href='/book/hero/chapter-1'>One</a></li>
                <li><a href='/book/hero/chapter-2'>Two</a></li><li><a href='/book/hero/chapter-2'>Two</a></li></ul>"""
            "/book/hero/chapter-1" -> """<div id='chr-content'><h2>One</h2><p>Chapter <strong>text</strong>.</p>
                <img data-src='/art/image one.jpg'><script>bad()</script><button>Remove</button></div>"""
            else -> """<div class='list-novel'><div class='row'><h3 class='novel-title'>
                <a href='/book/hero'>Hero</a></h3><img class='cover' src='/cover.jpg'></div></div>"""
        } }
        val client = NativeSourceModuleV2().create("native-novel:NOVELPING", host)
        val title = client.getList(0, SortOrder.POPULARITY, MangaListFilter()).single()
        client.getList(20, SortOrder.POPULARITY, MangaListFilter())
        assertEquals("2", host.requests.last().url.queryParameter("page"))
        val details = client.getDetails(title)
        assertEquals(title.id, details.id)
        assertSame(host.source(client.sourceId), details.source)
        assertEquals(setOf("Writer"), details.authors)
        assertEquals(2, details.chapters.orEmpty().size)
        val chapter = details.chapters!!.first()
        val page = client.getPages(chapter).single()
        assertEquals(chapter.id, page.id)
        assertSame(chapter.source, page.source)
        assertTrue(page.url.contains("<strong>text</strong>"))
        assertTrue(page.url.contains("https://novelping.com/art/image%20one.jpg"))
        assertFalse(page.url.contains("bad()"))
        assertFalse(page.url.contains("Remove"))
    }

    @Test fun releasedChikariTextRetainsFractionalChaptersAndRejectsTruncatedToc() = runTest {
        val title = """{"slug":"hero","title":"Hero","authors":[{"name":"Writer"}]}"""
        var truncate = false
        val host = Host { request -> when (request.url.encodedPath) {
            "/api/series" -> """{"items":[$title]}"""
            "/api/novels/hero" -> title
            "/api/novels/hero/chapters" -> if (truncate) """{"items":[],"total":1}""" else
                """{"items":[{"number":1.5,"title":"Interlude","created_at":"2026-01-01T03:00:00+03:00"}],"total":1}"""
            "/api/novels/hero/chapters/1.5/read" -> """{"body":"First paragraph.\n\nSecond <b>emphasis</b>."}"""
            else -> error("Unexpected route ${request.url}")
        } }
        val client = NativeSourceModuleV2().create("native-novel:CHIKARI_NOVELS", host)
        val manga = client.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
        val details = client.getDetails(manga)
        assertEquals(manga.id, details.id)
        assertSame(host.source(client.sourceId), details.source)
        val chapter = details.chapters!!.single()
        assertEquals(1.5f, chapter.number)
        assertEquals(java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(), chapter.uploadDate)
        assertTrue(client.getChapterHtml(chapter).contains("<b>emphasis</b>"))
        truncate = true
        try { client.getDetails(manga); fail<Unit>("Partial TOC accepted") }
        catch (expected: IllegalStateException) { assertEquals("Incomplete chapter list", expected.message) }
    }

    @Test fun freeNovelChaptersRetainIdentityAndRejectPaidContent() = runTest {
        val series = """{"id":42,"series_slug":"s","title":"Series","tags":[{"name":"Adult","id":4}]}"""
        val host = Host { request -> when (request.url.encodedPath) {
            "/tags" -> "[]"
            "/query" -> """{"data":[$series]}"""
            "/series/s" -> series
            "/chapters/42" -> """{"data":[{"index":1,"chapter_slug":"one"},{"index":2,"price":5,"chapter_slug":"two"}]}"""
            "/chapter/s/one" -> """{"chapter":{"chapter_content":"<p>This is the story.</p><script>hidden</script>"}}"""
            "/chapter/s/two" -> """{"paywall":true,"chapter":{"chapter_content":"preview"}}"""
            else -> error(request.url)
        } }
        val client = NativeSourceModuleV2().create("native-novel:WETRIEDTLS", host)
        val manga = client.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
        val details = client.getDetails(manga)
        assertEquals(manga.id, details.id)
        assertEquals(ContentRating.ADULT, details.contentRating)
        val chapter = details.chapters!!.single()
        val html = client.getChapterHtml(chapter)
        assertTrue(html.contains("This is the story."))
        assertFalse(html.contains("hidden"))
        try { client.getChapterHtml(chapter.copy(url = "/series/s/two")); fail<Unit>("Paid chapter accepted") }
        catch (expected: org.koitharu.kotatsu.parsers.exception.ParseException) { assertTrue(expected.message.orEmpty().contains("locked")) }
    }

    private class Source(override val name: String) : MangaSource
    private class Host(val respond: Host.(Request) -> String) : HostServicesV2 {
        private val identities = HashMap<String, MangaSource>()
        val configuration = SourceConfigMock()
        val requests = ArrayList<Request>()
        override val cookieJar = CookieJar.NO_COOKIES
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(respond(request).toResponseBody("text/html".toMediaType())).build()
        }.build()
        override fun source(id: String): MangaSource = identities.getOrPut(id) { Source(id) }
        override fun config(id: String) = configuration
        override fun defaultUserAgent() = "test-agent"
        override fun preferredLocales() = listOf(Locale.ENGLISH)
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = error("No JavaScript discovery")
        override fun requestBrowserAction(sourceId: String, url: String): Nothing = error("No browser from fixtures")
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("unused")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
        override suspend fun interceptWebViewRequests(url: String, config: InterceptionConfig): List<InterceptedRequest> = error("unused")
        override suspend fun captureWebViewUrls(pageUrl: String, pattern: Regex, timeout: Long): List<String> = error("unused")
    }
}
