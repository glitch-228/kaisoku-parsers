package org.koitharu.kotatsu.parsers.site.ru

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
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
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import org.koitharu.kotatsu.parsers.util.json.mapJSONToSet
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseSafe
import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("ASTRAMANGA", "AstraManga", "ru", ContentType.MANGA)
internal class AstraManga(
	context: MangaLoaderContext,
) : PagedMangaParser(context, MangaParserSource.ASTRAMANGA, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("astramanga.org")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Accept", "application/json")
		.add("Origin", SITE_URL)
		.add("Referer", "$SITE_URL/")
		.build()

	override fun intercept(chain: Interceptor.Chain): Response {
		return chain.proceed(
			chain.request().newBuilder()
				.header("Referer", "$SITE_URL/")
				.header("Origin", SITE_URL)
				.build(),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = "$API_URL/search".toHttpUrl().newBuilder()
			.addQueryParameter("page", page.toString())
			.addQueryParameter("size", PAGE_SIZE.toString())
			.apply {
				filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let {
					addQueryParameter("q", it)
				}
				addQueryParameter("sort", order.toApiSort())
				filter.states.mapNotNull { it.toApiStatus() }.forEach {
					addQueryParameter("status", it)
				}
				fun addFilters(values: Set<MangaTag>, prefix: String) {
					val (tags, genres) = values.partition { it.key.startsWith("tag:") }
					if (genres.isNotEmpty()) addQueryParameter(prefix + "genres", genres.joinToString(",") {
						LEGACY_GENRES[it.key] ?: it.key
					})
					if (tags.isNotEmpty()) addQueryParameter(prefix + "tags", tags.joinToString(",") {
						it.key.removePrefix("tag:")
					})
				}
				addFilters(filter.tags, "")
				addFilters(filter.tagsExclude, "exclude_")
			}
			.build()
		return webClient.httpGet(url, getRequestHeaders())
			.parseJson()
			.optJSONObject("data")
			?.optJSONArray("titles")
			?.mapJSON { it.toManga() }
			.orEmpty()
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: return manga
		val title = webClient.httpGet("$API_URL/titles/$slug", getRequestHeaders())
			.parseJson()
			.optJSONObject("data")
			?: return manga
		val id = title.optInt("id", 0).takeIf { it > 0 } ?: return manga
		val coverUrl = title.getCoverUrl() ?: manga.coverUrl
		val branch = webClient.httpGet("$API_URL/titles/$id/branches", getRequestHeaders())
			.parseJson()
			.optJSONObject("data")
			?.optJSONArray("branches")
			?.firstMainBranch()
			?: return manga.copy(
				title = title.getStringOrNull("name") ?: manga.title,
				coverUrl = coverUrl,
				description = title.getStringOrNull("description"),
				state = title.getStringOrNull("status").toMangaState(),
				tags = title.toTags(),
			)
		val size = branch.optInt("count_chapters").coerceIn(100, 10000)
		val chapters = webClient.httpGet("$API_URL/branches/${branch.optInt("id")}/chapters?size=$size", getRequestHeaders())
			.parseJson()
			.optJSONObject("data")
			?.optJSONArray("items")
			?.mapJSON { it.toChapter() }
			.orEmpty()
			.sortedBy { it.number }

		return manga.copy(
			title = title.getStringOrNull("name") ?: manga.title,
			coverUrl = coverUrl,
			description = title.getStringOrNull("description"),
			state = title.getStringOrNull("status").toMangaState(),
			chapters = chapters,
			tags = title.toTags(),
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		return webClient.httpGet(chapter.url, getRequestHeaders())
			.parseJson()
			.optJSONObject("data")
			?.optJSONArray("pages")
			?.mapJSON { page ->
				val imageUrl = page.getStringOrNull("image_url").orEmpty()
				MangaPage(
					id = generateUid(imageUrl),
					url = imageUrl,
					preview = null,
					source = source,
				)
			}
			.orEmpty()
			.filter { it.url.isNotEmpty() }
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = GENRES.mapTo(LinkedHashSet()) {
			MangaTag(it.first, it.second, source)
		},
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
		),
	)

	private fun JSONObject.toManga(): Manga {
		val slug = getStringOrNull("slug").orEmpty()
		val url = "/manga/$slug"
		return Manga(
			id = generateUid("$slug-${optInt("id", 0)}"),
			title = getStringOrNull("name") ?: slug,
			altTitles = emptySet(),
			url = url,
			publicUrl = "$SITE_URL$url",
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = getCoverUrl(),
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	private fun JSONObject.getCoverUrl(): String? {
		val cover = getStringOrNull("cover_image")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
		cover.toHttpUrlOrNull()?.let { return it.toString() }
		if (cover.startsWith("//")) return SITE_URL.toHttpUrl().resolve(cover)?.toString()
		val path = cover.trimStart('/').removePrefix("media/").takeIf { it.isNotEmpty() } ?: return null
		return SITE_URL.toHttpUrl().resolve("/media/$path")?.toString()
	}

	private fun JSONObject.toChapter(): MangaChapter {
		val chapterId = optLong("id", 0L)
		val number = optDouble("number", 0.0).toFloat()
		return MangaChapter(
			id = generateUid(chapterId.toString()),
			title = if (number > 0f) "Глава $number" else null,
			number = number,
			volume = 0,
			url = "$API_URL/chapters/$chapterId/pages",
			scanlator = null,
			uploadDate = parseDate(getStringOrNull("published_at")),
			branch = null,
			source = source,
		)
	}

	private fun JSONObject.toTags() =
		optJSONArray("genres").toTags("") + optJSONArray("tags").toTags("tag:")

	private fun JSONArray?.toTags(prefix: String): Set<MangaTag> {
		return this?.mapJSONToSet {
			MangaTag(
				title = it.getStringOrNull("name").orEmpty(),
				key = (it.getStringOrNull("id") ?: it.getStringOrNull("slug"))?.let { key -> prefix + key }.orEmpty(),
				source = source,
			)
		}.orEmpty().filterTo(LinkedHashSet()) { it.title.isNotEmpty() && it.key.isNotEmpty() }
	}

	private fun JSONArray.firstMainBranch(): JSONObject? {
		for (i in 0 until length()) {
			val branch = optJSONObject(i) ?: continue
			if (branch.optBoolean("is_main", false)) {
				return branch
			}
		}
		return if (length() > 0) optJSONObject(0) else null
	}

	private fun String?.toMangaState(): MangaState? = when (this?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		else -> null
	}

	private fun MangaState.toApiStatus(): String? = when (this) {
		MangaState.ONGOING -> "ongoing"
		MangaState.FINISHED -> "completed"
		else -> null
	}

	private fun SortOrder.toApiSort(): String = when (this) {
		SortOrder.POPULARITY -> "-popularity"
		SortOrder.UPDATED -> "-updated_at"
		SortOrder.NEWEST -> "-created_at"
		SortOrder.RATING -> "-rating"
		SortOrder.ALPHABETICAL -> "name"
		else -> "-popularity"
	}

	private fun parseDate(date: String?): Long {
		val value = date?.trim().orEmpty()
		if (value.isEmpty()) {
			return 0L
		}
		return runCatching {
			OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli()
		}.getOrDefault(DATE_FORMAT.parseSafe(value))
	}

	private companion object {
		private const val PAGE_SIZE = 30
		private const val API_URL = "https://api.astramanga.org/api/v1"
		private const val SITE_URL = "https://astramanga.org"

		private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
		private val LEGACY_GENRES = mapOf(
			"action" to "63", "adventure" to "42", "drama" to "18", "fantasy" to "61",
			"romance" to "46", "horror" to "58", "comedy" to "25", "isekai" to "20",
		)
		private val GENRES = listOf(
			"Аниме" to "1", "Антиутопия" to "2", "Апокалиптический" to "3", "Арт" to "4",
			"Безумие" to "5", "Боевик" to "6", "Боевые искусства" to "7", "Вестерн" to "8",
			"Военное" to "9", "Выживание" to "10", "Гарем" to "11", "Героическое фэнтези" to "12",
			"Гуро" to "13", "Гэг-юмор" to "14", "Детектив" to "15", "Детское" to "16",
			"Дзёсей" to "17", "Драма" to "18", "Завоевание мира" to "19", "Исекай" to "20",
			"Искусство" to "21", "Исторический" to "22", "Киберпанк" to "23", "Кодомо" to "24",
			"Комедия" to "25", "Космос" to "26", "Криминал / Преступники" to "27",
			"Кулинария" to "28", "Культивация" to "29", "Литрес" to "30",
			"Махо-сёдзё" to "31", "Меха" to "32", "Мистика" to "33", "Мифология" to "34",
			"Мурим" to "35", "Научная фантастика" to "36", "Обратный Гарем" to "37",
			"Омегаверс" to "38", "Пародия" to "39", "Повседневность" to "40",
			"Постапокалипсис" to "41", "Приключения" to "42", "Психология" to "43",
			"Регрессия" to "44", "Рисование" to "45", "Романтика" to "46",
			"Самурайский боевик" to "47", "Сверхъестественное" to "48", "Сёдзе" to "49",
			"Сёнен" to "50", "Спорт" to "51", "Средневековье" to "52", "Стимпанк" to "53",
			"Сэйнэн" to "54", "Сянься" to "55", "Трагедия" to "56", "Триллер" to "57",
			"Ужасы" to "58", "Фантастика" to "59", "Философия" to "60", "Фэнтези" to "61",
			"Школьная жизнь" to "62", "Экшен" to "63", "Элементы юмора" to "64",
			"Юмор" to "65", "Образовательная литература" to "131"
		)
	}
}
