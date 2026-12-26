package org.koitharu.kotatsu.parsers.site.loneseal.id

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.loneseal.LoneSealParser
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.parseJson

@MangaSourceParser("AINZSCANS", "AinzScans", "id")
internal class AinzScans(context: MangaLoaderContext) :
	LoneSealParser(context, MangaParserSource.AINZSCANS, "v1.ainzscans.uk") {
	override val configKeyDomain = ConfigKey.Domain("v1.ainzscans.uk", "v3.ainzscans01.com")

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		if (order != SortOrder.UPDATED || filter.isNotEmpty()) return super.getListPage(page, order, filter)
		val url = apiUrlBuilder().addPathSegment("updates")
			.addQueryParameter("limit", pageSize.toString())
			.addQueryParameter("page", page.toString())
			.build()
		val items = webClient.httpGet(url).parseJson().optJSONArray("items") ?: return emptyList()
		return items.mapJSONNotNull { item ->
			val slug = item.optString("series_slug").ifBlank { return@mapJSONNotNull null }
			parseManga(item.put("slug", slug).put("title", item.optString("series_title", slug)))
		}.distinctBy { it.id }
	}

	// Cached pages can still contain the retired AinzScans mirror URL.
	override suspend fun getPageUrl(page: MangaPage): String {
		val url = super.getPageUrl(page)
		return url.toHttpUrlOrNull()?.let(::kiryuuImageUrl) ?: url
	}

	private fun kiryuuImageUrl(url: HttpUrl): String? {
		val image = if (url.host == domain && url.encodedPath == "/api/agc-mirror/image-proxy") {
			url.queryParameter("url")?.toHttpUrlOrNull() ?: return null
		} else {
			url
		}
		val prefix = "/wp-content/uploads/images/"
		if (image.host != "yuucdn.com" || !image.encodedPath.startsWith(prefix)) return null
		return HttpUrl.Builder()
			.scheme("https")
			.host("cdn.kiryuu.io")
			.encodedPath("/ycdn/images/" + image.encodedPath.removePrefix(prefix))
			.build()
			.toString()
	}

	override fun normalizeImageUrl(url: String): String {
		val normalized = super.normalizeImageUrl(url)
		val httpUrl = normalized.toHttpUrlOrNull() ?: return normalized
		kiryuuImageUrl(httpUrl)?.let { return it }
		// The API still returns absolute upload URLs on retired AinzScans hosts.
		val current = if (httpUrl.encodedPath.startsWith("/api/uploads/") &&
			(httpUrl.host == "ainzscans01.com" || httpUrl.host.endsWith(".ainzscans01.com"))
		) {
			httpUrl.newBuilder().scheme("https").host(domain).port(443).build()
		} else {
			httpUrl
		}
		if (current.queryParameterNames.none { it in RESIZE_QUERY_PARAMS }) {
			return current.toString()
		}
		return current.newBuilder().apply {
			RESIZE_QUERY_PARAMS.forEach(::removeAllQueryParameters)
		}.build().toString()
	}

	override fun filterPageUrls(urls: List<String>): List<String> = urls.filterIndexed { index, url ->
		val filename = url.toHttpUrlOrNull()?.pathSegments?.lastOrNull() ?: return@filterIndexed true
		val isAd = when (index) {
			urls.lastIndex -> AD_DOMAIN_REGEX.matches(filename)
			urls.lastIndex - 2 -> AD_DONATION_REGEX.matches(filename) || AD_VOTE_POST_REGEX.matches(filename)
			0 -> AD_VOTE_PRE_REGEX.matches(filename)
			1 -> AD_READ_ON_REGEX.matches(filename)
			else -> false
		}
		!isAd
	}

	private companion object {
		val RESIZE_QUERY_PARAMS = arrayOf("w", "width", "resize")
		val AD_DOMAIN_REGEX = Regex("""^999(?:-\d+)?\.jpe?g$""")
		val AD_DONATION_REGEX = Regex("""^997(?:-\d+)?\.jpe?g$""")
		val AD_VOTE_PRE_REGEX = Regex("""^00\.0\.jpg$""")
		val AD_READ_ON_REGEX = Regex("""^00\.1\.jpg$""")
		val AD_VOTE_POST_REGEX = Regex("""^995\.jpg$""")
	}
}
