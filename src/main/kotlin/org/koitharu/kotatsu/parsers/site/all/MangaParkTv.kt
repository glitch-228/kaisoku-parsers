package org.koitharu.kotatsu.parsers.site.all

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser

/** Separate identity: this catalogue has no verified mapping to the discontinued MangaPark library. */
@MangaSourceParser("MANGAPARK_TV", "MangaPark TV", type = ContentType.HENTAI)
internal class MangaParkTv(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MANGAPARK_TV, "mangapark.tv") {
    override val listUrl = "manhwa/"
    override val tagPrefix = "manhwa-genre/"
}
