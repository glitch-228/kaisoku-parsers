package org.koitharu.kotatsu.parsers.modules.api

import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig
import java.util.Locale

/** Parent-owned boundary. Source implementations and their enum never become host API. */
public interface SourceModuleV2 {
    public val apiVersion: Int get() = 2
    public fun catalogue(): List<SourceDescriptor>
    public fun create(sourceId: String, host: HostServicesV2): SourceClientV2
    public suspend fun resolveLink(link: HttpUrl, host: HostServicesV2): Manga?
}

public enum class SourceAudienceV2 { SAFE, MIXED, ADULT }

public data class SourceDescriptor(
    public val id: String,
    public val title: String,
    public val locale: String,
    public val contentType: ContentType,
    public val domains: List<String>,
    public val isBroken: Boolean = false,
    public val isTextNovel: Boolean = false,
    public val audience: SourceAudienceV2 = SourceAudienceV2.SAFE,
)

public interface SourceAuthV2 {
    public val authUrl: String
    public suspend fun isAuthorized(): Boolean
    public suspend fun getUsername(): String
}

public interface SourceClientV2 : Interceptor {
    public val sourceId: String
    public val sortOrders: Set<SortOrder>
    public val filterCapabilities: MangaListFilterCapabilities
    public val config: MangaSourceConfig
    public val domainKey: ConfigKey.Domain
    public val domain: String
    public val authorization: SourceAuthV2?
    public val supportsRelated: Boolean
    public fun configKeys(): List<ConfigKey<*>>
    public fun requestHeaders(): Headers
    public suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga>
    public suspend fun getDetails(manga: Manga): Manga
    public suspend fun getPages(chapter: MangaChapter): List<MangaPage>
    public suspend fun getPageUrl(page: MangaPage): String
    public suspend fun getFilterOptions(): MangaListFilterOptions
    public suspend fun getFavicons(): Favicons
    public suspend fun getRelated(seed: Manga): List<Manga>
    public suspend fun resolveLink(link: HttpUrl): Manga?
    public suspend fun getChapterHtml(chapter: MangaChapter): String =
        throw UnsupportedOperationException("This source does not provide chapter text")
}

/** Services remain host-owned, including credentials, TLS, foreground UI and actual WebView execution. */
public interface HostServicesV2 {
    public val httpClient: OkHttpClient
    public val cookieJar: CookieJar
    public fun source(id: String): MangaSource
    public fun config(id: String): MangaSourceConfig
    public fun defaultUserAgent(): String
    public fun preferredLocales(): List<Locale>
    public suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String?
    public fun requestBrowserAction(sourceId: String, url: String): Nothing
    public fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response
    public fun createBitmap(width: Int, height: Int): Bitmap
    public suspend fun interceptWebViewRequests(url: String, config: InterceptionConfig): List<InterceptedRequest>
    public suspend fun captureWebViewUrls(pageUrl: String, pattern: Regex, timeout: Long): List<String>
}
