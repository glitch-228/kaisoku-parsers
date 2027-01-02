package org.koitharu.kotatsu.parsers.site.mangareader.id

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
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
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.requireSrc
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toRelativeUrl
import java.time.Instant
import java.util.EnumSet

@MangaSourceParser("KOMIKU", "Komiku", "id")
internal class Komiku(context: MangaLoaderContext) : PagedMangaParser(context, MangaParserSource.KOMIKU, 24) {

	override val configKeyDomain = ConfigKey.Domain("komiku.to", "komiku.org")
	private val optionsMutex = Mutex()
	@Volatile private var optionsCache: MangaListFilterOptions? = null

	override val availableSortOrders: Set<SortOrder>
		get() = EnumSet.of(SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.ALPHABETICAL)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isMultipleTagsSupported = true,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions = optionsCache ?: optionsMutex.withLock {
		optionsCache ?: readOptions(api("comics").getJSONObject("filters")).also { optionsCache = it }
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val url = apiUrl(if (query.isEmpty()) "comics" else "search").newBuilder()
			.addQueryParameter("page", page.toString())
		if (query.isNotEmpty()) {
			url.addQueryParameter("q", query)
		} else {
			url.addQueryParameter("sort", when (order) {
				SortOrder.UPDATED -> "latest"
				SortOrder.NEWEST -> "new"
				SortOrder.POPULARITY -> "popular"
				SortOrder.ALPHABETICAL -> "title"
				else -> throw UnsupportedOperationException("Unsupported sort order")
			})
			if (filter.tags.isNotEmpty()) {
				url.addQueryParameter("genre", filter.tags.joinToString(",") { it.key })
				url.addQueryParameter("match", "all")
			}
			filter.types.oneOrThrowIfMany()?.let { type ->
				url.addQueryParameter("tipe", when (type) {
					ContentType.MANGA -> "manga"
					ContentType.MANHWA -> "manhwa"
					ContentType.MANHUA -> "manhua"
					else -> throw UnsupportedOperationException("Unsupported content type")
				})
			}
			filter.states.oneOrThrowIfMany()?.let { state ->
				url.addQueryParameter("status", when (state) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "completed"
					MangaState.PAUSED -> "hiatus"
					else -> throw UnsupportedOperationException("Unsupported manga state")
				})
			}
		}
		val data = requestJson(url.build())
		data.optJSONObject("filters")?.let { filters ->
			val options = readOptions(filters).also { optionsCache = it }
			val keys = options.availableTags.mapTo(HashSet()) { it.key }
			require(filter.tags.all { it.key in keys }) { "A selected Komiku genre is no longer available" }
		}
		val items = data.getJSONArray("items")
		return List(items.length()) { index -> parseManga(items.getJSONObject(index)) }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = titleSlug(manga.url.toAbsoluteUrl(domain).toHttpUrl())
			?: throw IllegalArgumentException("Invalid Komiku manga link")
		val item = api("comics/$slug").getJSONObject("comic")
		require(item.getString("slug") == slug) { "Komiku returned a different manga" }
		val data = api("comics/$slug/chapters")
		require(data.isNull("redirect")) { "Komiku manga moved to a different address" }
		val rows = data.getJSONArray("chapters")
		require(rows.length() == data.getInt("total")) { "Incomplete Komiku chapter list" }
		val sorted = List(rows.length()) { rows.getJSONObject(it) }.sortedBy { it.getDouble("number") }
		val chapters = sorted.mapIndexed { index, chapter ->
			val chapterSlug = chapter.getString("slug")
			require(CHAPTER_SLUG.matches(chapterSlug)) { "Invalid Komiku chapter address" }
			// The previous WordPress parser hashed these slash-terminated paths, not the database IDs.
			val path = "/$slug-$chapterSlug/"
			MangaChapter(
				id = generateUid(path),
				title = "Chapter ${chapter.get("number")}",
				number = index + 1f,
				volume = 0,
				url = path,
				scanlator = null,
				uploadDate = runCatching { Instant.parse(chapter.optString("published_at")).toEpochMilli() }.getOrDefault(0),
				branch = null,
				source = source,
			)
		}
		val details = parseManga(item)
		return manga.copy(
			title = details.title,
			altTitles = details.altTitles,
			description = details.description ?: manga.description,
			state = details.state ?: manga.state,
			contentRating = details.contentRating ?: manga.contentRating,
			tags = details.tags,
			chapters = chapters,
			coverUrl = details.coverUrl ?: manga.coverUrl,
			rating = details.rating,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val docs = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		val images = docs.select("[data-reader] [data-page] img, #Baca_Komik img")
		require(images.isNotEmpty()) { "Komiku reader images are unavailable" }
		return images.map { image ->
			val url = image.requireSrc().toRelativeUrl(domain)
			MangaPage(id = generateUid(url), url = url, preview = null, source = source)
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val slug = titleSlug(link) ?: return null
		val path = mangaPath(slug)
		return resolver.resolveManga(this, path, generateUid(path))
	}

	private fun parseManga(item: JSONObject): Manga {
		val slug = item.getString("slug")
		require(MANGA_SLUG.matches(slug)) { "Invalid Komiku manga address" }
		val path = mangaPath(slug)
		val alternate = item.optJSONArray("alt_titles")
		val cover = item.optJSONObject("thumbnail")?.optJSONObject("variants")?.let { variants ->
			variants.keys().asSequence().maxByOrNull { it.removePrefix("w").toIntOrNull() ?: 0 }
				?.let(variants::getString)
		}
		val rating = item.optJSONObject("stats")?.optDouble("rating_avg", Double.NaN)
			?.takeIf { it.isFinite() }?.div(5)?.toFloat() ?: RATING_UNKNOWN
		return Manga(
			id = generateUid(path), url = path, title = item.getString("title"),
			publicUrl = "https://$domain/manga/$slug",
			altTitles = if (alternate == null) emptySet() else (0 until alternate.length()).mapTo(LinkedHashSet()) {
				alternate.getString(it)
			},
			rating = rating,
			contentRating = when (item.optInt("age_rating", -1)) {
				0, 13 -> ContentRating.SAFE
				16 -> ContentRating.SUGGESTIVE
				18 -> ContentRating.ADULT
				else -> null
			},
			coverUrl = cover, tags = tags(item, "genres"),
			state = when (item.optJSONObject("status")?.optString("slug")) {
				"ongoing" -> MangaState.ONGOING
				"completed" -> MangaState.FINISHED
				"hiatus" -> MangaState.PAUSED
				else -> null
			},
			authors = emptySet(), source = source,
			description = item.optString("synopsis").takeUnless { it.isBlank() || it == "null" }
				?: item.optString("summary").takeUnless { it.isBlank() || it == "null" },
		)
	}

	private fun readOptions(data: JSONObject): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = tags(data, "genres"),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
		availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
	)

	private fun tags(data: JSONObject, field: String): Set<MangaTag> {
		val rows = data.optJSONArray(field) ?: return emptySet()
		return (0 until rows.length()).mapTo(LinkedHashSet()) { index ->
			val tag = rows.getJSONObject(index)
			MangaTag(key = tag.getString("slug"), title = tag.getString("name"), source = source)
		}
	}

	private fun titleSlug(url: HttpUrl): String? {
		if (url.host !in setOf("komiku.org", "komiku.to", "https://$domain".toHttpUrl().host)) return null
		val segments = url.pathSegments.filter { it.isNotEmpty() }
		return segments.takeIf { it.size == 2 && it[0] == "manga" }?.get(1)?.takeIf(MANGA_SLUG::matches)
	}

	private fun mangaPath(slug: String) = "/manga/$slug/"
	private fun apiUrl(path: String) = "https://$domain/api/$path".toHttpUrl()
	private suspend fun api(path: String) = requestJson(apiUrl(path))
	private suspend fun requestJson(url: HttpUrl) = webClient.httpGet(url, API_HEADERS).parseJson()

	private companion object {
		val API_HEADERS = Headers.headersOf("Accept", "application/json")
		val MANGA_SLUG = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
		val CHAPTER_SLUG = Regex("chapter-[0-9]+(?:\\.[0-9]{1,2})?")
	}
}
