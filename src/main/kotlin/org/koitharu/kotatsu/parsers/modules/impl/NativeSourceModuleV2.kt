@file:OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)

package org.koitharu.kotatsu.parsers.modules.impl

import okhttp3.HttpUrl
import okhttp3.Interceptor
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.newParser
import org.koitharu.kotatsu.parsers.core.AbstractMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.modules.api.*
import org.koitharu.kotatsu.parsers.modules.impl.novel.*

/** Loaded inside the source module: MangaParser and MangaParserSource here are its private copies. */
public class NativeSourceModuleV2 : SourceModuleV2 {
    override fun catalogue(): List<SourceDescriptor> = MangaParserSource.entries.map { source ->
        SourceDescriptor(source.name, source.title, source.locale, source.contentType, emptyList(), source.isBroken, audience =
            if (source.contentType == ContentType.HENTAI) SourceAudienceV2.ADULT else SourceAudienceV2.SAFE)
    } + bundledTextCatalogue()

    public companion object {
        /** Compiled text sources only; avoids constructing the manga parser catalogue at app startup. */
        public fun bundledTextCatalogue(): List<SourceDescriptor> = NativeNovelSource.entries.map { SourceDescriptor(it.name, it.title, it.locale,
        ContentType.NOVEL, listOf(it.domain), isTextNovel = true, audience =
            if (it == NativeNovelSource.KATNOVELS) SourceAudienceV2.ADULT else SourceAudienceV2.MIXED) }
    }

    override suspend fun resolveLink(link: HttpUrl, host: HostServicesV2): Manga? {
        NativeNovelSource.entries.firstOrNull { it.domain.removePrefix("www.") == link.host.removePrefix("www.") }?.let {
            return create(it.name, host).resolveLink(link)
        }
        val context = ModuleLoaderContext(host)
        return context.newLinkResolver(link).getManga()?.let { manga -> manga.copy(source = host.source(manga.source.name),
            tags = manga.tags.mapTo(LinkedHashSet()) { it.copy(source = host.source(it.source.name)) },
            chapters = manga.chapters?.map { it.copy(source = host.source(it.source.name)) }) }
    }

    override fun create(sourceId: String, host: HostServicesV2): SourceClientV2 {
        val novel = when (sourceId) {
            NativeNovelSource.NOVELROLL.name -> NovelRollRepository(host)
            NativeNovelSource.NOVELNUKU.name -> NovelNukuRepository(host)
            NativeNovelSource.LUNOVEL.name -> LuNovelRepository(host)
            NativeNovelSource.KATNOVELS.name -> KatNovelsRepository(host)
            NativeNovelSource.SCROLLERSPUB.name -> ScrollersPubRepository(host)
            NativeNovelSource.NOVELPING.name -> NovelPingRepository(host)
            NativeNovelSource.WETRIEDTLS.name -> WeTriedTlsRepository(host)
            NativeNovelSource.CHIKARI_NOVELS.name -> ChikariNovelsRepository(host)
            else -> null
        }
        if (novel != null) return object : SourceClientV2 by novel {
            override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter) =
                novel.getList(offset, order, filter).map { manga -> manga.copy(source = host.source(manga.source.name),
                    tags = manga.tags.mapTo(LinkedHashSet()) { it.copy(source = host.source(it.source.name)) }) }
        }
        val source = MangaParserSource.valueOf(sourceId)
        val context = ModuleLoaderContext(host)
        return ParserClient(source.newParser(context), context, host)
    }

    private class ModuleLoaderContext(val host: HostServicesV2) : MangaLoaderContext() {
        val sourcesById = MangaParserSource.entries.associateBy { it.name }
        override val cookieJar get() = host.cookieJar
        override val httpClient = host.httpClient.newBuilder().apply {
            // Run before host interceptors so they see the host's canonical source/configuration.
            interceptors().add(0, Interceptor { chain ->
                val request = chain.request()
                val source = request.tag(MangaSource::class.java)
                chain.proceed(if (source == null) request else request.newBuilder()
                    .tag(MangaSource::class.java, host.source(source.name)).build())
            })
        }.build()
        override fun getConfig(source: MangaSource) = host.config(source.name)
        override fun getDefaultUserAgent() = host.defaultUserAgent()
        override fun getPreferredLocales() = host.preferredLocales()
        @Deprecated("Provide a base url")
        override suspend fun evaluateJs(script: String) = host.evaluateJs("", script, 10_000)
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long) =
            host.evaluateJs(baseUrl, script, timeout)
        override fun requestBrowserAction(parser: MangaParser, url: String): Nothing =
            host.requestBrowserAction(parser.source.name, url)
        override fun redrawImageResponse(response: okhttp3.Response, redraw: (org.koitharu.kotatsu.parsers.bitmap.Bitmap) -> org.koitharu.kotatsu.parsers.bitmap.Bitmap) =
            host.redrawImageResponse(response, redraw)
        override fun createBitmap(width: Int, height: Int) = host.createBitmap(width, height)
        override suspend fun interceptWebViewRequests(url: String, config: org.koitharu.kotatsu.parsers.webview.InterceptionConfig) =
            host.interceptWebViewRequests(url, config)
        override suspend fun captureWebViewUrls(pageUrl: String, urlPattern: Regex, timeout: Long) =
            host.captureWebViewUrls(pageUrl, urlPattern, timeout)
    }

    private class ParserClient(
        val parser: MangaParser,
        val context: ModuleLoaderContext,
        val host: HostServicesV2,
    ) : SourceClientV2 {
        override val sourceId get() = parser.source.name
        override val sortOrders get() = parser.availableSortOrders
        override val filterCapabilities get() = parser.filterCapabilities
        override val config get() = parser.config
        override val domainKey get() = parser.configKeyDomain
        override val domain get() = parser.domain
        override val supportsRelated get() = parser.javaClass.getMethod("getRelatedManga", Manga::class.java,
            kotlin.coroutines.Continuation::class.java).declaringClass != AbstractMangaParser::class.java
        override val authorization get() = parser.authorizationProvider?.let { provider -> object : SourceAuthV2 {
            override val authUrl get() = provider.authUrl
            override suspend fun isAuthorized() = provider.isAuthorized()
            override suspend fun getUsername() = provider.getUsername()
        } }
        override fun configKeys() = ArrayList<org.koitharu.kotatsu.parsers.config.ConfigKey<*>>().also(parser::onCreateConfig)
        override fun requestHeaders() = parser.getRequestHeaders()
        override fun intercept(chain: Interceptor.Chain) = parser.intercept(chain)
        override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter) =
            parser.getList(offset, order, filter.copy(
                tags = filter.tags.mapTo(LinkedHashSet()) { it.copy(source = moduleSource(it.source)) },
                tagsExclude = filter.tagsExclude.mapTo(LinkedHashSet()) { it.copy(source = moduleSource(it.source)) },
            )).map(::toHost)
        override suspend fun getDetails(manga: Manga) = toHost(parser.getDetails(toModule(manga)))
        override suspend fun getPages(chapter: MangaChapter) =
            parser.getPages(chapter.copy(source = moduleSource(chapter.source))).map { it.copy(source = host.source(it.source.name)) }
        override suspend fun getPageUrl(page: MangaPage) = parser.getPageUrl(page.copy(source = moduleSource(page.source)))
        override suspend fun getFilterOptions() = parser.getFilterOptions().let { options ->
            options.copy(availableTags = options.availableTags.mapTo(LinkedHashSet()) { it.copy(source = host.source(it.source.name)) })
        }
        override suspend fun getFavicons() = parser.getFavicons()
        override suspend fun getRelated(seed: Manga) = parser.getRelatedManga(toModule(seed)).map(::toHost)
        override suspend fun resolveLink(link: HttpUrl) =
            parser.resolveLink(context.newLinkResolver(link), link)?.let(::toHost)
        private fun moduleSource(source: MangaSource): MangaSource =
            context.sourcesById[source.name] ?: source
        private fun toModule(manga: Manga) = manga.copy(source = moduleSource(manga.source),
            tags = manga.tags.mapTo(LinkedHashSet()) { it.copy(source = moduleSource(it.source)) },
            chapters = manga.chapters?.map { it.copy(source = moduleSource(it.source)) })
        private fun toHost(manga: Manga) = manga.copy(source = host.source(manga.source.name),
            tags = manga.tags.mapTo(LinkedHashSet()) { it.copy(source = host.source(it.source.name)) },
            chapters = manga.chapters?.map { it.copy(source = host.source(it.source.name)) })
    }
}
