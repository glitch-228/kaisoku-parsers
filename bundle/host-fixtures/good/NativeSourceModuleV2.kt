package org.koitharu.kotatsu.parsers.modules.impl

import okhttp3.*
import org.koitharu.kotatsu.parsers.config.*
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.modules.api.*

/** Synthetic IDs belong only to disposable Android acceptance; never included in the production publisher. */
class NativeSourceModuleV2 : SourceModuleV2 {
    init { if (false) error("rejected fixture") }
    override fun catalogue() = listOf(
        SourceDescriptor("HOST_NEW_MANGA_FIXTURE", "New manga fixture", "en", ContentType.MANGA, listOf("fixture.invalid")),
        SourceDescriptor("native-novel:HOST_NEW_NOVEL_FIXTURE", "New novel fixture", "en", ContentType.NOVEL,
            listOf("fixture.invalid"), isTextNovel = true, audience = SourceAudienceV2.MIXED),
    )
    override fun create(sourceId: String, host: HostServicesV2): SourceClientV2 {
        require(catalogue().any { it.id == sourceId })
        return Client(sourceId, host)
    }
    override suspend fun resolveLink(link: HttpUrl, host: HostServicesV2): Manga? =
        if (link.host == "fixture.invalid") Client(catalogue().first().id, host).seed() else null

    private class Client(override val sourceId: String, val host: HostServicesV2) : SourceClientV2 {
        override val sortOrders = setOf(SortOrder.UPDATED, SortOrder.RELEVANCE)
        override val filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
        override val config get() = host.config(sourceId)
        override val domainKey = ConfigKey.Domain("fixture.invalid")
        override val domain = "fixture.invalid"
        override val authorization: SourceAuthV2? = null
        override val supportsRelated = false
        override fun configKeys(): List<ConfigKey<*>> = listOf(domainKey)
        override fun requestHeaders() = Headers.Builder().add("Referer", "https://fixture.invalid/").build()
        override fun intercept(chain: Interceptor.Chain) = chain.proceed(chain.request())
        fun seed() = Manga(id = stable(sourceId + "/title"), title = "Fixture stable", altTitles = emptySet(),
            url = "/title", publicUrl = "https://fixture.invalid/title", rating = -1f, contentRating = null,
            coverUrl = null, tags = emptySet(), state = null, authors = emptySet(), source = host.source(sourceId))
        override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter) = if (offset == 0) listOf(seed()) else emptyList()
        override suspend fun getDetails(manga: Manga) = manga.copy(chapters = listOf(MangaChapter(
            stable(sourceId + "/chapter"), "Chapter one", 1f, 0, "/chapter", null, 0, null, host.source(sourceId))))
        override suspend fun getPages(chapter: MangaChapter) = listOf(MangaPage(chapter.id,
            if (sourceId.startsWith("native-novel:")) "<p>Text fixture</p>" else "https://fixture.invalid/page.png", null, host.source(sourceId)))
        override suspend fun getPageUrl(page: MangaPage) = page.url
        override suspend fun getFilterOptions() = MangaListFilterOptions()
        override suspend fun getFavicons() = Favicons.EMPTY
        override suspend fun getRelated(seed: Manga) = emptyList<Manga>()
        override suspend fun resolveLink(link: HttpUrl) = seed()
        override suspend fun getChapterHtml(chapter: MangaChapter) = "<p>Text fixture</p>"
        private fun stable(value: String): Long = value.fold(1125899906842597L) { hash, char -> 31 * hash + char.code }
    }
}
