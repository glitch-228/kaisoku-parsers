package org.koitharu.kotatsu.parsers.site.madara.ar

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser

// The site moved from lekmanga.net, which now forwards here. The old address is not kept as an alternative:
// a forwarded list request arrives as a GET, which the site answers with HTTP 400.
@MangaSourceParser("MANGALEK", "LekManga", "ar")
internal class LekManga(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MANGALEK, "mangalik.net", pageSize = 10) {
    override val selectTitle = "div.post-title h1, body > h1"
    override val postReq = true
    override val withoutAjax = true
    override val stylePage = ""
    override val datePattern = "MMMM dd, yyyy"
    override val sourceLocale = java.util.Locale("ar")

    override suspend fun getDetails(manga: Manga): Manga {
        val details = super.getDetails(manga)
        return if (details.title.equals("Access Denied", ignoreCase = true)) {
            if (details.chapters.isNullOrEmpty()) {
                throw org.koitharu.kotatsu.parsers.exception.ParseException("Source returned an access-denied page", manga.url)
            }
            details.copy(title = manga.title)
        } else {
            details
        }
    }
}
