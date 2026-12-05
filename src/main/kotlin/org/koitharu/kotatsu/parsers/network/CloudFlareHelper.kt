package org.koitharu.kotatsu.parsers.network

import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.Jsoup
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_UNAVAILABLE

public object CloudFlareHelper {

    public const val PROTECTION_NOT_DETECTED: Int = 0
    public const val PROTECTION_CAPTCHA: Int = 1
    public const val PROTECTION_BLOCKED: Int = 2

    private const val CF_CLEARANCE = "cf_clearance"
    private const val ERROR_PEEK_BYTES = 128L * 1024
    private const val HTML_PEEK_BYTES = 8L * 1024

    public fun checkResponseForProtection(response: Response): Int {
        val errorResponse = response.code == HTTP_FORBIDDEN || response.code == HTTP_UNAVAILABLE
        val htmlResponse = response.code == 200 &&
            response.body?.contentType()?.subtype.equals("html", ignoreCase = true)
        if (!errorResponse && !htmlResponse) {
            return PROTECTION_NOT_DETECTED
        }
        val content = try {
            val html = response.peekBody(if (errorResponse) ERROR_PEEK_BYTES else HTML_PEEK_BYTES).use {
                it.source().readUtf8()
            }
            if (!errorResponse && ("anubis_challenge" !in html || "anubis_version" !in html)) {
                return PROTECTION_NOT_DETECTED
            }
            Jsoup.parse(html, response.request.url.toString())
        } catch (_: IllegalStateException) {
            return PROTECTION_NOT_DETECTED
        }
        return when {
            // Anubis embeds its challenge configuration, independent of title or localization.
            content.selectFirst("script#anubis_challenge[type=application/json]") != null &&
                content.selectFirst("script#anubis_version[type=application/json]") != null -> PROTECTION_CAPTCHA

            !errorResponse -> PROTECTION_NOT_DETECTED
            content.selectFirst("h2[data-translate=\"blocked_why_headline\"]") != null -> PROTECTION_BLOCKED
            content.getElementById("challenge-error-title") != null ||
                content.getElementById("challenge-error-text") != null ||
                content.selectFirst("form#challenge-form") != null ||
                content.selectFirst("iframe[src*='challenges.cloudflare.com']") != null ||
                content.selectFirst("div#turnstile-wrapper") != null ||
                content.selectFirst("div.cf-turnstile") != null ||
                content.getElementById("cf-wrapper") != null ||
                content.title() == "Just a moment..." ||
                content.title() == "Attention Required! | Cloudflare" ||
                content.body().text().let { text ->
                    text.contains("Verify you are human") ||
                        text.contains("needs to review the security of your connection")
                } -> PROTECTION_CAPTCHA

            else -> PROTECTION_NOT_DETECTED
        }
    }

    public fun getClearanceCookie(cookieJar: CookieJar, url: String): String? {
        return cookieJar.loadForRequest(url.toHttpUrl()).find { it.name == CF_CLEARANCE }?.value
    }

    public fun isCloudFlareCookie(name: String): Boolean {
        return name.startsWith("cf_")
            || name.startsWith("_cf")
            || name.startsWith("__cf")
            || name == "csrftoken"
    }
}
