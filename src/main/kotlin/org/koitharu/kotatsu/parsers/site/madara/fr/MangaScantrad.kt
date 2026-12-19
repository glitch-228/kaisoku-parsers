package org.koitharu.kotatsu.parsers.site.madara.fr

import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import org.koitharu.kotatsu.parsers.util.attrAsAbsoluteUrlOrNull

@MangaSourceParser("MANGA_SCANTRAD", "MangaScantrad", "fr")
internal class MangaScantrad(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.MANGA_SCANTRAD, "manga-scantrad.com") {
	override val configKeyDomain = ConfigKey.Domain("manga-scantrad.com", "manga-scantrad.io")
	override val datePattern = "d MMMM yyyy"

	override fun pageImageUrl(img: Element): String =
		img.attrAsAbsoluteUrlOrNull("data-mst-reader-src") ?: super.pageImageUrl(img)
}
