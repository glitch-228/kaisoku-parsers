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
            "native-novel:SCROLLERSPUB", "native-novel:KATNOVELS"), catalogue.filter { it.isTextNovel }.map { it.id }.toSet())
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
