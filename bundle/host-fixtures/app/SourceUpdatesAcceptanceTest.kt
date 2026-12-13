package org.koitharu.kotatsu.core.parser.updates

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.koitharu.kotatsu.core.cache.MemoryContentCache
import org.koitharu.kotatsu.core.db.entity.*
import org.koitharu.kotatsu.core.model.MangaSource as resolveSource
import org.koitharu.kotatsu.core.model.MangaSourceRegistry
import org.koitharu.kotatsu.core.model.ModuleMangaSource
import org.koitharu.kotatsu.core.parser.*
import org.koitharu.kotatsu.core.prefs.*
import org.koitharu.kotatsu.parsers.NativeModuleApiV2
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.*
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.modules.api.*
import org.koitharu.kotatsu.parsers.webview.*
import java.io.File
import java.util.Locale

/** Disposable-emulator acceptance, run in a fresh process for every phase. */
class SourceUpdatesAcceptanceTest {
 private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
 private val root get() = File(context.filesDir, "v2-acceptance")
 private val api get() = NativeModuleApiV2.CONTRACT
 private fun store() = NativeParserStore(File(context.noBackupFilesDir, "native-parsers"),
  File(context.noBackupFilesDir, "native-parser-trust.json"),
  legacyCodeRoot = File(context.codeCacheDir, "native-parsers"), isMapped = NativeModuleRuntime::isMapped)
 private fun input(name: String) = File(root, "input/$name")
 private fun install(store: NativeParserStore, folder: String, repo: NativeParserRepository) {
  val envelope = File(input(folder), "manifest.json").readBytes()
  val manifest = NativeParserManifest.read(envelope, repo, api, emptySet())
  store.install(repo, manifest, envelope, File(input(folder), "${manifest.kind}-${manifest.version}.zip"))
 }
 private fun load(store: NativeParserStore, repo: NativeParserRepository): NativeModuleRuntime.Loaded {
  val (manifest, files) = requireNotNull(store.installed(repo, api))
  assertTrue(store.pendingAttempt(repo, api, manifest.version))
  return NativeModuleRuntime.Loaded(repo, manifest, files, context.classLoader)
 }
 @Test fun executePhase() = runBlocking {
  val phase = requireNotNull(InstrumentationRegistry.getArguments().getString("phase"))
  var store = store()
  val sources = OfficialSourceFeed.sources
  val policy = OfficialSourceFeed.protection
  if (phase == "install") {
   assertFalse(MangaParserSource.entries.any { it.name == MANGA })
   assertFalse(MangaParserSource.entries.any { it.name == NOVEL })
   assertNull(NativeModuleRuntime.selected(MANGA))
   store.trust(sources); store.trust(policy)
   install(store, "good", sources); install(store, "policy", policy)
   assertNull("Installation must not activate code in the running process", NativeModuleRuntime.selected(MANGA))
  } else if (phase == "eviction") {
   val before = store.catalogue(sources, api)
   assertEquals(setOf(MANGA, NOVEL), before.map { it.id }.toSet())
   // Only the private fixture code root from previous processes is removed.
   File(context.codeCacheDir, "native-parsers").apply { mkdirs(); File(this, "old-cache.tmp").writeText("cache") }
   assertTrue(File(context.codeCacheDir, "native-parsers").deleteRecursively())
   val reopened = store()
   assertNotNull("Executable updates survive evictable cache", reopened.installed(sources, api))
   assertEquals(before, reopened.catalogue(sources, api))
   NativeModuleCatalogue.publish(before)
   assertEquals(MANGA, resolveSource(MANGA).name)
  } else {
   val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
   prefs.edit().putBoolean(AppSettings.KEY_NATIVE_PARSER_UPDATES, true)
    .putBoolean(AppSettings.KEY_AUTO_PLUGINS, false).commit()
   val configuration = androidx.work.Configuration.Builder().setWorkerFactory(object : androidx.work.WorkerFactory() {
    override fun createWorker(app: android.content.Context, name: String, parameters: androidx.work.WorkerParameters) =
     object : androidx.work.Worker(app, parameters) {
      override fun doWork() = Result.success()
     }
   }).build()
   androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
   val work = androidx.work.WorkManager.getInstance(context)
   val updates = NativeParserUpdates(context, AppSettings(context), work,
    javax.inject.Provider { error("No repository traffic in startup acceptance") },
    javax.inject.Provider { error("Extension updates disabled in this fixture") },
    javax.inject.Provider { error("No live connectivity required for cached startup") })
   updates.initialize()
   NativeModuleRuntime.awaitReady()
   val source = requireNotNull(NativeModuleRuntime.selected(MANGA)) { "Production startup did not activate source code: ${updates.report.value}" }
   val protection = requireNotNull(NativeModuleRuntime.protection())
   assertEquals(9_000_000_001L, source.manifest.version)
   assertEquals(9_000_000_001L, protection.manifest.version)
   // Use the production singleton's store, avoiding two cached state writers in the test.
   val delegate = updates.javaClass.getDeclaredField("store\$delegate").apply { isAccessible = true }.get(updates) as Lazy<*>
   store = delegate.value as NativeParserStore
   assertTrue(resolveSource(MANGA) is ModuleMangaSource)
   assertTrue(resolveSource(NOVEL).hasChapterText())
   val app = ApplicationProvider.getApplicationContext<Application>()
   val cache = MemoryContentCache(app)
   val settings = AppSettings(context)
   val host = Host(context)
   for (id in listOf(MANGA, NOVEL)) {
    val identity = resolveSource(id)
    val client = source.client(id, host)
    assertNotSame(context.classLoader, client.javaClass.classLoader)
    assertSame(SourceClientV2::class.java, client.javaClass.interfaces.first { it.name == SourceClientV2::class.java.name })
    val repository = ModuleMangaRepository.create(identity, source, client, cache, settings, MirrorSwitcher(settings, host.httpClient), host.httpClient)
    val dispatcher = NativeSourceDispatcher.create(identity, SourceSettings(context, identity), cache,
     { error("New source must use downloaded implementation") }, { repository })
    val seed = dispatcher.getList(0, null, null).single()
    val details = dispatcher.getDetails(seed)
    assertEquals(identity, details.source)
    val chapter = requireNotNull(details.chapters).single()
    assertEquals(identity, chapter.source)
    assertEquals(identity, dispatcher.getPages(details, chapter).single().source)
    assertEquals(details.id, details.toEntity().toManga(emptySet(), null).id)
    assertEquals(identity, details.toEntity().toManga(emptySet(), null).source)
    if (id == NOVEL) assertEquals("<p>Text fixture</p>", (dispatcher as ChapterTextRepository).getChapterHtml(chapter))
    val key = ConfigKey.Domain("fixture.invalid")
    dispatcher.getConfig()[key] = "saved.fixture.invalid"
    assertEquals("saved.fixture.invalid", SourceSettings(context, identity)[key])
    val receipt = JSONObject().put("id", details.id).put("chapter", chapter.id).put("source", id)
    val file = File(root, if (id == MANGA) "manga-identity.json" else "novel-identity.json")
    if (phase == "rollback") assertEquals(JSONObject(file.readText()).toString(), receipt.toString())
    else file.writeText(receipt.toString())
   }
   assertEquals("'v2-fixture-probe'", ProtectionRuntime.browserProbeScript())
   assertTrue(ProtectionRuntime.isClearanceCookie("v2-fixture-clearance"))
   assertFalse(ProtectionRuntime.mayRestartPendingBrowser("v2-fixture-pending"))
   val headers = ProtectionRuntime.headers(MANGA, "https://fixture.invalid", Headers.headersOf("Authorization", "existing", "Cookie", "session=kept"))
   assertEquals("updated", headers["X-Kaisoku-Fixture"])
   assertEquals("existing", headers["Authorization"])
   assertEquals("session=kept", headers["Cookie"])
   val extension = Class.forName("eu.kanade.tachiyomi.source.Source", false, context.classLoader)
   assertFalse(NativeParserDex.owns(extension.name, 2, "sources"))
   assertEquals("mihon:fixture.package/123", resolveSource("mihon:fixture.package/123").name)
   MangaSourceRegistry.replace("acceptance-plugin", listOf(object : MangaSource { override val name = "fixture.jar:SOURCE" }))
   assertEquals(setOf(MANGA, NOVEL), NativeModuleRuntime.catalogue().map { it.id }.toSet())
   assertEquals(MANGA, resolveSource(MANGA).name)
   if (phase == "read") {
    store.healthy(sources, api); store.healthy(policy, api)
    install(store, "bad", sources)
    assertEquals(9_000_000_001L, requireNotNull(NativeModuleRuntime.selected(MANGA)).manifest.version)
   } else {
    assertEquals(9_000_000_001L, store().installed(sources, api)?.first?.version)
    assertTrue(updates.report.value.contains("Kaisoku sources"))
    // Rejecting a generation never lowers the anti-replay high-water mark.
    val old = File(input("good"), "manifest.json").readBytes()
    try { store.validateCandidate(sources, NativeParserManifest.read(old, sources, api, emptySet())); fail("Rollback download accepted") }
    catch (_: IllegalArgumentException) { }
   }
  }
  File(root, "$phase-result.json").writeText(JSONObject().put("phase", phase).put("status", "pass").put("pid", android.os.Process.myPid()).put("contract", api).toString())
 }
 private class Host(val context: android.content.Context) : HostServicesV2 {
  override val httpClient = OkHttpClient.Builder().addInterceptor { error("Fixture must make zero HTTP requests") }.build()
  override val cookieJar = CookieJar.NO_COOKIES
  override fun source(id: String) = resolveSource(id)
  override fun config(id: String) = SourceSettings(context, source(id))
  override fun defaultUserAgent() = "Fixture"
  override fun preferredLocales() = listOf(Locale.ENGLISH)
  override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = error("No WebView")
  override fun requestBrowserAction(sourceId: String, url: String): Nothing = error("No browser")
  override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = error("No image processing")
  override fun createBitmap(width: Int, height: Int): Bitmap = error("No bitmap")
  override suspend fun interceptWebViewRequests(url: String, config: InterceptionConfig): List<InterceptedRequest> = error("No browser")
  override suspend fun captureWebViewUrls(pageUrl: String, pattern: Regex, timeout: Long): List<String> = error("No browser")
 }
 companion object { const val MANGA = "HOST_NEW_MANGA_FIXTURE"; const val NOVEL = "native-novel:HOST_NEW_NOVEL_FIXTURE" }
}
