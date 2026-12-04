package io.github.glitch228.kaisoku.moduleprobe

import android.app.Instrumentation
import android.os.Bundle
import dalvik.system.PathClassLoader
import kotlinx.coroutines.runBlocking
import okhttp3.*
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.*
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.modules.api.*
import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig
import java.io.File
import java.util.Locale

/** Actual ART execution. This lightweight SDK gate complements the production app's initial acceptance. */
class ModuleRuntimeProbe : Instrumentation() {
    private var arguments = Bundle()
    override fun onCreate(arguments: Bundle?) { this.arguments = arguments ?: Bundle(); start() }
    override fun onStart() {
        val result = Bundle()
        try {
            runBlocking {
                val sourceLoader = ModuleLoader(requireNotNull(arguments.getString("sources")), javaClass.classLoader!!, "sources")
                val policyLoader = ModuleLoader(requireNotNull(arguments.getString("protection")), javaClass.classLoader!!, "protection")
                val module = sourceLoader.loadClass(PREFIX + "modules.impl.NativeSourceModuleV2").getDeclaredConstructor().newInstance() as SourceModuleV2
                check(module.javaClass.classLoader === sourceLoader)
                check(sourceLoader.loadClass(PREFIX + "MangaParser") !== Class.forName(PREFIX + "MangaParser"))
                check(sourceLoader.loadClass(PREFIX + "model.MangaParserSource") !== MangaParserSource::class.java)
                for (shared in listOf(Manga::class.java, SourceModuleV2::class.java, ConfigKey::class.java, OkHttpClient::class.java)) {
                    check(sourceLoader.loadClass(shared.name) === shared)
                }
                val catalogue = module.catalogue()
                check(catalogue.isNotEmpty() && catalogue.size == catalogue.map { it.id }.toSet().size)
                val ids = listOf("DESUME", "MANGADEX") + catalogue.filter { it.isTextNovel }.map { it.id }
                val host = Host()
                for (id in ids) {
                    val client = module.create(id, host)
                    check(client.sourceId == id && client.sortOrders.isNotEmpty() && client.domain.isNotBlank())
                    check(client.config === host.configuration)
                }
                val policy = policyLoader.loadClass(PREFIX + "modules.impl.BundledProtectionModuleV2")
                    .getDeclaredConstructor().newInstance() as ProtectionModuleV2
                check(policy.javaClass.classLoader === policyLoader)
                val challenge = "<html><title>Just a moment...</title><form id='challenge-form'></form></html>"
                check(policy.inspectResponse(403, Headers.Builder().build(), challenge) == ProtectionState.CHALLENGE)
                check(policy.mayRestartPendingBrowser("wait"))
                check(policy.isClearanceCookie("cf_clearance"))
                result.putString("result", "PASS")
                result.putString("contract", org.koitharu.kotatsu.parsers.NativeModuleApiV2.CONTRACT)
                result.putInt("sources", catalogue.size)
                result.putInt("sdk", android.os.Build.VERSION.SDK_INT)
            }
            finish(0, result)
        } catch (error: Throwable) {
            result.putString("result", "FAIL")
            result.putString("error", error.stackTraceToString())
            finish(1, result)
        }
    }

    private class ModuleLoader(path: String, parent: ClassLoader, private val kind: String) : PathClassLoader(path, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            val source = name.startsWith("org.koitharu.kotatsu.site.") ||
                name == "org.koitharu.kotatsu.core.parser.CSSBackground" || name.startsWith("org.koitharu.kotatsu.core.parser.CSSBackground$") ||
                name == PREFIX + "modules.impl.NativeSourceModuleV2" || name.startsWith(PREFIX + "modules.impl.NativeSourceModuleV2$") ||
                name.startsWith(PREFIX + "modules.impl.novel.") || name.startsWith(PREFIX + "site.") || name.startsWith(PREFIX + "core.") ||
                name.startsWith(PREFIX + "util.") || name == PREFIX + "MangaParserFactoryKt" || name.startsWith(PREFIX + "MangaParserFactoryKt$") ||
                PRIVATE.any { name == PREFIX + it || name.startsWith(PREFIX + it + "$") }
            val owned = if (kind == "sources") source else name == PREFIX + "modules.impl.BundledProtectionModuleV2" ||
                name.startsWith(PREFIX + "modules.impl.BundledProtectionModuleV2$")
            if (owned) (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
            else super.loadClass(name, resolve)
        }
    }
    private class Identity(override val name: String) : MangaSource
    private class Host : HostServicesV2 {
        val configuration = object : MangaSourceConfig { override fun <T> get(key: ConfigKey<T>): T = key.defaultValue }
        override val httpClient = OkHttpClient.Builder().addInterceptor { error("No source traffic in SDK validation") }.build()
        override val cookieJar = CookieJar.NO_COOKIES
        override fun source(id: String): MangaSource = MangaParserSource.entries.firstOrNull { it.name == id } ?: Identity(id)
        override fun config(id: String) = configuration
        override fun defaultUserAgent() = "module-probe"
        override fun preferredLocales() = listOf(Locale.ENGLISH)
        override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = error("unused")
        override fun requestBrowserAction(sourceId: String, url: String): Nothing = error("unused")
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("unused")
        override fun createBitmap(width: Int, height: Int): Bitmap = error("unused")
        override suspend fun interceptWebViewRequests(url: String, config: InterceptionConfig): List<InterceptedRequest> = error("unused")
        override suspend fun captureWebViewUrls(pageUrl: String, pattern: Regex, timeout: Long): List<String> = error("unused")
    }
    private companion object {
        const val PREFIX = "org.koitharu.kotatsu.parsers."
        val PRIVATE = listOf("MangaParser", "MangaLoaderContext", "MangaParserAuthProvider", "model.MangaParserSource")
    }
}
