package org.koitharu.kotatsu.parsers.modules.api

import okhttp3.Headers

/** Decisions only. The Android host enforces foreground UI, cookie scope and retry ceilings. */
public interface ProtectionModuleV2 {
    public val apiVersion: Int get() = 2
    public fun inspectResponse(code: Int, headers: Headers, bodyPrefix: String): ProtectionState
    public fun browserProbeScript(): String
    public fun isClearanceCookie(name: String): Boolean
    public fun mayRestartPendingBrowser(state: String): Boolean
    public fun requestHeaders(sourceId: String, url: String, configured: Headers): Headers = configured
}

public enum class ProtectionState { NONE, CHALLENGE, BLOCKED }
