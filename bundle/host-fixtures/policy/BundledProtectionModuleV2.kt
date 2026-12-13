package org.koitharu.kotatsu.parsers.modules.impl
import okhttp3.Headers
import org.koitharu.kotatsu.parsers.modules.api.*
class BundledProtectionModuleV2 : ProtectionModuleV2 {
 override fun inspectResponse(code: Int, headers: Headers, bodyPrefix: String) =
  if (bodyPrefix == "v2-fixture-challenge") ProtectionState.CHALLENGE else ProtectionState.NONE
 override fun browserProbeScript() = "'v2-fixture-probe'"
 override fun isClearanceCookie(name: String) = name == "v2-fixture-clearance"
 override fun mayRestartPendingBrowser(state: String) = state != "v2-fixture-pending"
 override fun requestHeaders(sourceId: String, url: String, configured: Headers) = configured.newBuilder()
  .set("X-Kaisoku-Fixture", "updated").set("Authorization", "must-not-replace").build()
}
