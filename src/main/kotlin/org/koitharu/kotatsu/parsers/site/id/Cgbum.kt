package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.ensureActive
import okhttp3.Headers
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.security.MessageDigest
import java.security.SecureRandom
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*

/** HTML contract adapted from UMA's CGBUM adapter, with source-owned filter values. */
@MangaSourceParser("CGBUM", "CGBUM", "id")
internal class Cgbum(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.CGBUM, pageSize = 24) {

    private val sid by lazy { ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) } }
    @Volatile private var grant = ""

	override val configKeyDomain = ConfigKey.Domain("cgbum.com")
	override val availableSortOrders = setOf(SortOrder.UPDATED, SortOrder.ADDED, SortOrder.ADDED_ASC, SortOrder.POPULARITY)
	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isMultipleTagsSupported = true,
	)

	override fun getRequestHeaders() = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/").build()

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val doc = webClient.httpGet("https://$domain/daftar-komik").parseHtml()
		return MangaListFilterOptions(
			availableTags = doc.select("input[name=\"genres[]\"]").mapNotNullToSet { input ->
				val value = input.attr("value").takeIf(String::isNotBlank) ?: return@mapNotNullToSet null
				MangaTag(key = value, title = value, source = source)
			},
			availableStates = setOf(MangaState.ONGOING, MangaState.FINISHED),
			availableContentTypes = setOf(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA, ContentType.HENTAI),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.takeIf(String::isNotBlank)
		val url = "https://$domain/${if (query == null) "daftar-komik" else "cari"}".toHttpUrl().newBuilder()
			.addQueryParameter("page", page.toString())
		if (query != null) {
			url.addQueryParameter("q", query)
		} else {
			url.addQueryParameter("sort", when (order) {
				SortOrder.ADDED -> "newest"
				SortOrder.ADDED_ASC -> "oldest"
				SortOrder.POPULARITY -> "views"
				else -> "latest"
			})
			filter.types.oneOrThrowIfMany()?.let { type ->
				url.addQueryParameter("type", when (type) {
					ContentType.MANGA -> "manga"
					ContentType.MANHWA -> "manhwa"
					ContentType.MANHUA -> "manhua"
					ContentType.HENTAI -> "pornhwa"
					else -> return@let
				})
			}
			filter.states.oneOrThrowIfMany()?.let { state ->
				url.addQueryParameter("status", when (state) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "tamat"
					else -> return@let
				})
			}
			filter.tags.forEach { url.addQueryParameter("genres[]", it.key) }
		}
		return webClient.httpGet(url.build()).parseHtml().select("article.comic-card").mapNotNull(::parseCard)
	}

	private fun parseCard(card: Element): Manga? {
		val link = card.selectFirst("a.comic-card-cover") ?: return null
		val href = link.attrAsRelativeUrl("href")
		val title = card.selectFirst(".comic-card-title a")?.textOrNull() ?: return null
		val adult = card.selectFirst(".badge-pornhwa") != null
		return Manga(
			id = generateUid(href), url = href, publicUrl = href.toAbsoluteUrl(domain), title = title,
			altTitles = emptySet(), coverUrl = card.selectFirst("img")?.src()?.toAbsoluteUrl(domain),
			authors = emptySet(), tags = emptySet(), rating = RATING_UNKNOWN,
			state = parseState(card.selectFirst(".badge-status")?.text()), source = source,
			contentRating = if (adult) ContentRating.ADULT else null,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val tags = doc.select(".comic-genres .genre-pill").mapNotNullToSet { tag ->
			val name = tag.textOrNull() ?: return@mapNotNullToSet null
			MangaTag(key = name, title = name, source = source)
		}
		val author = doc.select(".meta-row").firstOrNull {
			it.selectFirst(".meta-label")?.text()?.trimEnd(':')?.equals("Author", true) == true
		}?.selectFirst(".meta-value")?.textOrNull()?.takeUnless { it == "-" }
		val adult = doc.selectFirst(".badge-pornhwa") != null ||
			tags.any { it.title.lowercase() in setOf("adult", "hentai", "pornhwa", "18+") }
		return manga.copy(
			title = doc.selectFirst("h1")?.textOrNull() ?: manga.title,
			coverUrl = doc.selectFirst(".comic-cover img")?.src()?.toAbsoluteUrl(domain) ?: manga.coverUrl,
			description = doc.selectFirst(".comic-synopsis .synopsis-content")?.html(),
			tags = tags.ifEmpty { manga.tags }, authors = setOfNotNull(author).ifEmpty { manga.authors },
			state = parseState(doc.selectFirst(".badge-status")?.text()) ?: manga.state,
			contentRating = if (adult) ContentRating.ADULT else manga.contentRating,
			chapters = doc.select(".chapter-grid a.ch-grid-item").distinctBy { it.attr("href") }.map { a ->
				val href = a.attrAsRelativeUrl("href")
				val label = a.text()
				MangaChapter(
					id = generateUid(href), url = href, title = label, number = label.extractChapterNumber(),
					volume = 0, uploadDate = 0, source = source, scanlator = null, branch = null,
				)
			}.sortedBy { it.number },
		)
	}

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(chapterUrl).parseHtml()

        val staticImages = doc.select(".page-container").mapNotNull { element ->
            (element.attrOrNull("data-url") ?: element.selectFirst("img")?.src())
                ?.takeIf { it.isNotBlank() }?.toAbsoluteUrl(domain)
        }.filter { it.startsWith("https://") || it.startsWith("http://") }.distinct()
        if (staticImages.isNotEmpty()) return staticImages.map { MangaPage(generateUid(it), it, null, source) }
        val readerAccess = extractReaderAccess(doc)
            ?: throw ParseException("Reader access not found", chapterUrl)

        val endpoint = resolveUrl(readerAccess.endpoint)

        val headers = getRequestHeaders().newBuilder()
            .set("Origin", "https://$domain")
            .set("Referer", chapterUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Accept", "application/json, text/plain, */*")
            .set("Content-Type", "application/json; charset=utf-8")
            .set("X-Reader-Access", "1")
            .set("Sec-Fetch-Site", "same-origin")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Dest", "empty")
            .build()

        suspend fun access(token: String, ticket: String? = null, nonce: String? = null) =
            postReaderAccess(endpoint, headers, sid, readerAccess.page, token, ticket, nonce)

        var response = access(grant)
        response.challenge?.let { challenge ->
            response = access(
                token = "",
                ticket = challenge.ticket,
                nonce = solveChallenge(challenge.seed, challenge.difficulty),
            )
        }
        response.grant?.let { grant = it.token }

        val images = resolveReaderImages(response, readerAccess.page, chapterUrl)

        return images.map { url ->
            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }

    private fun resolveReaderImages(
        response: ReaderAccessResponse,
        ticket: String,
        chapterUrl: String,
    ): List<String> {
        require(response.images == null || response.images.size <= 5_000) { "Too many reader pages" }
        val urls = when {
            response.resources != null -> decodeResourceImages(response.resources, ticket)
            response.images != null && response.layout != null ->
                filterLayoutImages(response.images, response.layout)
            else -> response.images
        }
        if (urls.isNullOrEmpty() || urls.any { !HTTP_URL_REGEX.containsMatchIn(it) }) {
            throw ParseException("Failed to load images, please try again", chapterUrl)
        }
        return urls
    }

    private fun decodeResourceImages(value: String, ticket: String): List<String>? = runCatching {
        if (value.length > 4 * 1024 * 1024 || ticket.length > 16_384) return null
        if (!value.startsWith("2.") || !TICKET_SIGNATURE_REGEX.containsMatchIn(ticket)) return null
        val signature = ticket.takeLast(64)
        val key = ByteArray(32) { k -> signature.substring(k * 2, k * 2 + 2).toInt(16).toByte() }
        val raw = value.substring(2).replace('-', '+').replace('_', '/')
        val padded = raw + "=".repeat((4 - raw.length % 4) % 4)
        val binary = context.decodeBase64(padded)
        val decoded = ByteArray(binary.size) { i -> (binary[i].toInt() xor key[i % 32].toInt()).toByte() }

        val packed = JSONArray(String(decoded, Charsets.ISO_8859_1))
        if (packed.length() != 3 || packed.opt(2) != signature) return null
        val prefixes = packed.optJSONArray(0) ?: return null
        val entries = packed.optJSONArray(1) ?: return null
        if (entries.length() !in 1..5_000 || prefixes.length() > 100) return null

        List(entries.length()) { i ->
            val entry = entries.getJSONArray(i)
            require(entry.length() == 2)
            prefixes.getString(entry.getInt(0)) + entry.getString(1)
        }
    }.getOrNull()

    private fun filterLayoutImages(urls: List<String>, layout: String): List<String>? {
        if (!LAYOUT_V1_REGEX.matches(layout)) return null
        val seed = layout.substring(2).toLong(16).toInt()
        fun amount(x: Int) = when {
            x < 1 -> 0
            x <= 5 -> 1
            x <= 20 -> 2
            else -> 3 + (seed and 1)
        }

        val k = (1..4).firstOrNull { d ->
            val size = urls.size - d
            size > 0 && amount(size) == d
        } ?: return null
        val n = urls.size - k

        var state = if (seed != 0) seed else 0x9e3779b9.toInt()
        fun step(): Long {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            return state.toLong() and 0xFFFFFFFFL
        }

        val span = n - 1
        val gaps = HashSet<Int>(k)
        for (i in 0 until k) {
            val lo = 1 + (i * span) / k
            val hi = ((i + 1) * span) / k
            val pos = if (n == 1) 1 else lo + (step() % (hi - lo + 1)).toInt()
            gaps.add(pos + i)
        }
        return urls.filterIndexed { index, _ -> index !in gaps }
    }

    private fun extractReaderAccess(doc: Document): ReaderAccess? {
        val script = doc.selectFirst("script:containsData(__READER_ACCESS =)")?.data()
            ?: return null
        val match = READER_ACCESS_REGEX.find(script) ?: return null
        return runCatching {
            val json = JSONObject(match.groupValues[1])
            ReaderAccess(
                endpoint = json.getString("endpoint"),
                page = json.getString("page"),
            )
        }.getOrNull()
    }

    private suspend fun postReaderAccess(
        endpoint: String,
        headers: Headers,
        sid: String,
        page: String,
        token: String,
        ticket: String? = null,
        nonce: String? = null,
    ): ReaderAccessResponse {
        val body = JSONObject().apply {
            put("sid", sid)
            put("page", page)
            put("token", token)
            ticket?.let { put("ticket", it) }
            nonce?.let { put("nonce", it) }
        }.toString()

        val request = Request.Builder()
            .url(endpoint)
            .headers(headers)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        require(page.length <= 16_384 && token.length <= 32_768) { "Reader ticket is too large" }
        return withContext(Dispatchers.IO) {
            context.httpClient.newCall(request).await().use { resp ->
                val body = resp.body
                require(body.contentLength() <= 4L * 1024 * 1024) { "Reader response is too large" }
                val bodyText = runInterruptible {
                    val input = body.source()
                    require(!input.request(4L * 1024 * 1024 + 1)) { "Reader response is too large" }
                    input.readUtf8()
                }
                if (!resp.isSuccessful) {
                    throw ParseException(
                        "Reader access HTTP ${resp.code}: ${bodyText.take(200)}",
                        endpoint,
                    )
                }
                if (bodyText.isBlank()) {
                    throw ParseException("Reader access returned empty body", endpoint)
                }
                val json = runCatching { JSONObject(bodyText) }.getOrElse {
                    throw ParseException(
                        "Reader access returned non-JSON: ${bodyText.take(200)}",
                        endpoint,
                    )
                }
                ReaderAccessResponse(
                    images = json.optJSONArray("images")?.let { arr ->
                        (0 until arr.length()).map { arr.getString(it) }
                    },
                    layout = if (json.has("layout") && !json.isNull("layout")) {
                        json.optString("layout")
                    } else {
                        null
                    },
                    resources = if (json.has("resources") && !json.isNull("resources")) {
                        json.optString("resources")
                    } else {
                        null
                    },
                    challenge = json.optJSONObject("challenge")?.let {
                        Challenge(
                            seed = it.getString("seed"),
                            difficulty = it.getInt("difficulty"),
                            ticket = it.getString("ticket"),
                        )
                    },
                    grant = json.optJSONObject("grant")?.let {
                        Grant(it.getString("token"))
                    },
                )
            }
        }
    }

    private suspend fun solveChallenge(seed: String, difficulty: Int): String = withContext(Dispatchers.Default) {
        require(seed.length <= 256 && difficulty in 1..24) { "Unsupported reader challenge" }
        val prefix = seed.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256")
        val started = System.nanoTime()
        for (nonce in 0L until 1_000_000L) {
            if (nonce and 4095L == 0L) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                require(System.nanoTime() - started < 2_000_000_000L) { "Reader challenge timed out" }
            }
            val answer = nonce.toString()
            digest.update(prefix)
            if (digest.digest(answer.toByteArray(Charsets.US_ASCII)).leadingZeroBits() >= difficulty) return@withContext answer
        }
        error("Reader challenge exceeded its work limit")
    }

    private fun ByteArray.leadingZeroBits(): Int {
        val index = indexOfFirst { it != 0.toByte() }
        if (index == -1) return size * 8
        return index * 8 + Integer.numberOfLeadingZeros(this[index].toInt() and 0xFF) - 24
    }

    private fun resolveUrl(path: String): String {
        val base = "https://$domain/".toHttpUrl()
        val resolved = requireNotNull(base.resolve(path)) { "Invalid reader endpoint" }
        require(resolved.scheme == "https" && resolved.host == base.host) { "Reader endpoint changed origin" }
        return resolved.toString()
    }


	override suspend fun getRelatedManga(seed: Manga): List<Manga> {
		val doc = webClient.httpGet(seed.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("section:has(.section-header h2:contains(Baca Juga)) article.comic-card").mapNotNull(::parseCard)
	}

	private fun parseState(value: String?) = when (value?.lowercase()) {
		"ongoing" -> MangaState.ONGOING
		"tamat" -> MangaState.FINISHED
		else -> null
	}
    private data class ReaderAccess(
        val endpoint: String,
        val page: String,
    )

    private data class ReaderAccessResponse(
        val images: List<String>? = null,
        val layout: String? = null,
        val resources: String? = null,
        val challenge: Challenge? = null,
        val grant: Grant? = null,
    )

    private data class Challenge(
        val seed: String,
        val difficulty: Int,
        val ticket: String,
    )

    private data class Grant(val token: String)

    companion object {
        private val READER_ACCESS_REGEX = Regex(
            """__READER_ACCESS\s*=\s*(\{.*?\});""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val TICKET_SIGNATURE_REGEX = Regex("""\.[a-f0-9]{64}$""")
        private val LAYOUT_V1_REGEX = Regex("""^1\.[a-f0-9]{8}$""")
        private val HTTP_URL_REGEX = Regex("""^https?://""", RegexOption.IGNORE_CASE)
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
