@file:OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)

package org.koitharu.kotatsu.parsers.modules.impl.novel

import okhttp3.HttpUrl
import org.koitharu.kotatsu.parsers.util.longHashCode
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.attrAsAbsoluteUrlOrNull
import org.koitharu.kotatsu.parsers.util.attrAsRelativeUrl
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.selectFirstOrThrow
import org.koitharu.kotatsu.parsers.util.src
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import java.util.EnumSet
import java.util.Locale

/** Adapted from released Redo d036a84e90 using the existing V2 text-source contract. */
internal class NovelPingRepository(host: org.koitharu.kotatsu.parsers.modules.api.HostServicesV2) :
    BaseNovelClientV2(host, NativeNovelSource.NOVELPING) {
    private val pageSize = 20
    private val sourceLocale = Locale.ENGLISH
    private fun generateUid(value: String) = (source.name + "_" + value).longHashCode()

	override val sortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.RATING,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
	)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val doc = fetchDocument("https://$domain/")
		val tags = doc.select("a[href*=/novelping-genres/]").mapNotNullTo(linkedSetOf()) { a ->
			val href = a.attr("href").trim()
			val slug = href.substringAfter("/novelping-genres/").substringBefore('?').trim('/')
				.nullIfEmpty() ?: return@mapNotNullTo null
			val title = a.text().trim().nullIfEmpty()?.toTitleCase(sourceLocale) ?: return@mapNotNullTo null
			MangaTag(title = title, key = slug, source = source)
		}
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(
				MangaState.ONGOING,
				MangaState.FINISHED,
			),
		)
	}

	override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val page = offset.coerceAtLeast(0) / 20 + 1
		val urlBuilder = if (!filter.query.isNullOrBlank()) {
			"https://$domain/search".toHttpUrl().newBuilder()
				.addQueryParameter("keyword", filter.query.trim())
				.apply {
					if (page > 1) {
						addQueryParameter("page", page.toString())
					}
				}
		} else {
			val tag = filter.tags.oneOrThrowIfMany()
			val state = filter.states.oneOrThrowIfMany()
			val basePath = if (tag != null) {
				"/novelping-genres/${tag.key}"
			} else {
				"/sort/popular"
			}
			val stateSuffix = when (state) {
				MangaState.ONGOING -> "/ongoing"
				MangaState.FINISHED -> "/completed"
				else -> ""
			}
			"https://$domain$basePath$stateSuffix".toHttpUrl().newBuilder().apply {
				val sortParam = when (order) {
					SortOrder.UPDATED -> "LASTEST"
					SortOrder.NEWEST -> "NEW"
					SortOrder.RATING -> "RATING"
					SortOrder.POPULARITY -> "ALL_TIME"
					else -> null
				}
				if (sortParam != null) {
					addQueryParameter("sort", sortParam)
				}
				if (page > 1) {
					addQueryParameter("page", page.toString())
				}
			}
		}

		val doc = fetchDocument(urlBuilder.build().toString())
		return parseNovelList(doc)
	}

	private fun parseNovelList(doc: Document): List<Manga> {
		val rows = doc.select("div.list-novel div.row")
		val seen = HashSet<String>(rows.size)
		return rows.mapNotNull { row ->
			val link = row.selectFirst("h3.novel-title a[href]") ?: return@mapNotNull null
			val relUrl = link.attrAsRelativeUrl("href")
			if (!seen.add(relUrl)) {
				return@mapNotNull null
			}
			val title = link.attr("title").nullIfEmpty() ?: link.text().trim().nullIfEmpty() ?: return@mapNotNull null
			val cover = row.selectFirst("img.cover")?.src()
				?: row.selectFirst("img")?.src()
			val author = row.selectFirst("span.author")?.text()?.trim()?.nullIfEmpty()
			val isCompleted = row.selectFirst("span.label-full") != null
			Manga(
				id = generateUid(relUrl),
				title = title,
				altTitles = emptySet(),
				url = relUrl,
				publicUrl = relUrl.toAbsoluteUrl(domain),
				rating = RATING_UNKNOWN,
				contentRating = null,
				coverUrl = cover,
				tags = emptySet(),
				state = if (isCompleted) MangaState.FINISHED else null,
				authors = setOfNotNull(author),
				source = source,
			)
		}
	}

	override suspend fun getDetailsImpl(manga: Manga): Manga {
		val doc = fetchDocument(manga.url.toAbsoluteUrl(domain))
		val title = doc.selectFirst("h3.title")?.textOrNull() ?: manga.title
		val cover = doc.selectFirst("div.books div.book img")?.src()
			?: doc.selectFirst("div.book img")?.src()
			?: manga.coverUrl
		val rating = doc.selectFirst("input#rateVal")?.attr("value")?.toFloatOrNull()
			?.takeIf { it > 0f }
			?.div(10f)
			?: doc.selectFirst("[itemprop=ratingValue]")?.text()?.toFloatOrNull()?.takeIf { it > 0f }?.div(10f)
			?: manga.rating

		val description = doc.selectFirst("div#novel-description-content, div.desc-text")
			?.select("p")
			?.mapNotNull { it.text().trim().nullIfEmpty() }
			?.joinToString("\n\n")
			?.nullIfEmpty()
			?: doc.selectFirst("div#novel-description-content, div.desc-text")?.textOrNull()

		var state: MangaState? = manga.state
		val authors = LinkedHashSet<String>()
		val altTitles = LinkedHashSet<String>()
		val tags = LinkedHashSet<MangaTag>()
		var isAdult = false

		for (li in doc.select("ul.info-meta > li")) {
			val label = li.selectFirst("h3")?.text()?.trim()?.lowercase(Locale.ROOT).orEmpty()
			when {
				label.startsWith("alternative") -> {
					val raw = li.ownText().ifBlank {
						li.text().removePrefix(li.selectFirst("h3")?.text().orEmpty())
					}
					raw.split(',', ';').mapNotNullTo(altTitles) { part ->
						part.trim().nullIfEmpty()?.takeUnless { it.equals(title, ignoreCase = true) }
					}
				}
				label.startsWith("author") -> {
					li.select("a").mapNotNullTo(authors) { it.text().trim().nullIfEmpty() }
				}
				label.startsWith("genre") -> {
					for (a in li.select("a[href*=/novelping-genres/]")) {
						val slug = a.attr("href").substringAfter("/novelping-genres/")
							.substringBefore('?').trim('/').nullIfEmpty() ?: continue
						val name = a.text().trim().nullIfEmpty()?.toTitleCase(sourceLocale) ?: continue
						if (slug == "adult" || slug == "smut" || slug == "mature") {
							isAdult = true
						}
						tags.add(MangaTag(title = name, key = slug, source = source))
					}
				}
				label.startsWith("status") -> {
					val statusText = li.selectFirst("a")?.textOrNull()
						?: li.text().removePrefix(li.selectFirst("h3")?.text().orEmpty()).trim()
					state = when (statusText.lowercase(Locale.ROOT)) {
						"ongoing" -> MangaState.ONGOING
						"completed", "complete", "finished" -> MangaState.FINISHED
						"hiatus", "on hiatus" -> MangaState.PAUSED
						else -> state
					}
				}
			}
		}

		val novelId = doc.selectFirst("div#rating[data-novel-id]")?.attr("data-novel-id")?.nullIfEmpty()
			?: doc.selectFirst("[data-novel-id]")?.attr("data-novel-id")?.nullIfEmpty()
			?: manga.url.substringBefore('?').trimEnd('/').substringAfterLast('/')

		val chapters = fetchChapters(novelId, doc)

		return manga.copy(
			title = title,
			altTitles = altTitles,
			rating = rating,
			contentRating = if (isAdult) ContentRating.ADULT else ContentRating.SAFE,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = tags,
			state = state,
			authors = authors.ifEmpty { manga.authors },
			description = description,
			chapters = chapters,
		)
	}

	private suspend fun fetchChapters(novelId: String, detailsDoc: Document): List<MangaChapter> {
		val ajaxUrl = "https://$domain/ajax/chapter-archive".toHttpUrl().newBuilder()
			.addQueryParameter("novelId", novelId)
			.build()
		val chapterDoc = runCatchingCancellable {
			fetchDocument(ajaxUrl.toString())
		}.getOrElse { detailsDoc }

		val links = chapterDoc.select("li[data-chapter-item] a[href], ul.list-chapter li a[href]")
			.ifEmpty { detailsDoc.select("li[data-chapter-item] a[href], ul.list-chapter li a[href]") }

		val seen = HashSet<String>(links.size)
		require(links.size <= MAX_NOVEL_CHAPTERS) { "Too many chapters" }
		val uniqueLinks = links.filter { seen.add(it.attrAsRelativeUrl("href")) }

		return uniqueLinks.mapChapters { index, a ->
			val relUrl = a.attrAsRelativeUrl("href")
			val title = a.selectFirst("span.chapter-title, span.nchr-text")?.textOrNull()
				?: a.attr("title").nullIfEmpty()
				?: a.textOrNull()
			MangaChapter(
				id = generateUid(relUrl),
				title = title,
				number = (index + 1).toFloat(),
				volume = 0,
				url = relUrl,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			)
		}
	}

    override suspend fun getPagesImpl(chapter: MangaChapter): List<MangaPage> = listOf(
        MangaPage(chapter.id, getChapterHtml(chapter), null, source),
    )

	override suspend fun getChapterHtml(chapter: MangaChapter): String {
		val url = chapter.url.toAbsoluteUrl(domain)
		val doc = fetchDocument(url)
		val body = doc.selectFirstOrThrow("div#chr-content, div.chr-c").clone()
		body.select("div.ads, div.ads-holder, div.adsbygoogle, div.unlock-buttons, div.chapter-report").remove()
		return body.toModuleChapterHtml(url)
	}

	override suspend fun resolveLink(link: HttpUrl): Manga? {
		if (link.host != domain || link.pathSegments.firstOrNull() != "book") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		val relUrl = "/book/$slug"
		val doc = fetchDocument(relUrl.toAbsoluteUrl(domain))
		val title = doc.selectFirst("h3.title")?.textOrNull() ?: return null
		val cover = doc.selectFirst("div.books div.book img")?.src()
			?: doc.selectFirst("div.book img")?.src()
		return Manga(
			id = generateUid(relUrl),
			title = title,
			altTitles = emptySet(),
			url = relUrl,
			publicUrl = relUrl.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}
}
