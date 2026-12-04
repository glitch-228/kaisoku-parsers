@file:OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)
package org.koitharu.kotatsu.parsers.modules.impl.novel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.modules.api.*
import org.koitharu.kotatsu.parsers.util.await
import org.koitharu.kotatsu.parsers.util.longHashCode as orgHash
import java.io.IOException

public abstract class BaseNovelClientV2(
    protected val host: HostServicesV2,
    protected val source: NativeNovelSource,
) : SourceClientV2 {
    protected val httpClient = host.httpClient
    private val requests = Semaphore(2)
    override val sourceId get() = source.name
    override val config get() = host.config(source.name)
    override val domainKey = ConfigKey.Domain(source.domain)
    override val domain get() = source.domain
    override val authorization: SourceAuthV2? = null
    override val supportsRelated = false
    override val sortOrders: Set<SortOrder> = setOf(SortOrder.POPULARITY, SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.RELEVANCE)
    public open var defaultSortOrder = SortOrder.POPULARITY
    override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true, isSearchWithFiltersSupported = true)
    override suspend fun getFilterOptions() = MangaListFilterOptions()
    override suspend fun getPageUrl(page: MangaPage) = page.url
    override suspend fun getRelated(seed: Manga): List<Manga> = emptyList()
    override suspend fun getFavicons() = Favicons.EMPTY
    override suspend fun resolveLink(link: HttpUrl): Manga? {
        if (link.host.removePrefix("www.") != source.domain.removePrefix("www.")) return null
        if (link.pathSegments.none { it in setOf("novel", "book", "series") } ||
            link.pathSegments.any { it.startsWith("chapter-", true) }) return null
        val url = link.newBuilder().fragment(null).query(null).build().toString().removeSuffix("/")
        return getDetails(Manga(id = (source.name + "_" + url).orgHash(), title = "", altTitles = emptySet(),
            url = url, publicUrl = url, rating = -1f, contentRating = null, coverUrl = null, tags = emptySet(),
            state = null, authors = emptySet(), largeCoverUrl = null, description = null, chapters = null,
            source = host.source(source.name)))
    }
    override fun configKeys(): List<ConfigKey<*>> = emptyList()
    override fun requestHeaders(): Headers = Headers.Builder().add("Referer", source.defaultUrl + "/").build()
    override fun intercept(chain: Interceptor.Chain) = chain.proceed(chain.request())
    override suspend fun getChapterHtml(chapter: MangaChapter) = getPages(chapter).joinToString("\n") { it.url }
    override suspend fun getDetails(manga: Manga) = mapped(getDetailsImpl(manga))
    override suspend fun getPages(chapter: MangaChapter) = getPagesImpl(chapter).map { it.copy(source = host.source(it.source.name)) }
    public abstract suspend fun getDetailsImpl(manga: Manga): Manga
    public abstract suspend fun getPagesImpl(chapter: MangaChapter): List<MangaPage>
    protected open val defaultUserAgent: String? = null
    protected fun mapped(manga: Manga) = manga.copy(source = host.source(manga.source.name),
        tags = manga.tags.mapTo(LinkedHashSet()) { it.copy(source = host.source(it.source.name)) },
        chapters = manga.chapters?.map { it.copy(source = host.source(it.source.name)) })
    protected suspend fun fetchDocument(url: String, headers: Map<String, String> = emptyMap()): Document =
        Jsoup.parse(fetchString(url, headers + ("Accept" to "text/html,application/xhtml+xml,*/*;q=0.8")), url)

    protected suspend fun fetchString(url: String, headers: Map<String, String> = emptyMap()): String =
        request(Request.Builder().url(url), headers)

    protected suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String> = emptyMap()): String =
        request(Request.Builder().url(url).post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType())), headers)

    protected suspend fun fetchRequest(value: Request): String = request(value.newBuilder(), emptyMap())

    private suspend fun request(builder: Request.Builder, headers: Map<String, String>): String = requests.withPermit {
        builder.tag(MangaSource::class.java, host.source(source.name)).header("Referer", source.defaultUrl + "/").header("Accept-Language", "en-US,en;q=0.9")
        defaultUserAgent?.let { builder.header("User-Agent", it) }
        headers.forEach { (name, value) -> builder.header(name, value) }
        httpClient.newCall(builder.build()).await().use { response ->
            if (!response.isSuccessful) throw IOException("Novel request returned HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty novel response")
            if (body.contentLength() > MAX_RESPONSE) throw IOException("Novel response is too large")
            kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                val input = body.source()
                input.request(MAX_RESPONSE + 1)
                if (input.buffer.size > MAX_RESPONSE) throw IOException("Novel response is too large")
                val bytes = input.readByteArray()
                if (bytes.size > MAX_RESPONSE) throw IOException("Novel response is too large")
                String(bytes, body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
            }
        }
    }

    private companion object { const val MAX_RESPONSE = 8L * 1024 * 1024 }
}
