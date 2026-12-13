package org.koitharu.kotatsu.parsers.site.ru.grouple

import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koitharu.kotatsu.parsers.InMemoryCookieJar
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*

internal class GroupleCatalogueTest {

    @ParameterizedTest
    @EnumSource(
        MangaParserSource::class,
        names = ["USAGI", "SEIMANGA", "READMANGA_RU", "SELFMANGA", "MINTMANGA", "ALLHENTAI"],
    )
    fun `new shells preserve legacy identities and avoid repeated shell requests`(source: MangaParserSource) = runTest {
        val legacy = Context(source, modern = false)
        val original = legacy.parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
        val modern = Context(source)
        val migrated = modern.parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single()
        assertEquals(original, migrated)
        modern.parser.getList(50, SortOrder.UPDATED, MangaListFilter())
        assertEquals(listOf("/list", RESULTS, RESULTS), modern.requests.map { it.encodedPath })
        assertEquals(listOf("0", "0", "50"), modern.requests.map { it.queryParameter("offset") })
        assertEquals(listOf("/list"), legacy.requests.map { it.encodedPath })
    }

    @ParameterizedTest
    @EnumSource(SortOrder::class, names = ["ALPHABETICAL", "POPULARITY", "UPDATED", "ADDED", "NEWEST", "RATING"])
    fun `fallback preserves catalogue ordering and page boundaries`(order: SortOrder) = runTest {
        val context = Context(MangaParserSource.USAGI)
        context.parser.getList(1, order, MangaListFilter())
        val request = context.requests.last()
        val expected = when (order) {
            SortOrder.ALPHABETICAL -> "NAME"
            SortOrder.POPULARITY -> "RATING"
            SortOrder.UPDATED -> "DATE_UPDATE"
            SortOrder.ADDED, SortOrder.NEWEST -> "DATE_CREATE"
            SortOrder.RATING -> "USER_RATING"
            else -> error("Unselected sort order")
        }
        assertEquals(expected, request.queryParameter("sortType"))
        assertEquals("50", request.queryParameter("offset"))
    }

    @Test fun `query filters retain their own sorting and never load a catalogue shell`() = runTest {
        val context = Context(MangaParserSource.SEIMANGA)
        context.parser.getList(50, SortOrder.ADDED, MangaListFilter(query = "example"))
        assertEquals(listOf(RESULTS), context.requests.map { it.encodedPath })
        assertEquals("example", context.requests.single().queryParameter("q"))
        assertEquals("50", context.requests.single().queryParameter("offset"))
        assertEquals("YEAR", context.requests.single().queryParameter("sortType"))
    }

    @Test fun `genre year and completion filters survive catalogue detection`() = runTest {
        val context = Context(MangaParserSource.SEIMANGA)
        context.parser.getList(0, SortOrder.UPDATED, MangaListFilter())
        val tag = MangaTag("Боевик", "action", context.parser.source)
        context.parser.getList(50, SortOrder.POPULARITY, MangaListFilter(
            tags = setOf(tag), yearFrom = 2000, yearTo = 2020, states = setOf(MangaState.FINISHED),
        ))
        val request = context.requests.last()
        assertEquals("in", request.queryParameter("el_1346"))
        assertEquals("in", request.queryParameter("s_completed"))
        assertEquals("2000,2020", request.queryParameter("years"))
        assertEquals("POPULARITY", request.queryParameter("sortType"))
        assertEquals(1, context.requests.count { it.encodedPath == "/list" })
    }

    @Test fun `modern user tag retains its explicit element filter`() = runTest {
        val context = Context(MangaParserSource.SEIMANGA)
        val tag = MangaTag("#Artifacts", "artefakty", context.parser.source)
        context.parser.getList(1, SortOrder.UPDATED, MangaListFilter(tags = setOf(tag)))
        assertEquals(listOf("/list/tag/artefakty", RESULTS), context.requests.map { it.encodedPath })
        assertEquals("in", context.requests.last().queryParameter("el_6534"))
        assertEquals("50", context.requests.last().queryParameter("offset"))
        assertFalse(context.requests.any { it.encodedPath == "/search/advanced" })
    }

    @Test fun `legacy user tags do not change routes`() = runTest {
        val context = Context(MangaParserSource.MINTMANGA, modern = false)
        val tag = MangaTag("#Artifacts", "artefakty", context.parser.source)
        context.parser.getList(0, SortOrder.POPULARITY, MangaListFilter(tags = setOf(tag)))
        assertEquals(listOf("/list/tag/artefakty"), context.requests.map { it.encodedPath })
    }

    @Test fun `unresolved tag is an error rather than an unfiltered catalogue`() = runTest {
        val context = Context(MangaParserSource.SEIMANGA, tagMetadata = false)
        val tag = MangaTag("#Artifacts", "artefakty", context.parser.source)
        try {
            context.parser.getList(0, SortOrder.UPDATED, MangaListFilter(tags = setOf(tag)))
            fail<Unit>("Missing tag metadata must not return all titles")
        } catch (_: ParseException) { }
        assertEquals(listOf("/list/tag/artefakty"), context.requests.map { it.encodedPath })
    }

    @Test fun `unrecognized and challenge pages do not trigger search fallback`() = runTest {
        val context = Context(MangaParserSource.USAGI, shell = "<body>Please sign in or solve the challenge</body>")
        try {
            context.parser.getList(0, SortOrder.UPDATED, MangaListFilter())
            fail<Unit>("Unknown page must remain an error")
        } catch (_: ParseException) { }
        assertEquals(listOf("/list"), context.requests.map { it.encodedPath })
    }

    @Test fun `empty result is accepted and fallback never recurses`() = runTest {
        val empty = Context(MangaParserSource.USAGI, result = "<p>Ничего не найдено</p>")
        assertTrue(empty.parser.getList(0, SortOrder.UPDATED, MangaListFilter()).isEmpty())
        assertTrue(empty.parser.getList(50, SortOrder.UPDATED, MangaListFilter()).isEmpty())
        assertEquals(3, empty.requests.size)
        val invalid = Context(MangaParserSource.USAGI, result = SHELL)
        try {
            invalid.parser.getList(0, SortOrder.UPDATED, MangaListFilter())
            fail<Unit>("Invalid search results must not recurse or become empty success")
        } catch (_: ParseException) { }
        assertEquals(listOf("/list", RESULTS), invalid.requests.map { it.encodedPath })
    }

    @Test fun `route detection is scoped to the configured domain`() = runTest {
        val context = Context(MangaParserSource.USAGI)
        context.parser.getList(0, SortOrder.UPDATED, MangaListFilter())
        context.domain = "changed.example"
        context.parser.getList(50, SortOrder.UPDATED, MangaListFilter())
        assertEquals(listOf("catalog.example", "catalog.example", "changed.example", "changed.example"),
            context.requests.map { it.host })
        assertEquals(listOf("/list", RESULTS, "/list", RESULTS), context.requests.map { it.encodedPath })
    }

    @Test fun `details deduplicate numeric tags in favour of usable slugs`() = runTest {
        val context = Context(MangaParserSource.SEIMANGA)
        val manga = context.parser.getList(0, SortOrder.UPDATED, MangaListFilter()).single().copy(
            tags = setOf(MangaTag("Боевик", "1346", context.parser.source)),
        )
        val details = context.parser.getDetails(manga)
        assertEquals(listOf("action"), details.tags.filter { it.title == "Боевик" }.map { it.key })
        assertEquals(manga.id, details.id)
        assertEquals("An intact description", details.description)
    }

    private class Context(
        source: MangaParserSource,
        private val modern: Boolean = true,
        private val tagMetadata: Boolean = true,
        private val shell: String = SHELL,
        private val result: String = TILES,
    ) : MangaLoaderContext() {
        var domain = "catalog.example"
        val requests = mutableListOf<HttpUrl>()
        override val cookieJar = InMemoryCookieJar()
        override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url
            val path = request.url.encodedPath
            val html = when {
                path == "/example-work" -> """
                    <div class='cr-hero-container'>
                    <div class='subject-meta'><a class='element-link' href='/list/genre/action'>Боевик</a></div>
                    <div itemprop='description'>An intact description</div></div>
                """.trimIndent()
                path == RESULTS -> result
                path == "/search/advanced" -> FILTERS
                path.startsWith("/list") -> if (modern) {
                    // The real catalogue puts the selected tag in the head, outside the body grid.
                    "<html><head>${if (tagMetadata) TAG_DATA else ""}</head><body>$shell</body></html>"
                } else {
                    "<div id='mangaBox'>$TILES</div>"
                }
                else -> error("Unexpected request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(html.toResponseBody("text/html".toMediaType())).build()
        }.build()
        val parser: GroupleParser = when (source) {
            MangaParserSource.USAGI -> UsagiParser(this)
            MangaParserSource.SEIMANGA -> SeiMangaParser(this)
            MangaParserSource.READMANGA_RU -> ReadmangaParser(this)
            MangaParserSource.SELFMANGA -> SelfMangaParser(this)
            MangaParserSource.MINTMANGA -> MintMangaParser(this)
            MangaParserSource.ALLHENTAI -> AllHentaiParser(this)
            else -> error("Not a Grouple source")
        }
        override fun getConfig(source: MangaSource): MangaSourceConfig = object : MangaSourceConfig {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(key: ConfigKey<T>): T =
                if (key is ConfigKey.Domain) domain as T else key.defaultValue
        }
        override fun getDefaultUserAgent() = "test-agent"
        override suspend fun evaluateJs(script: String): String? = error("Catalogue loading does not need JavaScript")
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? =
            error("Catalogue loading does not need JavaScript")
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("unused")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
    }

    private companion object {
        const val RESULTS = "/search/advancedResults"
        const val SHELL = "<div id='catalog-grid'></div>"
        const val TAG_DATA = """
            <script>window.__INITIAL_ELEMENT =
            {"dataKey":"tag","id":"6534","name":"Artifacts; tools","excluded":false};
            window.unrelated = true;</script>
        """
        const val FILTERS = """<script>window.__FILTERS.genre = {"1346":"Боевик"};</script>"""
        const val TILES = """
            <div class="tiles row"><div class="tile">
            <div class="img"><a href="/example-work">
            <img class="lazy" data-original="https://images.example/work_p.jpg"></a></div>
            <div class="desc"><h3><a href="/example-work">Example work</a></h3><h5>Alternative</h5>
            <div class="tile-info"><a class="person-link">Author</a>
            <a class="element-link" href="/list/genre/action">Боевик</a></div>
            </div><span class="compact-rate" title="8.5"></span></div></div>
        """
    }
}
