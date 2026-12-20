package org.koitharu.kotatsu.parsers.site.fr

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.urlDecode
import org.koitharu.kotatsu.parsers.util.urlEncoded

import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.model.Favicon
import org.koitharu.kotatsu.parsers.model.Favicons

import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl
import java.util.EnumSet

@MangaSourceParser("ANIMESAMA", "AnimeSama", "fr")
internal class AnimeSama(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.ANIMESAMA, pageSize = 48) {

    override val configKeyDomain = ConfigKey.Domain("anime-sama.tv")
    private val requestDomain get() = if (domain == "anime-sama.eu") "anime-sama.tv" else domain
    private val baseUrl get() = "https://$requestDomain"
    private val cdnUrl get() = "$baseUrl/s2/scans/"

    override suspend fun getFavicons(): Favicons {
        return Favicons(
            listOf(
                Favicon("https://cdn.jsdelivr.net/gh/Anime-Sama/IMG@img/autres/logo.png", 2600, null),
            ),
            domain,
        )
    }

    override fun getRequestHeaders() = super.getRequestHeaders().newBuilder()
        .set("Referer", "$baseUrl/")
        .set("Accept-Language", "fr-FR")
        .build()

    private var cachedGenres: Set<MangaTag>? = null

    private suspend fun fetchGenres(): Set<MangaTag> {
        if (cachedGenres != null) return cachedGenres!!
        val doc = webClient.httpGet("$baseUrl/catalogue", getRequestHeaders()).parseHtml()
        val tags = doc.select("#list_genres #genreList label").mapNotNull { label ->
            val input = label.selectFirst("input[name=genre[]]") ?: return@mapNotNull null
            val value = input.attr("value")
            val name = label.selectFirst("span")?.text() ?: return@mapNotNull null
            MangaTag(name, value, source)
        }.toSet()
        cachedGenres = tags
        return tags
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.ALPHABETICAL, // catalogue listing
        SortOrder.UPDATED       // latest additions on homepage
    )

    override val defaultSortOrder: SortOrder = SortOrder.ALPHABETICAL

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isMultipleTagsSupported = true,
    )

    override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
        availableTags = fetchGenres(),
        availableStates = emptySet()
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim().orEmpty()

        if (query.startsWith("http")) {
            val url = query.toHttpUrlOrNull()
            if (url != null && url.host == requestDomain && url.pathSegments.contains("catalogue")) {
                return fetchMangaFromUrl(url)
            }
        }

        if (query.isNotEmpty()) {
            return fetchSearch(query, filter.tags.map { it.key }, page)
        }
        return when (order) {
            SortOrder.UPDATED   -> if (page > 1) emptyList() else fetchLatest()
            else                -> fetchSearch("", filter.tags.map { it.key }, page)  // ALPHABETICAL or any other
        }
    }

    private suspend fun fetchMangaFromUrl(url: HttpUrl): List<Manga> {
        val path = catalogPath(url.encodedPath) ?: return emptyList()
        val doc = webClient.httpGet("$baseUrl$path", getRequestHeaders()).parseHtml()
        return listOf(parseMangaDetails(doc, mangaFor(path, "")))
    }

    private suspend fun fetchLatest(): List<Manga> {
        val doc = webClient.httpGet(baseUrl, getRequestHeaders()).parseHtml()
        return doc.select("div#containerAjoutsScans > div").mapNotNull { el ->
            parseCardElement(el)
        }.distinctBy { it.id }
    }

    private suspend fun fetchSearch(query: String, genreIds: List<String>, page: Int): List<Manga> {
        val urlBuilder = "$baseUrl/catalogue".toHttpUrl().newBuilder()
            .addQueryParameter("type[]", "Scans")
            .addQueryParameter("page", page.toString())
        if (query.isNotEmpty()) urlBuilder.addQueryParameter("search", query)
        genreIds.forEach { urlBuilder.addQueryParameter("genre[]", it) }
        val doc = webClient.httpGet(urlBuilder.build().toString(), getRequestHeaders()).parseHtml()
        val servedPage = doc.selectFirst(".pagi-actuelle")?.text()?.trim()?.toIntOrNull() ?: 1
        if (servedPage != page) return emptyList()
        return doc.select("div#list_catalog > div").mapNotNull { el -> parseCardElement(el) }
    }

    private fun catalogPath(url: String): String? {
        val slug = CATALOGUE_REGEX.find(url)?.groupValues?.get(1) ?: return null
        return "/catalogue/$slug/"
    }

    private fun mangaFor(path: String, title: String, coverUrl: String? = null) = Manga(
        id = generateUid("https://anime-sama.eu$path"),
        url = path,
        publicUrl = "$baseUrl$path",
        title = title,
        coverUrl = coverUrl,
        altTitles = emptySet(),
        rating = RATING_UNKNOWN,
        contentRating = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = source
    )

    private fun parseCardElement(el: Element): Manga? {
        val path = catalogPath(el.attr("data-url").ifEmpty { el.selectFirst("a[href]")?.attr("href").orEmpty() })
            ?: return null
        val title = (el.selectFirst("h3.as-carte-titre")?.text() ?: el.attr("data-nom")).trim()
        if (title.isEmpty()) return null
        return mangaFor(path, title, el.selectFirst("img")?.absUrl("src")?.ifEmpty { null })
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val mangaUrl = manga.url.toAbsoluteUrl(requestDomain)
        val doc = webClient.httpGet(mangaUrl, getRequestHeaders()).parseHtml()
        val chapters = parseChapters(manga.url, manga.title)
        return parseMangaDetails(doc, manga).copy(chapters = chapters)
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host != requestDomain) return null
        val path = catalogPath(link.encodedPath) ?: return null
        return getDetails(mangaFor(path, ""))
    }

    private fun parseMangaDetails(doc: Document, manga: Manga): Manga {
        val title = doc.selectFirst("h1#titreOeuvre")?.text()?.trim()
        val cover = doc.selectFirst("div.oe-affiche img")?.absUrl("src")?.ifEmpty { null }
        val author = doc.selectFirst("dt:containsOwn(Créateur) + dd")?.text()
        val statusText = doc.selectFirst("dt:containsOwn(Statut) + dd")?.text()?.trim()
        val state = when (statusText?.lowercase()) {
            "en cours" -> MangaState.ONGOING
            "terminé" -> MangaState.FINISHED
            else -> null
        }
        val description = doc.selectFirst("p#synopsisText")?.text()
        val tags = doc.select(".oe-genres a.genre-pill").map { it.text().trim() }.filter { it.isNotEmpty() }
            .map { MangaTag(title = it, key = it, source = source) }.toSet()

        return manga.copy(
            title = if (title.isNullOrEmpty()) manga.title else title,
            coverUrl = cover ?: manga.coverUrl,
            tags = tags,
            state = state,
            authors = setOfNotNull(author),
            description = description,
        )
    }

	private suspend fun parseChapters(mangaUrl: String, mangaTitle: String): List<MangaChapter> {
		return try {
			val subDoc = webClient.httpGet("$baseUrl${mangaUrl.trimEnd('/')}/scan/vf").parseHtml()
			parseChapterListFromJs(subDoc).ifEmpty {
				parseChaptersFromJsonApi(mangaUrl, mangaTitle)
			}
		} catch (_: Exception) {
			parseChaptersFromJsonApi(mangaUrl, mangaTitle)
		}
	}

	private suspend fun parseChapterListFromJs(doc: Document): List<MangaChapter> {
		val title = doc.selectFirst("#titreOeuvre")?.text().orEmpty()
		val chapterUrlBuilder = doc.baseUri().toHttpUrl()
			.newBuilder()
			.query(null)
			.addPathSegment("episodes.js")
			.addQueryParameter("title", title)

		val jsContent = webClient.httpGet(chapterUrlBuilder.build()).parseRaw()
		val episodeNumbers = Regex("""eps(\d+)""").findAll(jsContent)
			.mapNotNull { it.groupValues[1].toIntOrNull() }
			.distinct()
			.sorted()
			.toList()

		return episodeNumbers.mapIndexed { index, number ->
			val chapterId = index + 1
			val url = chapterUrlBuilder
				.addQueryParameter("id", chapterId.toString())
				.build()
				.toString()
				.removePrefix("https://$requestDomain")

			MangaChapter(
				id = generateUid(url),
				title = "Chapitre $number",
				number = number.toFloat(),
				volume = 0,
				url = url,
				scanlator = null,
				uploadDate = 0,
				branch = null,
				source = source,
			)
		}
	}

	private suspend fun parseChaptersFromJsonApi(
		mangaUrl: String,
		mangaTitle: String
	): List<MangaChapter> {
		val chapterInfoUrl =
			"$baseUrl/s2/scans/get_nb_chap_et_img.php?oeuvre=${mangaTitle.urlEncoded()}"

		return try {
			val chapterInfo = webClient.httpGet(chapterInfoUrl).parseJson()
			chapterInfo.keys().asSequence()
				.mapNotNull { it.toIntOrNull() }
				.sorted()
				.map { chapterNumber ->
					val dataUrl = "$mangaUrl#${mangaTitle.urlEncoded()}#$chapterNumber"
					MangaChapter(
						id = generateUid(dataUrl),
						title = "Chapitre $chapterNumber",
						number = chapterNumber.toFloat(),
						volume = 0,
						url = dataUrl,
						scanlator = null,
						uploadDate = 0,
						branch = null,
						source = source,
					)
				}.toList()
		} catch (_: Exception) {
			emptyList()
		}
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val encodedTitle = extractEncodedTitle(chapter.url) ?: return emptyList()
		val chapterInfoUrl = "$baseUrl/s2/scans/get_nb_chap_et_img.php?oeuvre=$encodedTitle"
		val decodedTitle = encodedTitle.urlDecode()

		return try {
			val chapterInfo = webClient.httpGet(chapterInfoUrl).parseJson()
			val chapterKey = chapter.number.toInt().toString()
			val pageCount = chapterInfo.optInt(chapterKey)

			if (pageCount == 0) return emptyList()

			(1..pageCount).map { pageIndex ->
				MangaPage(
					id = generateUid("${chapter.id}_$pageIndex"),
					url = "$cdnUrl$decodedTitle/$chapterKey/$pageIndex.jpg",
					preview = null,
					source = source,
				)
			}
		} catch (_: Exception) {
			emptyList()
		}
	}

	private fun normalizeTitle(title: String) = title.replace("’", "'")

	private fun extractEncodedTitle(url: String): String? {
		return if ('#' in url) {
			url.split('#').getOrNull(1)
		} else {
			"$baseUrl$url".toHttpUrl().queryParameter("title")
		}
	}
    private companion object {
        val CATALOGUE_REGEX = """/catalogue/([^/?#]+)""".toRegex()
    }
}
