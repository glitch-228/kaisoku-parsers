package org.koitharu.kotatsu.parsers

import com.koushikdutta.quack.QuackContext
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.model.search.MangaSearchQuery
import org.koitharu.kotatsu.parsers.network.UserAgents
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Explicit, anonymous and bounded diagnostics. Uses platform TLS and hostname verification. */
@Tag("live")
internal class StrictSourceChecksTest {
    @Test fun targetedReadingChains() = runBlocking {
        val names = System.getenv("SOURCE_CHECKS").orEmpty().split(',').filter { it.isNotBlank() }
        check(names.isNotEmpty()) { "Set SOURCE_CHECKS to an explicit bounded source list" }
        val output = File(checkNotNull(System.getenv("SOURCE_CHECK_OUT")))
        output.mkdirs()
        val results = JSONArray()
        for (name in names) {
            val row = JSONObject().put("source", name).put("checked_at", Instant.now().toString())
                .put("tls", "platform certificate and hostname verification")
            val context = StrictContext(File(output, name))
            try {
                val source = MangaParserSource.valueOf(name)
                val parser = context.newParserInstance(source)
                context.parser = parser
                row.put("stage", "list")
                val entries = parser.getList(MangaSearchQuery.EMPTY)
                row.put("list_count", entries.size)
                val entry = entries.firstOrNull() ?: error("Empty list")
                row.put("manga_url", entry.url).put("manga_id", entry.id)
                row.put("stage", "detail")
                val details = parser.getDetails(entry)
                check(entry.id == details.id) { "Detail changed manga ID" }
                val chapters = details.chapters.orEmpty()
                row.put("chapter_count", chapters.size)
                val chapter = chapters.firstOrNull() ?: error("Empty chapter list")
                row.put("chapter_url", chapter.url).put("chapter_id", chapter.id)
                row.put("stage", "pages")
                val pages = parser.getPages(chapter)
                row.put("page_count", pages.size)
                val page = pages.firstOrNull() ?: error("Empty pages")
                row.put("stage", "resolve-image")
                val url = parser.getPageUrl(page)
                row.put("image_url", url)
                row.put("stage", "image-prefix")
                val request = Request.Builder().url(url).headers(parser.getRequestHeaders())
                    .header("Range", "bytes=0-1023").tag(MangaSource::class.java, source).build()
                context.imagePrefix = true
                context.httpClient.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "Image HTTP ${response.code}" }
                    val mime = response.header("Content-Type").orEmpty()
                    check(mime.startsWith("image/")) { "Image content type $mime" }
                    val prefix = response.body!!.byteStream().readNBytes(1024)
                    check(prefix.isNotEmpty()) { "Empty image prefix" }
                    row.put("image_prefix_bytes", prefix.size).put("image_type", mime)
                }
                row.put("status", "passed")
                if (parser.filterCapabilities.isSearchSupported) {
                    row.put("stage", "search")
                    context.imagePrefix = false
                    try {
                        val searchParser = context.newParserInstance(source)
                        context.parser = searchParser
                        val matches = searchParser.getList(0, searchParser.availableSortOrders.first(),
                            MangaListFilter(query = details.title.take(128)))
                        row.put("search_count", matches.size)
                        check(matches.isNotEmpty()) { "Exact detail title search returned no results" }
                    } catch (error: Throwable) {
                        row.put("status", "reader-passed-search-failed")
                            .put("search_error", "${error.javaClass.simpleName}: ${error.message}")
                    }
                }
            } catch (error: Throwable) {
                row.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
                row.put("stack", JSONArray(error.stackTrace.take(6).map { it.toString() }))
            } finally {
                row.put("requests", context.requests)
                File(output, "$name.json").writeText(row.toString(2) + "\n")
                results.put(row)
                File(output, "results.json").writeText(results.toString(2) + "\n")
                println("$name: ${row.optString("status")} at ${row.optString("stage")}: ${row.optString("error")}")
                context.httpClient.connectionPool.evictAll()
                context.httpClient.dispatcher.executorService.shutdown()
            }
        }
    }

    private class StrictContext(private val output: File) : MangaLoaderContext() {
        var parser: MangaParser? = null
        var imagePrefix = false
        val requests = JSONArray()
        override val cookieJar = InMemoryCookieJar()
        override val httpClient = OkHttpClient.Builder().cookieJar(cookieJar)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(System.getenv("SOURCE_CHECK_TIMEOUT_S")?.toLongOrNull() ?: 15L, TimeUnit.SECONDS)
            .callTimeout(System.getenv("SOURCE_CHECK_TIMEOUT_S")?.toLongOrNull()?.plus(10) ?: 25L, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val request = chain.request().newBuilder().apply {
                    if (chain.request().header("Referer") == null) parser?.let { header("Referer", "https://${it.domain}/") }
                }.build()
                val proxy = object : Interceptor.Chain by chain {
                    override fun request() = request
                }
                (parser as? Interceptor)?.intercept(proxy) ?: chain.proceed(request)
            }
            .addInterceptor { chain ->
                check(requests.length() < (System.getenv("SOURCE_CHECK_MAX_REQUESTS")?.toIntOrNull() ?: 18)) { "Per-source request bound reached" }
                val item = JSONObject().put("method", chain.request().method).put("url", chain.request().url)
                requests.put(item)
                try {
                    val response = chain.proceed(chain.request())
                    item.put("status", response.code).put("final_url", response.request.url)
                        .put("content_type", response.header("Content-Type"))
                    if (imagePrefix) response else {
                        val body = response.body ?: throw IOException("Missing response body")
                        val media = body.contentType()
                        val data = body.byteStream().use { it.readNBytes(2_000_001) }
                        response.close()
                        check(data.size <= 2_000_000) { "Response size bound reached" }
                        output.mkdirs()
                        File(output, "${requests.length()}.body").writeBytes(data)
                        item.put("bytes", data.size)
                        response.newBuilder().body(data.toResponseBody(media)).build()
                    }
                } catch (error: Throwable) {
                    item.put("error", "${error.javaClass.simpleName}: ${error.message}")
                    throw error
                }
            }.build()
        override fun getConfig(source: MangaSource): MangaSourceConfig {
            val overrides = System.getenv("SOURCE_DOMAIN_OVERRIDES").orEmpty().split(',')
                .mapNotNull { entry -> entry.split('=', limit = 2).takeIf { it.size == 2 } }
                .associate { it[0] to it[1] }
            val override = overrides[source.name] ?: return SourceConfigMock()
            require(override.matches(Regex("[A-Za-z0-9.-]+"))) { "Invalid diagnostic domain override" }
            return object : MangaSourceConfig {
                @Suppress("UNCHECKED_CAST")
                override fun <T> get(key: ConfigKey<T>): T =
                    if (key is ConfigKey.Domain) override as T else key.defaultValue
            }
        }
        override fun getDefaultUserAgent() = UserAgents.FIREFOX_MOBILE
        override suspend fun evaluateJs(script: String): String? = evaluateJs("", script, 10_000L)
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? =
            QuackContext.create().use { it.evaluate(script)?.toString() }
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap) =
            error("Image transformation requires device validation")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
    }
}
