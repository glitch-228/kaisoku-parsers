package org.koitharu.kotatsu.parsers.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class CloudFlareHelperTest {
    @Test
    fun `Anubis configuration is a challenge independent of title or HTTP status`() {
        for (code in listOf(200, 403, 503)) {
            response("<title>Проверка</title>$ANUBIS", code).use {
                assertEquals(CloudFlareHelper.PROTECTION_CAPTCHA, CloudFlareHelper.checkResponseForProtection(it))
                assertEquals("<title>Проверка</title>$ANUBIS", it.body.string())
            }
        }
    }

    @Test
    fun `ordinary content and mentioning Anubis do not become challenges`() {
        for (body in listOf(
            "<title>Making sure you're not a bot!</title><article>Chapter</article>",
            "<article>How script#anubis_challenge and script#anubis_version work</article>",
            "<script id='anubis_version' type='application/json'>\"1.28.2\"</script><article>Chapter</article>",
            "<div id='anubis_version'></div><div id='anubis_challenge'></div>",
        )) for (code in listOf(200, 403, 503)) {
            response(body, code).use {
                assertEquals(CloudFlareHelper.PROTECTION_NOT_DETECTED, CloudFlareHelper.checkResponseForProtection(it))
                assertEquals(body, it.body.string())
            }
        }
    }

    @Test
    fun `successful binary and JSON responses are never sniffed as HTML`() {
        for (type in listOf("image/jpeg", "application/json", "application/octet-stream")) {
            response(ANUBIS, 200, type).use {
                assertEquals(CloudFlareHelper.PROTECTION_NOT_DETECTED, CloudFlareHelper.checkResponseForProtection(it))
                assertEquals(ANUBIS, it.body.string())
            }
        }
    }

    @Test
    fun `peeking is bounded and does not consume successful or error responses`() {
        for (code in listOf(200, 403, 503)) {
            val body = "<html><body>" + "x".repeat(150 * 1024) + ANUBIS
            response(body, code).use {
                assertEquals(CloudFlareHelper.PROTECTION_NOT_DETECTED, CloudFlareHelper.checkResponseForProtection(it))
                assertEquals(body, it.body.string())
            }
        }
    }

    @Test
    fun `Cloudflare blocked and challenge detection remains unchanged`() {
        response("<h2 data-translate='blocked_why_headline'>Blocked</h2>", 403).use {
            assertEquals(CloudFlareHelper.PROTECTION_BLOCKED, CloudFlareHelper.checkResponseForProtection(it))
        }
        for (body in listOf("<title>Just a moment...</title>", "<form id='challenge-form'></form>")) {
            for (code in listOf(403, 503)) response(body, code).use {
                assertEquals(CloudFlareHelper.PROTECTION_CAPTCHA, CloudFlareHelper.checkResponseForProtection(it))
            }
            response(body, 200).use {
                assertEquals(CloudFlareHelper.PROTECTION_NOT_DETECTED, CloudFlareHelper.checkResponseForProtection(it))
            }
        }
    }

    private fun response(body: String, code: Int, type: String = "text/html"): Response = Response.Builder()
        .request(Request.Builder().url("https://source.example/content").build())
        .protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
        .body(body.toResponseBody(type.toMediaType())).build()

    private companion object {
        const val ANUBIS = """
            <script id="anubis_version" type="application/json">"v1.28.2"</script>
            <script id="anubis_challenge" type="application/json">{"challenge":{}}</script>
            <script id="anubis-main" src="/.within.website/x/cmd/anubis/static/js/main.mjs"></script>
        """
    }
}
