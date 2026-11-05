package org.koitharu.kotatsu.parsers.site.madara.ar

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import org.koitharu.kotatsu.parsers.util.attrAsRelativeUrl
import org.koitharu.kotatsu.parsers.util.extractChapterNumber
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.selectFirstOrThrow
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import java.text.SimpleDateFormat

@MangaSourceParser("ASQORG", "3Asq", "ar")
internal class Asq(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.ASQORG, "3asq.online") {
    override val datePattern = "d MMMM، yyyy"
    override val withoutAjax = true

    override suspend fun getChapters(manga: Manga, doc: Document): List<MangaChapter> =
        loadChapters(manga.url, doc)

    override suspend fun loadChapters(mangaUrl: String, document: Document): List<MangaChapter> {
        val chapters = LinkedHashMap<String, Element>()
        fun collect(doc: Document): List<String> = doc.select(selectChapter).map { li ->
            li.selectFirstOrThrow("a").attrAsRelativeUrl("href").also { chapters.putIfAbsent(it, li) }
        }
        collect(document)
        var previous: List<String>? = null
        var ended = false
        for (page in 1..100) {
            val doc = webClient.httpPost(
                mangaUrl.toAbsoluteUrl(domain).trimEnd('/') + "/ajax/chapters/?t=$page", emptyMap(),
            ).parseHtml()
            val links = collect(doc)
            if (links.isEmpty() || links == previous) { ended = true; break }
            previous = links
        }
        check(ended) { "Chapter pagination limit exceeded" }
        val dateFormat = SimpleDateFormat(datePattern, sourceLocale)
        return chapters.map { (href, li) ->
            val a = li.selectFirstOrThrow("a")
            val name = a.selectFirst("p")?.text() ?: a.ownText()
            MangaChapter(
                id = generateUid(href), title = name, number = name.extractChapterNumber(), volume = 0,
                url = href + stylePage, source = source, scanlator = null, branch = null,
                uploadDate = parseChapterDate(dateFormat,
                    li.selectFirst("a.c-new-tag")?.attr("title") ?: li.selectFirst(selectDate)?.text()),
            )
        }.sortedBy { it.number }
    }
}
