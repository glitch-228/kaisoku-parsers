package org.koitharu.kotatsu.parsers.site.en

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.keyoapp.AjaxKeyoParser

@MangaSourceParser("ASMODEUSSCANS", "Asmodeus Scans", "en")
internal class AsmodeusScans(context: MangaLoaderContext) : AjaxKeyoParser(
    context, MangaParserSource.ASMODEUSSCANS, "asmotoon.com", false, "asmotoon.com",
)
