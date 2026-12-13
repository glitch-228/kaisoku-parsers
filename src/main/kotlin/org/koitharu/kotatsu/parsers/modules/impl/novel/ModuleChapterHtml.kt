package org.koitharu.kotatsu.parsers.modules.impl.novel

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.safety.Safelist
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Module-private HTML conversion; no host API additions or executable HTML are needed. */
internal fun Element.toModuleChapterHtml(baseUrl: String): String {
    val fragment = Jsoup.parseBodyFragment(html(), baseUrl)
    fragment.select("script,style,iframe,object,embed,form,input,button,noscript").remove()
    for (image in fragment.select("img")) {
        val src = image.attr("data-src").takeIf(String::isNotBlank) ?: image.attr("src")
        val resolved = baseUrl.toHttpUrlOrNull()?.resolve(src)
        if (resolved == null) image.remove() else image.attr("src", resolved.toString())
    }
    val safe = Safelist.relaxed().addTags("section", "article", "figure", "figcaption", "hr", "s", "del", "sup", "sub")
        .preserveRelativeLinks(false)
    return Jsoup.clean(fragment.body().html(), baseUrl, safe).also {
        require(it.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "Novel chapter is too large" }
    }
}
