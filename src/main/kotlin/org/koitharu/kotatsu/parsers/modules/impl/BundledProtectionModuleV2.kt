package org.koitharu.kotatsu.parsers.modules.impl

import okhttp3.Headers
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.modules.api.ProtectionModuleV2
import org.koitharu.kotatsu.parsers.modules.api.ProtectionState

public class BundledProtectionModuleV2 : ProtectionModuleV2 {
    override fun inspectResponse(code: Int, headers: Headers, bodyPrefix: String): ProtectionState {
        if (code != 403 && code != 503) return ProtectionState.NONE
        val document = Jsoup.parse(bodyPrefix)
        if (document.selectFirst("h2[data-translate=blocked_why_headline]") != null) return ProtectionState.BLOCKED
        if (document.selectFirst("#challenge-error-title, #challenge-error-text, form#challenge-form, " +
            "iframe[src*='challenges.cloudflare.com'], #turnstile-wrapper, .cf-turnstile, #cf-wrapper") != null ||
            document.title() in setOf("Just a moment...", "Attention Required! | Cloudflare") ||
            document.body().text().let { "Verify you are human" in it || "needs to review the security of your connection" in it }) {
            return ProtectionState.CHALLENGE
        }
        return ProtectionState.NONE
    }

    override fun browserProbeScript(): String = BROWSER_PROBE
    override fun isClearanceCookie(name: String): Boolean = name == "cf_clearance"
    override fun mayRestartPendingBrowser(state: String): Boolean = true

    private companion object {
        const val BROWSER_PROBE = """
	(function(){
		try {
			var href = (document.location && document.location.href) || '';
			// Chromium error documents and local/data pages are not a successful source response.
			if (!/^https?:\/\//i.test(href)) return 'wait';
			if (document.readyState !== 'interactive' && document.readyState !== 'complete') return 'wait';
			var t = (document.title || '').toLowerCase();
			if (t.indexOf('attention required') !== -1 || t.indexOf('access denied') !== -1) return 'error';
			if (t.indexOf('just a moment') !== -1 || t.indexOf('un instant') !== -1 ||
				t.indexOf('einen moment') !== -1 || t.indexOf('un momento') !== -1 ||
				t.indexOf('один момент') !== -1) return 'wait';
			var challengeNodes = document.querySelectorAll(
				'#challenge-running, #challenge-stage, #cf-challenge-running, ' +
				'.cf-browser-verification, #turnstile-wrapper, #cf-please-wait'
			);
			for (var i = 0; i < challengeNodes.length; i++) {
				var node = challengeNodes[i];
				var style = window.getComputedStyle(node);
				if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') continue;
				var rect = node.getBoundingClientRect();
				if (rect.width > 0 && rect.height > 0) return 'wait';
			}
			var body = document.body;
			if (!body) return 'wait';
			// An endpoint may legitimately answer with a bare text node - WordPress admin-ajax.php
			// replies with "0" - and children counts elements only, so an empty element list is not
			// proof the page is still loading. Only treat it as unfinished when there is no text
			// either.
			if (body.children.length === 0 && (body.textContent || '').trim().length === 0) return 'wait';
			return 'ok';
		} catch (e) { return 'wait'; }
	})()
"""
    }
}
