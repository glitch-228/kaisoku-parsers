package org.koitharu.kotatsu.parsers.site.en

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.keyoapp.AjaxKeyoParser

@MangaSourceParser("GENZTOONS", "Genz Toons", "en")
internal class GenzToons(context: MangaLoaderContext) : AjaxKeyoParser(
    context, MangaParserSource.GENZTOONS, "genztoons.org", true, "genztoons.net", "genzupdates.com",
)
