package org.koitharu.kotatsu.parsers.site.all

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser

import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder

import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseJson

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.EnumSet
import java.util.Locale

private val KNOWN_LOCALES = listOf("en", "ja", "zh", "zh-tw", "ko")

private val PIXIV_ID = Regex("[0-9]{1,20}")

internal sealed class PixivTarget {
    data class User(val userId: String) : PixivTarget()
    data class Illustration(val illustId: String) : PixivTarget()
    data class Series(val seriesId: String) : PixivTarget()

    companion object {
        fun fromSearchQuery(query: String): PixivTarget? {
            val value = query.substringAfter(':', "")
            if (!PIXIV_ID.matches(value)) return null
            return when (query.substringBefore(':')) {
                "aid" -> Illustration(value)
                "sid" -> Series(value)
                "user" -> User(value)
                else -> null
            }
        }

        fun fromUri(uri: String): PixivTarget? {
            val url = uri.toHttpUrlOrNull() ?: return null
            if (url.host.removePrefix("www.") != "pixiv.net") return null
            val path = url.pathSegments
            val start = if (path.firstOrNull() in KNOWN_LOCALES) 1 else 0
            val id = path.getOrNull(start + 1)?.takeIf(PIXIV_ID::matches) ?: return null
            return when (path[start]) {
                "artworks" -> Illustration(id)
                "users" -> User(id)
                "user" -> if (path.getOrNull(start + 2) == "series") {
                    path.getOrNull(start + 3)?.takeIf(PIXIV_ID::matches)?.let(::Series)
                } else null
                else -> null
            }
        }
    }
}

internal fun pixivRating(work: JSONObject): ContentRating {
    // Both R-18 and R-18G are restricted. Missing data does not establish a safe rating.
    return if (work.optString("x_restrict") == "0") ContentRating.SAFE else ContentRating.ADULT
}

@MangaSourceParser("PIXIV_EN", "Pixiv (English)", "en")
internal class PixivEn(context: MangaLoaderContext) : PixivParser(context, MangaParserSource.PIXIV_EN)

@MangaSourceParser("PIXIV_JA", "Pixiv (Japanese)", "ja")
internal class PixivJa(context: MangaLoaderContext) : PixivParser(context, MangaParserSource.PIXIV_JA)

@MangaSourceParser("PIXIV_ZH", "Pixiv (Chinese)", "zh")
internal class PixivZh(context: MangaLoaderContext) : PixivParser(context, MangaParserSource.PIXIV_ZH)

@MangaSourceParser("PIXIV_KO", "Pixiv (Korean)", "ko")
internal class PixivKo(context: MangaLoaderContext) : PixivParser(context, MangaParserSource.PIXIV_KO)

internal abstract class PixivParser(
    context: MangaLoaderContext,
    source: MangaParserSource,
) : PagedMangaParser(context, source, 18) {

    override val configKeyDomain = ConfigKey.Domain("pixiv.net")

    private val baseUrl = "https://$domain"

    private val imageQualityKey = ConfigKey.PreferredImageServer(
        presetValues = mapOf(
            "thumb_mini" to "Thumb Mini",
            "small" to "Small",
            "regular" to "Regular",
            "original" to "Original",
        ),
        defaultValue = "original",
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(imageQualityKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = true,
        )

    @Volatile
    private var tagsCache: Set<MangaTag>? = null

    override suspend fun getFilterOptions(): MangaListFilterOptions =
        MangaListFilterOptions(availableTags = tagsCache ?: fetchPopularTags().also { tagsCache = it })

    // Pixiv has no fixed genre list; offer the current popular manga tags, named in the source's language
    private suspend fun fetchPopularTags(): Set<MangaTag> {
        val lang = source.locale.substringBefore('_')
        val body = apiGet("/ajax/top/manga?mode=all&lang=$lang").optJSONObject("body") ?: return emptySet()
        val tags = body.optJSONObject("page")?.optJSONArray("tags") ?: return emptySet()
        val translations = body.optJSONObject("tagTranslation")
        val named = (0 until tags.length()).mapNotNull { i ->
            val tag = tags.optJSONObject(i)?.optString("tag")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = translations?.optJSONObject(tag)?.optString(lang)?.takeIf { it.isNotBlank() } ?: tag
            tag to title.replaceFirstChar { it.titlecase(Locale.ROOT) }
        }.distinctBy { it.first }
        // different tags can share a translation; keep the original tag visible then
        val repeated = named.groupingBy { it.second }.eachCount().filterValues { it > 1 }.keys
        return named.mapTo(LinkedHashSet()) { (tag, title) ->
            MangaTag(title = if (title in repeated && title != tag) "$title ($tag)" else title, key = tag, source = source)
        }
    }

    private fun JSONObject.optUrl(key: String): String? =
        (opt(key) as? String)?.takeIf { it.startsWith("https://") }

    private suspend fun apiGet(path: String): JSONObject {
        val url = (baseUrl + path).toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid URL: $path")
        return webClient.httpGet(url.toString()).parseJson()
    }

    private suspend fun fetchRanking(page: Int): List<Manga> {
        val rankingJson = apiGet("/touch/ajax/ranking/illust?mode=daily&type=manga&page=$page")
        val rankingArray = rankingJson.optJSONObject("body")?.optJSONArray("ranking")
            ?: return emptyList()
        val illustIds = mutableListOf<String>()
        for (i in 0 until rankingArray.length()) {
            val entry = rankingArray.getJSONObject(i)
            entry.optString("illustId").takeIf { it.isNotEmpty() }?.let { illustIds.add(it) }
        }
        if (illustIds.isEmpty()) return emptyList()
        val detailsUrl = "/touch/ajax/illust/details/many?" +
                illustIds.joinToString("&") { "illust_ids[]=$it" }
        val detailsJson = apiGet(detailsUrl)
        val illustsArray = detailsJson.optJSONObject("body")?.optJSONArray("illust_details")
            ?: return emptyList()
        // chapters of one series all map to the series entry
        return (0 until illustsArray.length()).mapNotNull { i ->
            illustsArray.getJSONObject(i).toMangaIllust()
        }.distinctBy { it.id }
    }

    private suspend fun fetchLatest(page: Int): List<Manga> {
        val json = apiGet("/touch/ajax/latest?type=manga&p=$page")
        val illustsArray = json.optJSONObject("body")?.optJSONArray("illusts")
            ?: return emptyList()
        return (0 until illustsArray.length()).mapNotNull { i ->
            illustsArray.getJSONObject(i).toMangaIllust()
        }.distinctBy { it.id }
    }

    private suspend fun searchManga(query: String, page: Int, mode: String = "s_tc"): List<Manga> {
        val target = PixivTarget.fromUri(query) ?: PixivTarget.fromSearchQuery(query)
        when (target) {
            is PixivTarget.Illustration -> {
                val illust = getIllust(target.illustId)
                return listOfNotNull(illust?.toMangaIllust())
            }
            is PixivTarget.Series -> {
                val series = fetchSeries(target.seriesId)
                return listOfNotNull(series?.toMangaSeries())
            }
            is PixivTarget.User -> {
                val user = getUser(target.userId)
                return listOf(user.toMangaUser(target.userId))
            }
            else -> {}
        }

        val word = query.trim()
        val type = if (mode == "s_tag") "&type=manga" else ""
        val url = "/touch/ajax/search/illusts?word=${word.urlEncoded()}&s_mode=$mode$type&p=$page"
        val json = apiGet(url)
        val illustsArray = json.optJSONObject("body")?.optJSONArray("illusts")
            ?: return emptyList()
        val results = mutableListOf<JSONObject>()
        for (i in 0 until illustsArray.length()) {
            val obj = illustsArray.getJSONObject(i)
            if (obj.optInt("is_ad_container") == 1) continue
            if (obj.optString("type") == "2") continue
            results.add(obj)
        }
        return results.mapNotNull { it.toMangaIllust() }.distinctBy { it.id }
    }

    private fun String.urlEncoded(): String = java.net.URLEncoder.encode(this, "UTF-8")

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim() ?: ""
        if (query.isNotBlank()) {
            return searchManga(query, page)
        }
        // tag search: words separated by spaces must all match
        if (filter.tags.isNotEmpty()) {
            return searchManga(filter.tags.joinToString(" ") { it.key }, page, mode = "s_tag")
        }
        return when (order) {
            SortOrder.POPULARITY -> fetchRanking(page)
            SortOrder.NEWEST -> fetchLatest(page)
            else -> fetchLatest(page)
        }
    }

    override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
        val target = PixivTarget.fromUri(baseUrl + manga.url) ?: return@coroutineScope manga

        // A series can span many API pages. Share that one fetch between metadata and chapters.
        val entries = async { fetchEntries(target) }
        val series = if (target is PixivTarget.Series) fetchSeries(target.seriesId) else null
        val works = entries.await()
        val details = fetchMangaDetails(target, manga, works, series)
        val restricted = works.isEmpty() || works.any { pixivRating(it) == ContentRating.ADULT }
        details.copy(
            chapters = buildChapters(works),
            contentRating = if (restricted || target is PixivTarget.User) ContentRating.ADULT else ContentRating.SAFE,
        )
    }

    private suspend fun fetchMangaDetails(
        target: PixivTarget, manga: Manga, illusts: List<JSONObject>, series: JSONObject?,
    ): Manga {
        return when (target) {
            is PixivTarget.User -> {
                val user = getUser(target.userId)
                manga.copy(
                    title = user.optString("name", manga.title),
                    authors = setOf(user.optString("name")),
                    description = user.optString("comment", manga.description ?: ""),
                    coverUrl = user.optString("imageBig", manga.coverUrl),
                )
            }
            is PixivTarget.Series -> {
                if (series == null) return manga
                val first = illusts.firstOrNull()
                // coverImage is false when the series has none
                val cover = series.optUrl("coverImage")
                    ?: first?.optUrl("url")
                    ?: manga.coverUrl
                val tags = illusts.flatMap { obj ->
                    val arr = obj.optJSONArray("tags") ?: return@flatMap emptyList()
                    (0 until arr.length()).map { arr.getString(it) }
                }.distinct().map { MangaTag(it, it, source) }.toSet()
                manga.copy(
                    title = series.optString("title", manga.title),
                    authors = setOfNotNull(first?.optJSONObject("author_details")?.optString("user_name")),
                    description = series.optString("caption", manga.description ?: ""),
                    coverUrl = cover,
                    tags = tags,
                )
            }
            is PixivTarget.Illustration -> {
                val illust = illusts.firstOrNull() ?: return manga
                val tags = (0 until (illust.optJSONArray("tags")?.length() ?: 0))
                    .map { illust.getJSONArray("tags").getString(it) }
                    .map { MangaTag(it, it, source) }.toSet()
                manga.copy(
                    title = illust.optString("title", manga.title),
                    authors = setOfNotNull(illust.optJSONObject("author_details")?.optString("user_name")),
                    description = illust.optString("comment", manga.description ?: ""),
                    coverUrl = illust.optString("url", manga.coverUrl),
                    tags = tags,
                )
            }
        }
    }

    private suspend fun fetchEntries(target: PixivTarget): List<JSONObject> {
        return when (target) {
            is PixivTarget.User -> {
                val json = apiGet("/touch/ajax/user/illusts?id=${target.userId}&p=1")
                val arr = json.optJSONObject("body")?.optJSONArray("illusts") ?: return emptyList()
                (0 until arr.length()).map { arr.getJSONObject(it) }
            }
            is PixivTarget.Series -> getSeriesIllusts(target.seriesId) ?: emptyList()
            is PixivTarget.Illustration -> listOfNotNull(getIllust(target.illustId))
        }
    }

    private fun buildChapters(illusts: List<JSONObject>): List<MangaChapter> {
        return illusts.mapIndexedNotNull { i, obj ->
            val id = obj.optString("id").takeIf(PIXIV_ID::matches) ?: return@mapIndexedNotNull null
            MangaChapter(
                id = generateUid(id),
                title = obj.optString("title", "(null)"),
                number = (illusts.size - i).toFloat(),
                volume = 0,
                url = "/artworks/$id",
                scanlator = null,
                uploadDate = obj.optLongOrNull("upload_timestamp")?.let { it * 1000 } ?: 0,
                branch = null,
                source = source,
            )
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val illustId = chapter.url.substringAfterLast('/').takeIf(PIXIV_ID::matches) ?: return emptyList()
        val json = apiGet("/ajax/illust/$illustId/pages")
        val pagesArray = json.optJSONArray("body") ?: return emptyList()
        val quality = config[imageQualityKey] ?: "original"
        return (0 until pagesArray.length()).mapNotNull { i ->
            val pageObj = pagesArray.getJSONObject(i)
            val urls = pageObj.optJSONObject("urls") ?: JSONObject()
            val imageUrl = getImageUrl(urls, quality) ?: return@mapNotNull null
            MangaPage(
                id = generateUid("${chapter.id}-$i"),
                url = imageUrl,
                preview = null,
                source = source,
            )
        }
    }

    private fun getImageUrl(urls: JSONObject, quality: String): String? =
        urls.optUrl(quality) ?: urls.optUrl("original") ?: urls.optUrl("regular")
            ?: urls.optUrl("small") ?: urls.optUrl("thumb_mini")

    override suspend fun getPageUrl(page: MangaPage): String = page.url

    private suspend fun getIllust(illustId: String): JSONObject? {
        val json = apiGet("/touch/ajax/illust/details?illust_id=$illustId")
        return json.optJSONObject("body")?.optJSONObject("illust_details")
    }

    private suspend fun getUser(userId: String): JSONObject {
        val json = apiGet("/ajax/user/$userId?full=1")
        return json.optJSONObject("body") ?: json
    }

    private suspend fun getSeriesIllusts(seriesId: String): List<JSONObject>? {
        val result = mutableListOf<JSONObject>()
        val seen = HashSet<String>()
        var lastOrder = 0
        for (batch in 0 until 50) {
            val json = apiGet("/touch/ajax/illust/series_content/$seriesId?last_order=$lastOrder")
            val arr = json.optJSONObject("body")?.optJSONArray("series_contents") ?: break
            if (arr.length() == 0) break
            // with deleted chapters in a series, a later batch repeats ones already read
            var added = 0
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (seen.add(obj.optString("id"))) {
                    result.add(obj)
                    added++
                }
            }
            if (added == 0) break
            lastOrder += arr.length()
        }
        return result.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchSeries(seriesId: String): JSONObject? {
        val json = apiGet("/touch/ajax/illust/series/$seriesId")
        return json.optJSONObject("body")?.optJSONObject("series")
    }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        try { optLong(key) } catch (_: Exception) { null }

    private fun JSONObject.toMangaIllust(): Manga? {
        val id = optString("id").takeIf(PIXIV_ID::matches) ?: return null
        val series = optJSONObject("series")
        val url = if (series != null) {
            val userId = series.optString("userId", optJSONObject("author_details")?.optString("user_id") ?: "")
            val seriesId = series.optString("id").takeIf(PIXIV_ID::matches) ?: return null
            if (!PIXIV_ID.matches(userId)) return null
            "/user/$userId/series/$seriesId"
        } else {
            "/artworks/$id"
        }
        val tags = optJSONArray("tags")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }.map { MangaTag(it, it, source) }.toSet()
        } ?: emptySet()
        val authors = setOfNotNull(optJSONObject("author_details")?.optString("user_name"))
        return Manga(
            id = generateUid(url),
            // a series entry is named after the series, not the chapter it was found through
            title = series?.optString("title")?.takeIf { it.isNotBlank() } ?: optString("title", "(null)"),
            altTitles = emptySet(),
            url = url,
            publicUrl = baseUrl + url,
            rating = RATING_UNKNOWN,
            contentRating = pixivRating(this),
            coverUrl = optString("url", ""),
            tags = tags,
            state = null,
            authors = authors,
            largeCoverUrl = null,
            description = optString("comment"),
            source = source,
        )
    }

    private fun JSONObject.toMangaSeries(): Manga? {
        val id = optString("id").takeIf(PIXIV_ID::matches) ?: return null
        val userId = optString("userId").takeIf(PIXIV_ID::matches) ?: return null
        val url = "/user/$userId/series/$id"
        return Manga(
            id = generateUid(url),
            title = optString("title", "(null)"),
            altTitles = emptySet(),
            url = url,
            publicUrl = baseUrl + url,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = optUrl("coverImage").orEmpty(),
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            largeCoverUrl = null,
            description = optString("caption"),
            source = source,
        )
    }

    private fun JSONObject.toMangaUser(userId: String): Manga {
        val url = "/users/$userId"
        return Manga(
            id = generateUid(url),
            title = optString("name", "(null)"),
            altTitles = emptySet(),
            url = url,
            publicUrl = baseUrl + url,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = optString("imageBig", ""),
            tags = emptySet(),
            state = null,
            authors = setOf(optString("name")),
            largeCoverUrl = null,
            description = optString("comment"),
            source = source,
        )
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> = emptyList()
}
