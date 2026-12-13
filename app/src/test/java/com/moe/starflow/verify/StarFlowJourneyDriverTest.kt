package com.moe.starflow.verify

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.navigation.fragment.NavHostFragment
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.tabs.TabLayout
import com.moe.starflow.MainActivity
import com.moe.starflow.R
import com.moe.starflow.StarFlowApplication
import com.moe.starflow.data.HistoryEntity
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationHistoryDatabase
import com.moe.starflow.launch.FirstLaunchPage
import com.moe.starflow.launch.LaunchActivity
import com.moe.starflow.mangaimport.ImportMangaFragment
import com.moe.starflow.mangaimport.data.ImportedMangaStore
import com.moe.starflow.mangaimport.data.MangaImporter
import com.moe.starflow.mangaimport.reader.MangaReaderActivity
import com.moe.starflow.me.about.AboutMe
import com.moe.starflow.me.apiconfig.BuiltinProviders
import com.moe.starflow.me.apiconfig.ConfigurationStorage
import com.moe.starflow.me.apiconfig.OpenAIProviderConfig
import com.moe.starflow.me.settings.SettingPageActivity
import com.moe.starflow.novel.data.NovelImporter
import com.moe.starflow.novel.data.NovelStore
import com.moe.starflow.novel.reader.NovelReaderActivity
import com.moe.starflow.translate.TextTranslateFragment
import com.moe.starflow.translate.TranslateFragment
import com.moe.starflow.ui.history.HistoryFragment
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.TranslationExecutionMode
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * User-facing verification journey driver for StarFlow (Robolectric SDK 34 stand-in).
 * Invoked by `.agents/skills/verify-starflow/scripts/control_starflow.py` via `:app:verifyStarFlow`.
 *
 * Drives real Activities, Fragments, Views, Room DBs, SharedPreferences, file storage, and
 * loopback HTTP boundaries — never internal setters or test-only endpoints.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = StarFlowApplication::class)
class StarFlowJourneyDriverTest {

    private val requestedJourney: String
        get() = System.getProperty("starflow.verify.journey")?.trim().orEmpty().ifEmpty { "navigation-shell" }

    private val runId: String
        get() = System.getProperty("starflow.verify.runId")?.trim().orEmpty().ifEmpty { "adhoc" }

    private val scratchRoot: File
        get() = File(
            System.getProperty("starflow.verify.scratchDir")?.trim().orEmpty()
                .ifEmpty { File(System.getProperty("java.io.tmpdir"), "starflow-verify-$runId/scratch").absolutePath }
        ).apply { mkdirs() }

    private val evidenceRoot: File
        get() = File(
            System.getProperty("starflow.verify.evidenceDir")?.trim().orEmpty()
                .ifEmpty { File(System.getProperty("java.io.tmpdir"), "starflow-verify-$runId/evidence").absolutePath }
        ).apply { mkdirs() }

    @Test
    fun executeRequestedJourney() {
        val allJourneys = listOf(
            "navigation-shell",
            "text-translate-history",
            "manga-import-reader",
            "novel-import-reader",
            "settings-personalization",
        )
        val targets = if (requestedJourney == "all") allJourneys else listOf(requestedJourney)
        val failures = mutableListOf<Pair<String, Throwable>>()
        for (journey in targets) {
            try {
                when (journey) {
                    "navigation-shell" -> runNavigationShellJourney()
                    "text-translate-history" -> runTextTranslateHistoryJourney()
                    "manga-import-reader" -> runMangaImportReaderJourney()
                    "novel-import-reader" -> runNovelImportReaderJourney()
                    "settings-personalization" -> runSettingsPersonalizationJourney()
                    else -> throw IllegalArgumentException(
                        "Unknown StarFlow verification journey '$journey'. Valid journeys: ${allJourneys.joinToString(", ")}, all"
                    )
                }
            } catch (t: Throwable) {
                if (targets.size == 1) throw t
                failures += journey to t
            }
        }
        if (failures.isNotEmpty()) {
            val msg = failures.joinToString("; ") { (j, err) -> "$j: ${err.message ?: err}" }
            throw AssertionError("Failed journeys (${failures.size}/${targets.size}): $msg", failures.first().second)
        }
    }

    // -------------------------------------------------------------------------
    // Journey 1: Launch routing & MainActivity 5-tab navigation shell
    // -------------------------------------------------------------------------
    private fun runNavigationShellJourney() {
        val writer = JourneyEvidenceWriter(
            featureId = "navigation-shell",
            entryPoint = "LaunchActivity -> MainActivity -> BottomNavigationView",
            runId = runId,
            featureDir = File(evidenceRoot, "navigation-shell"),
        )
        try {
            val app = RuntimeEnvironment.getApplication()
            val prefs = CustomPreference.getInstance(app)

            // 1. Cold first-run launch routes to FirstLaunchPage
            prefs.setBoolean("Is_First_Run", true)
            val firstLaunchController = Robolectric.buildActivity(LaunchActivity::class.java).setup()
            val firstLaunchActivity = firstLaunchController.get()
            shadowOf(Looper.getMainLooper()).idleFor(1600, TimeUnit.MILLISECONDS)
            val firstNext = shadowOf(firstLaunchActivity).nextStartedActivity
            assertNotNull("First run should navigate out of LaunchActivity", firstNext)
            assertEquals(FirstLaunchPage::class.java.name, firstNext.component?.className)
            assertEquals(false, prefs.getBoolean("Is_First_Run", true))
            writer.recordStep(
                stepId = "first-launch-route",
                action = "Cold launch LaunchActivity with Is_First_Run=true",
                handle = "LaunchActivity -> FirstLaunchPage",
                observed = "Started ${firstNext.component?.shortClassName}; Is_First_Run persisted false",
            )
            firstLaunchController.pause().stop().destroy()

            // 2. Returning launch routes directly to MainActivity
            val returningController = Robolectric.buildActivity(LaunchActivity::class.java).setup()
            val returningActivity = returningController.get()
            shadowOf(Looper.getMainLooper()).idleFor(1600, TimeUnit.MILLISECONDS)
            val mainNext = shadowOf(returningActivity).nextStartedActivity
            assertNotNull("Returning launch should start MainActivity", mainNext)
            assertEquals(MainActivity::class.java.name, mainNext.component?.className)
            writer.recordStep(
                stepId = "returning-launch-route",
                action = "Launch LaunchActivity with Is_First_Run=false",
                handle = "LaunchActivity -> MainActivity",
                observed = "Started ${mainNext.component?.shortClassName}",
            )
            returningController.pause().stop().destroy()

            // 3. Drive MainActivity and all 5 BottomNavigationView tabs
            val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val mainActivity = mainController.get()
            drainMainLooper()

            val bottomNav = mainActivity.findViewById<BottomNavigationView>(R.id.bottomNavigation)
            val navHost = mainActivity.supportFragmentManager.findFragmentById(R.id.fragment_view) as NavHostFragment
            val navController = navHost.navController

            assertEquals(R.id.translate_fragment, navController.currentDestination?.id)
            assertTrue(bottomNav.menu.findItem(R.id.translate_fragment).isChecked)
            writer.recordStep(
                stepId = "default-tab",
                action = "Inspect initial MainActivity destination",
                handle = "@id/bottomNavigation -> @id/translate_fragment",
                observed = "Active fragment=${activeFragmentName(navHost)}, checked=true",
            )
            writer.captureViewTree("default-tab", mainActivity)

            val tabChecks = listOf(
                Triple(R.id.text_translate_fragment, TextTranslateFragment::class.java, R.id.translateButton),
                Triple(R.id.import_manga_fragment, ImportMangaFragment::class.java, R.id.fab_import),
                Triple(R.id.history_fragment, HistoryFragment::class.java, R.id.history_tab_layout),
                Triple(R.id.me_fragment, AboutMe::class.java, R.id.translate_mode_btn),
                Triple(R.id.translate_fragment, TranslateFragment::class.java, R.id.bottomNavigation),
            )

            val visited = JSONArray()
            for ((destId, expectedClass, keyViewId) in tabChecks) {
                val tabEntry = mainActivity.resources.getResourceEntryName(destId)
                bottomNav.selectedItemId = destId
                drainMainLooper()
                val activeFrag = navHost.childFragmentManager.fragments.firstOrNull { it.isVisible }
                    ?: navHost.childFragmentManager.fragments.lastOrNull()
                assertEquals("Nav destination should match $tabEntry", destId, navController.currentDestination?.id)
                assertNotNull("Active fragment for $tabEntry must exist", activeFrag)
                assertEquals(expectedClass, activeFrag!!::class.java)
                val keyView = mainActivity.findViewById<View>(keyViewId)
                assertNotNull("Key control must exist in $tabEntry", keyView)
                assertTrue("Key control must be visible in $tabEntry", keyView.visibility == View.VISIBLE)
                writer.recordStep(
                    stepId = "tab-$tabEntry",
                    action = "Select bottom navigation tab $tabEntry",
                    handle = "@id/$tabEntry",
                    observed = "Active=${activeFrag.javaClass.simpleName}, keyControl=@id/${mainActivity.resources.getResourceEntryName(keyViewId)} VISIBLE",
                )
                visited.put(JSONObject().apply {
                    put("destination", tabEntry)
                    put("fragment", activeFrag.javaClass.name)
                    put("checked", bottomNav.menu.findItem(destId).isChecked)
                })
            }

            writer.captureViewTree("after-all-tabs", mainActivity)
            writer.captureState("navigation-shell", JSONObject().apply {
                put("is_first_run", prefs.getBoolean("Is_First_Run", true))
                put("visited_tabs", visited)
                put("final_destination", mainActivity.resources.getResourceEntryName(navController.currentDestination!!.id))
            })

            mainController.pause().stop().destroy()
            writer.finish(passed = true)
        } catch (t: Throwable) {
            writer.recordStep("failure", "Journey failed", "navigation-shell", t.toString(), passed = false)
            writer.finish(passed = false, failureReason = t.message ?: t.toString())
            throw t
        }
    }

    // -------------------------------------------------------------------------
    // Journey 2: Text translation (real loopback HTTP) + Room persistence + History tab
    // -------------------------------------------------------------------------
    private fun runTextTranslateHistoryJourney() {
        val writer = JourneyEvidenceWriter(
            featureId = "text-translate-history",
            entryPoint = "MainActivity -> @id/text_translate_fragment & @id/history_fragment",
            runId = runId,
            featureDir = File(evidenceRoot, "text-translate-history"),
        )
        val receivedRequests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val responseBody = JSONObject().apply {
            put("id", "chatcmpl-verify")
            put("object", "chat.completion")
            put("choices", JSONArray().put(JSONObject().apply {
                put("index", 0)
                put("message", JSONObject().apply {
                    put("role", "assistant")
                    put("content", "你好，星译世界")
                })
                put("finish_reason", "stop")
            }))
        }.toString()
        val server = startLoopbackJsonServer(responseBody) { body -> receivedRequests.add(body) }

        try {
            val app = RuntimeEnvironment.getApplication()
            val prefs = CustomPreference.getInstance(app)
            val port = server.port

            // Configure StarFlow's real OpenAI-compatible user provider pointing to local loopback HTTP boundary
            // Leave prompts empty so TranslatorFactory applies BuiltinProviders.DEFAULT_*_PROMPT templates.
            val loopbackProvider = OpenAIProviderConfig(
                name = "VerifyLoopback",
                apiKey = "verify-local-key",
                baseUrl = "http://127.0.0.1:$port/v1/chat/completions",
                modelName = "verify-echo-model",
                systemPrompt = "",
                userPrompt = "",
                autoAppendPath = false,
            )
            ConfigurationStorage.saveOpenAIProviders(prefs, listOf(loopbackProvider))
            prefs.setInt("OpenAI_Selected_Provider", BuiltinProviders.providers.size)
            prefs.setInt("Text_API", Constants.TextApi.OPENAI.id)
            prefs.setString("Source_Language", "ja")
            prefs.setString("Target_Language", "zh")

            // Clear any pre-existing records
            val db = TranslationHistoryDatabase.getInstance(app)
            runBlocking { db.textTranslateRecordDao().clearAll() }

            val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val mainActivity = mainController.get()
            drainMainLooper()

            val bottomNav = mainActivity.findViewById<BottomNavigationView>(R.id.bottomNavigation)
            bottomNav.selectedItemId = R.id.text_translate_fragment
            drainMainLooper()

            val srcBtn = mainActivity.findViewById<Button>(R.id.srcLangButton)
            val tgtBtn = mainActivity.findViewById<Button>(R.id.tgtLangButton)
            val swapBtn = mainActivity.findViewById<Button>(R.id.swapButton)
            val inputEdit = mainActivity.findViewById<EditText>(R.id.inputEdit)
            val translateBtn = mainActivity.findViewById<Button>(R.id.translateButton)
            val outputText = mainActivity.findViewById<TextView>(R.id.outputText)

            // Test language swap round-trip
            val beforeSrc = srcBtn.text.toString()
            val beforeTgt = tgtBtn.text.toString()
            swapBtn.performClick()
            drainMainLooper()
            assertEquals(beforeTgt, srcBtn.text.toString())
            assertEquals(beforeSrc, tgtBtn.text.toString())
            swapBtn.performClick()
            drainMainLooper()
            writer.recordStep(
                stepId = "swap-languages",
                action = "Click @id/swapButton twice to verify source/target swap",
                handle = "@id/swapButton",
                observed = "Swapped $beforeSrc <-> $beforeTgt and restored",
            )

            // Enter source text and click real Translate button
            val sampleSource = "こんにちは、スターフローの世界"
            inputEdit.setText(sampleSource)
            translateBtn.performClick()

            waitUntil(timeoutMs = 8000L) {
                drainMainLooper()
                outputText.text.toString().contains("你好，星译世界")
            }
            assertTrue("Loopback HTTP server should have received request", receivedRequests.isNotEmpty())
            assertTrue("Request payload should contain source text", receivedRequests.first().contains(sampleSource))
            writer.recordStep(
                stepId = "translate-text",
                action = "Fill @id/inputEdit and click @id/translateButton",
                handle = "@id/translateButton",
                observed = "outputText='${outputText.text}', loopbackRequests=${receivedRequests.size}",
            )
            writer.captureViewTree("after-translate", mainActivity)

            // Independent read-only DB verification of TextTranslateRecord persistence
            waitUntil(timeoutMs = 4000L) {
                drainMainLooper()
                runBlocking { db.textTranslateRecordDao().count() } > 0
            }
            val records = runBlocking { db.textTranslateRecordDao().queryRecent(10) }
            assertEquals(1, records.size)
            assertEquals(sampleSource, records.first().originalText)
            assertEquals("你好，星译世界", records.first().translatedText)
            writer.recordStep(
                stepId = "verify-room-record",
                action = "Read Room table text_translate_record independently",
                handle = "TranslationHistoryDatabase.textTranslateRecordDao()",
                observed = "count=${records.size}, translated='${records.first().translatedText}'",
            )

            // Confirm persistence from a second user-facing view: switch away & back to reload recent list
            bottomNav.selectedItemId = R.id.translate_fragment
            drainMainLooper()
            bottomNav.selectedItemId = R.id.text_translate_fragment
            drainMainLooper()
            waitUntil(timeoutMs = 4000L) {
                drainMainLooper()
                mainActivity.findViewById<LinearLayout>(R.id.recentContainer).childCount > 0
            }
            val reloadedRecentCount = mainActivity.findViewById<LinearLayout>(R.id.recentContainer).childCount
            assertTrue("Reloaded recentContainer should display saved record", reloadedRecentCount > 0)
            writer.recordStep(
                stepId = "reopen-text-tab",
                action = "Navigate away and back to @id/text_translate_fragment",
                handle = "@id/recentContainer",
                observed = "Reloaded recentContainer childCount=$reloadedRecentCount",
            )

            // Also verify HistoryFragment game tab renders persisted history records
            val historyDao = db.historyDao()
            val now = System.currentTimeMillis()
            runBlocking {
                historyDao.insertHistory(
                    HistoryEntity(
                        type = TranslationCacheManager.MODE_GAME,
                        sourceText = "勇者よ、目覚めよ",
                        translatedText = "勇者啊，醒来吧",
                        imagePath = null,
                        thumbnailPath = null,
                        sourceLang = "ja",
                        targetLang = "zh",
                        translatorName = "VerifyLoopback",
                        pHash = 123456789L,
                        createdAt = now,
                        updatedAt = now,
                        sessionId = "verify-session-1",
                        lastSessionId = "verify-session-1",
                    )
                )
            }
            bottomNav.selectedItemId = R.id.history_fragment
            drainMainLooper()
            val gameRv = mainActivity.findViewById<RecyclerView>(R.id.rv_game_history)
            waitUntil(timeoutMs = 4000L) {
                drainMainLooper()
                (gameRv.adapter?.itemCount ?: 0) > 0
            }
            val historyItems = gameRv.adapter?.itemCount ?: 0
            assertTrue("HistoryFragment game RecyclerView should render persisted group", historyItems > 0)
            val historyTabs = mainActivity.findViewById<TabLayout>(R.id.history_tab_layout)
            writer.recordStep(
                stepId = "history-tab-view",
                action = "Navigate to @id/history_fragment and inspect game history list",
                handle = "@id/rv_game_history",
                observed = "gameHistoryGroups=$historyItems, tabCount=${historyTabs.tabCount}",
            )
            writer.captureViewTree("history-tab", mainActivity)
            writer.captureState("text-translate-history", JSONObject().apply {
                put("loopback_requests", receivedRequests.size)
                put("text_translate_records", records.size)
                put("first_record_original", records.first().originalText)
                put("first_record_translated", records.first().translatedText)
                put("recent_container_children", reloadedRecentCount)
                put("history_game_groups", historyItems)
            })

            mainController.pause().stop().destroy()
            writer.finish(passed = true)
        } catch (t: Throwable) {
            writer.recordStep("failure", "Journey failed", "text-translate-history", t.toString(), passed = false)
            writer.finish(passed = false, failureReason = t.message ?: t.toString())
            throw t
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // Journey 3: Manga ZIP import -> Shelf display -> MangaReaderActivity -> Page persistence
    // -------------------------------------------------------------------------
    private fun runMangaImportReaderJourney() {
        val writer = JourneyEvidenceWriter(
            featureId = "manga-import-reader",
            entryPoint = "MangaImporter -> ImportMangaFragment -> MangaReaderActivity",
            runId = runId,
            featureDir = File(evidenceRoot, "manga-import-reader"),
        )
        try {
            val app = RuntimeEnvironment.getApplication()
            val sampleZip = createSampleMangaZip(File(scratchRoot, "Verify_Sample_Manga.zip"))
            assertTrue("Sample ZIP must exist", sampleZip.isFile && sampleZip.length() > 0)

            // 1. Import via real MangaImporter & ImportedMangaStore (2 chapters, 3 total pages)
            val imported = runBlocking {
                MangaImporter.importArchive(app, Uri.fromFile(sampleZip))
            }
            ImportedMangaStore.add(app, imported)
            val storedList = ImportedMangaStore.load(app)
            assertTrue("Imported manga must be persisted in ImportedMangaStore", storedList.any { it.id == imported.id })
            assertEquals(3, imported.pageCount)
            assertEquals(2, imported.chapters.size)
            writer.recordStep(
                stepId = "import-manga-zip",
                action = "Import 2-chapter (3-page) ZIP archive via MangaImporter.importArchive and persist in ImportedMangaStore",
                handle = "MangaImporter.importArchive -> ImportedMangaStore",
                observed = "id=${imported.id}, title='${imported.title}', chapters=${imported.chapters.size}, pages=${imported.pageCount}, localRootExists=${File(imported.localRoot).exists()}",
            )

            // 2. Open MainActivity -> ImportMangaFragment, verify shelf displays imported comic, and click card
            val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val mainActivity = mainController.get()
            drainMainLooper()
            val bottomNav = mainActivity.findViewById<BottomNavigationView>(R.id.bottomNavigation)
            bottomNav.selectedItemId = R.id.import_manga_fragment
            drainMainLooper()
            val rv = mainActivity.findViewById<RecyclerView>(R.id.recyclerView)
            waitUntil(timeoutMs = 5000L) {
                drainMainLooper()
                (rv.adapter?.itemCount ?: 0) > 0
            }
            val shelfCount = rv.adapter?.itemCount ?: 0
            assertTrue("Manga shelf RecyclerView should show imported manga", shelfCount >= 1)
            layoutRecyclerView(rv)
            val mangaCard = rv.findViewHolderForAdapterPosition(0)?.itemView
            assertNotNull("First manga shelf card should be bound", mangaCard)
            writer.recordStep(
                stepId = "verify-manga-shelf",
                action = "Navigate to @id/import_manga_fragment and inspect shelf RecyclerView",
                handle = "@id/recyclerView",
                observed = "shelfItemCount=$shelfCount, tv_empty vis=${mainActivity.findViewById<View>(R.id.tv_empty).visibility}",
            )
            writer.captureViewTree("manga-shelf", mainActivity)

            // Click the real shelf card to produce the real Intent with library_location & library_book_uuid
            mangaCard!!.performClick()
            drainMainLooper()
            val readerIntent = shadowOf(mainActivity).nextStartedActivity
            assertNotNull("Clicking manga shelf card must start MangaReaderActivity", readerIntent)
            assertEquals(MangaReaderActivity::class.java.name, readerIntent.component?.className)
            mainController.pause().stop().destroy()

            // 3. Launch real MangaReaderActivity from the shelf click Intent
            val readerController = Robolectric.buildActivity(MangaReaderActivity::class.java, readerIntent).setup()
            val readerActivity = readerController.get()
            val indicator = readerActivity.findViewById<TextView>(R.id.tv_page_indicator)
            waitUntil(timeoutMs = 6000L) {
                drainMainLooper()
                indicator.text.toString().contains("1/2")
            }
            val initialIndicator = indicator.text.toString()
            writer.recordStep(
                stepId = "open-manga-reader",
                action = "Click manga card on shelf to launch MangaReaderActivity",
                handle = "@id/recyclerView[0] -> @id/tv_page_indicator",
                observed = "initialIndicator='$initialIndicator', library_location='${readerIntent.getStringExtra("library_location")}'",
            )
            writer.captureViewTree("manga-reader-ch1", readerActivity)

            // 4. Click Next Chapter button (@id/btn_next) and verify indicator jumps to Chapter 2 (page index 2)
            readerActivity.findViewById<View>(R.id.btn_next).performClick()
            waitUntil(timeoutMs = 4000L) {
                drainMainLooper()
                val text = indicator.text.toString()
                text.isNotBlank() && text != initialIndicator && text.contains("1/1")
            }
            val afterNextIndicator = indicator.text.toString()
            writer.recordStep(
                stepId = "switch-manga-chapter",
                action = "Click @id/btn_next to switch from Chapter 1 to Chapter 2",
                handle = "@id/btn_next",
                observed = "afterNextIndicator='$afterNextIndicator'",
            )

            // Pause/stop/destroy so MangaReaderActivity persists lastReadPage, then verify store & reopen
            readerController.pause().stop().destroy()
            drainMainLooper()

            val persistedManga = ImportedMangaStore.load(app).first { it.id == imported.id }
            assertEquals("Persisted lastReadPage should be index 2 (Chapter 2, page 1)", 2, persistedManga.lastReadPage)
            writer.recordStep(
                stepId = "verify-manga-progress-persisted",
                action = "Inspect ImportedMangaStore after closing MangaReaderActivity",
                handle = "ImportedMangaStore.load()",
                observed = "persisted lastReadPage=${persistedManga.lastReadPage} (Chapter 2 of ${persistedManga.chapters.size})",
            )

            // Reopen MangaReaderActivity and prove it resumes at Chapter 2
            val reopenController = Robolectric.buildActivity(MangaReaderActivity::class.java, readerIntent).setup()
            val reopenActivity = reopenController.get()
            val reopenIndicator = reopenActivity.findViewById<TextView>(R.id.tv_page_indicator)
            waitUntil(timeoutMs = 6000L) {
                drainMainLooper()
                reopenIndicator.text.toString() == afterNextIndicator
            }
            writer.recordStep(
                stepId = "reopen-manga-reader",
                action = "Reopen MangaReaderActivity to confirm saved reading position restores",
                handle = "@id/tv_page_indicator",
                observed = "reopenIndicator='${reopenIndicator.text}'",
            )
            writer.captureViewTree("manga-reader-reopened", reopenActivity)
            writer.captureState("manga-import-reader", JSONObject().apply {
                put("manga_id", imported.id)
                put("title", imported.title)
                put("page_count", imported.pageCount)
                put("local_root", imported.localRoot)
                put("local_root_exists", File(imported.localRoot).exists())
                put("shelf_item_count", shelfCount)
                put("initial_indicator", initialIndicator)
                put("after_next_indicator", afterNextIndicator)
                put("persisted_last_read_page", persistedManga.lastReadPage)
                put("reopen_indicator", reopenIndicator.text.toString())
            })

            reopenController.pause().stop().destroy()
            writer.finish(passed = true)
        } catch (t: Throwable) {
            writer.recordStep("failure", "Journey failed", "manga-import-reader", t.toString(), passed = false)
            writer.finish(passed = false, failureReason = t.message ?: t.toString())
            throw t
        }
    }

    // -------------------------------------------------------------------------
    // Journey 4: Novel TXT import -> Novel shelf tab -> NovelReaderActivity
    // -------------------------------------------------------------------------
    private fun runNovelImportReaderJourney() {
        val writer = JourneyEvidenceWriter(
            featureId = "novel-import-reader",
            entryPoint = "NovelImporter -> ImportMangaFragment(@id/import_tab_novel) -> NovelReaderActivity",
            runId = runId,
            featureDir = File(evidenceRoot, "novel-import-reader"),
        )
        try {
            val app = RuntimeEnvironment.getApplication()
            val sampleTxt = File(scratchRoot, "Verify_Sample_Novel.txt").apply {
                writeText(
                    """
                    第一章 启程

                    星译之旅从这里开始。清晨的风吹过书架，翻开了第一页。
                    这是一段用于端到端验证的小说正文，确认解析、入库与阅读器渲染链路正常。

                    第二章 抵达

                    穿过长廊之后，读者打开了第二章。
                    目录与进度保存会在关闭并重新打开阅读器后保持一致。
                    """.trimIndent(),
                    Charsets.UTF_8,
                )
            }

            // 1. Import via real NovelImporter and persist in NovelStore
            val imported = runBlocking {
                NovelImporter.importFile(app, Uri.fromFile(sampleTxt))
            }
            NovelStore.add(app, imported)
            val storedNovels = NovelStore.load(app)
            assertTrue("Imported novel must be persisted in NovelStore", storedNovels.any { it.id == imported.id })
            assertTrue("Novel should have at least 2 chapters", imported.chapterCount >= 2)
            writer.recordStep(
                stepId = "import-novel-txt",
                action = "Import 2-chapter UTF-8 TXT file via NovelImporter.importFile and persist in NovelStore",
                handle = "NovelImporter.importFile -> NovelStore",
                observed = "id=${imported.id}, title='${imported.title}', chapters=${imported.chapterCount}",
            )

            // 2. Open MainActivity -> ImportMangaFragment -> switch to Novel tab
            val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val mainActivity = mainController.get()
            drainMainLooper()
            val bottomNav = mainActivity.findViewById<BottomNavigationView>(R.id.bottomNavigation)
            bottomNav.selectedItemId = R.id.import_manga_fragment
            drainMainLooper()

            val novelTab = mainActivity.findViewById<View>(R.id.import_tab_novel)
            novelTab.performClick()
            drainMainLooper()
            val novelContainer = mainActivity.findViewById<View>(R.id.novel_shelf_container)
            assertEquals("Novel shelf container must become VISIBLE", View.VISIBLE, novelContainer.visibility)
            val novelRv = mainActivity.findViewById<RecyclerView>(R.id.novel_shelf_list)
            assertNotNull("Novel shelf RecyclerView must be mounted", novelRv)
            waitUntil(timeoutMs = 5000L) {
                drainMainLooper()
                (novelRv.adapter?.itemCount ?: 0) > 0
            }
            layoutRecyclerView(novelRv)
            val novelCard = novelRv.findViewHolderForAdapterPosition(0)?.itemView
            assertNotNull("First novel shelf card should be bound", novelCard)
            writer.recordStep(
                stepId = "switch-novel-shelf-tab",
                action = "Click @id/import_tab_novel in ImportMangaFragment",
                handle = "@id/import_tab_novel -> @id/novel_shelf_list",
                observed = "novel_shelf_container=VISIBLE, shelfItems=${novelRv.adapter?.itemCount}",
            )
            writer.captureViewTree("novel-shelf", mainActivity)

            // Click the real novel shelf card to produce the real Intent with library identity extras
            novelCard!!.performClick()
            drainMainLooper()
            val readerIntent = shadowOf(mainActivity).nextStartedActivity
            assertNotNull("Clicking novel shelf card must start NovelReaderActivity", readerIntent)
            assertEquals(NovelReaderActivity::class.java.name, readerIntent.component?.className)
            mainController.pause().stop().destroy()

            // 3. Launch real NovelReaderActivity from the shelf click Intent and verify chapter title + counter
            val readerController = Robolectric.buildActivity(NovelReaderActivity::class.java, readerIntent).setup()
            val readerActivity = readerController.get()
            val chapterTitleView = readerActivity.findViewById<TextView>(R.id.tv_page_indicator)
            val pageCounterView = readerActivity.findViewById<TextView>(R.id.tv_page_counter)
            waitUntil(timeoutMs = 8000L) {
                drainMainLooper()
                chapterTitleView.text.toString().contains("启程") &&
                    pageCounterView.text.toString().isNotBlank() &&
                    !pageCounterView.text.toString().contains("0/0")
            }
            val initialTitle = chapterTitleView.text.toString()
            val initialCounter = pageCounterView.text.toString()
            writer.recordStep(
                stepId = "open-novel-reader",
                action = "Click novel card on shelf to launch NovelReaderActivity",
                handle = "@id/novel_shelf_list[0] -> @id/top_pill",
                observed = "chapterTitle='$initialTitle', counter='$initialCounter'",
            )
            writer.captureViewTree("novel-reader-ch1", readerActivity)

            // 4. Switch to Chapter 2 via @id/btn_next and verify title updates + persists
            readerActivity.findViewById<View>(R.id.btn_next).performClick()
            waitUntil(timeoutMs = 8000L) {
                drainMainLooper()
                chapterTitleView.text.toString().contains("抵达")
            }
            val ch2Title = chapterTitleView.text.toString()
            val ch2Counter = pageCounterView.text.toString()
            writer.recordStep(
                stepId = "switch-novel-chapter",
                action = "Click @id/btn_next to switch to Chapter 2",
                handle = "@id/btn_next",
                observed = "chapterTitle='$ch2Title', counter='$ch2Counter'",
            )
            writer.captureViewTree("novel-reader-ch2", readerActivity)

            readerController.pause().stop().destroy()
            drainMainLooper()

            val persistedNovel = NovelStore.load(app).first { it.id == imported.id }
            assertEquals("Persisted lastReadChapter should be index 1 (Chapter 2)", 1, persistedNovel.lastReadChapter)
            writer.recordStep(
                stepId = "verify-novel-progress-persisted",
                action = "Inspect NovelStore after closing NovelReaderActivity",
                handle = "NovelStore.load()",
                observed = "persisted lastReadChapter=${persistedNovel.lastReadChapter}",
            )
            writer.captureState("novel-import-reader", JSONObject().apply {
                put("novel_id", imported.id)
                put("title", imported.title)
                put("chapter_count", imported.chapterCount)
                put("local_root", imported.localRoot)
                put("local_root_exists", File(imported.localRoot).exists())
                put("ch1_title", initialTitle)
                put("ch1_counter", initialCounter)
                put("ch2_title", ch2Title)
                put("ch2_counter", ch2Counter)
                put("persisted_last_read_chapter", persistedNovel.lastReadChapter)
            })
            writer.finish(passed = true)
        } catch (t: Throwable) {
            writer.recordStep("failure", "Journey failed", "novel-import-reader", t.toString(), passed = false)
            writer.finish(passed = false, failureReason = t.message ?: t.toString())
            throw t
        }
    }

    // -------------------------------------------------------------------------
    // Journey 5: Settings entry (AboutMe -> SettingPageActivity) & Preference persistence
    // -------------------------------------------------------------------------
    private fun runSettingsPersonalizationJourney() {
        val writer = JourneyEvidenceWriter(
            featureId = "settings-personalization",
            entryPoint = "MainActivity -> @id/me_fragment -> SettingPageActivity",
            runId = runId,
            featureDir = File(evidenceRoot, "settings-personalization"),
        )
        try {
            val app = RuntimeEnvironment.getApplication()
            val prefs = CustomPreference.getInstance(app)

            // 1. Open MainActivity -> Me tab -> click Translate Mode row
            val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val mainActivity = mainController.get()
            drainMainLooper()
            mainActivity.findViewById<BottomNavigationView>(R.id.bottomNavigation).selectedItemId = R.id.me_fragment
            drainMainLooper()

            val entryChecks = listOf(
                Triple(R.id.translate_mode_btn, SettingPageActivity.TYPE_FRAGMENT_TRANSLATE_MODE, "translate_mode"),
                Triple(R.id.api_config_btn, SettingPageActivity.TYPE_FRAGMENT_API_CONFIG, "api_config"),
                Triple(R.id.personalization_btn, SettingPageActivity.TYPE_FRAGMENT_PERSONALIZATION, "personalization"),
                Triple(R.id.model_management_btn, SettingPageActivity.TYPE_FRAGMENT_MODEL_MANAGEMENT, "model_management"),
            )
            var translateModeIntent: Intent? = null
            for ((btnId, expectedType, label) in entryChecks) {
                mainActivity.findViewById<View>(btnId).performClick()
                drainMainLooper()
                val started = shadowOf(mainActivity).nextStartedActivity
                assertNotNull("Clicking $label should start SettingPageActivity", started)
                assertEquals(SettingPageActivity::class.java.name, started.component?.className)
                assertEquals(expectedType, started.getIntExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, -1))
                if (expectedType == SettingPageActivity.TYPE_FRAGMENT_TRANSLATE_MODE) {
                    translateModeIntent = started
                }
                writer.recordStep(
                    stepId = "me-entry-$label",
                    action = "Click @id/${mainActivity.resources.getResourceEntryName(btnId)} in AboutMe",
                    handle = "@id/${mainActivity.resources.getResourceEntryName(btnId)}",
                    observed = "Started SettingPageActivity(fragment_type=$expectedType)",
                )
            }
            writer.captureViewTree("me-tab", mainActivity)
            mainController.pause().stop().destroy()

            // 2. Drive SettingPageActivity (TranslationMode): switch execution mode & screenshot method
            TranslationExecutionMode.set(app, TranslationExecutionMode.TRANSLATE)
            prefs.setString("Screenshot_Method", "0")

            val modeController = Robolectric.buildActivity(SettingPageActivity::class.java, translateModeIntent).setup()
            val modeActivity = modeController.get()
            drainMainLooper()

            modeActivity.findViewById<View>(R.id.ocrOnlyModeLayout).performClick()
            modeActivity.findViewById<View>(R.id.accessibilityLayout).performClick()
            drainMainLooper()

            assertEquals(TranslationExecutionMode.OCR_ONLY, TranslationExecutionMode.get(app))
            assertEquals("1", prefs.getString("Screenshot_Method", "0"))
            writer.recordStep(
                stepId = "change-translation-mode",
                action = "Click @id/ocrOnlyModeLayout and @id/accessibilityLayout",
                handle = "@id/ocrOnlyModeLayout, @id/accessibilityLayout",
                observed = "TranslationExecutionMode=OCR_ONLY(1), Screenshot_Method='1'",
            )
            writer.captureViewTree("translation-mode-updated", modeActivity)
            modeController.pause().stop().destroy()

            // 3. Reopen SettingPageActivity to verify persisted settings survive Activity recreation
            val reopenController = Robolectric.buildActivity(SettingPageActivity::class.java, translateModeIntent).setup()
            val reopenActivity = reopenController.get()
            drainMainLooper()
            assertEquals(TranslationExecutionMode.OCR_ONLY, TranslationExecutionMode.get(reopenActivity))
            assertEquals("1", CustomPreference.getInstance(reopenActivity).getString("Screenshot_Method", "0"))
            writer.recordStep(
                stepId = "reopen-translation-mode",
                action = "Recreate SettingPageActivity(TYPE_FRAGMENT_TRANSLATE_MODE)",
                handle = "SettingPageActivity",
                observed = "Persisted mode=${TranslationExecutionMode.get(reopenActivity)}, screenshotMethod='${CustomPreference.getInstance(reopenActivity).getString("Screenshot_Method", "0")}'",
            )
            reopenController.pause().stop().destroy()

            // 4. Smoke-open PersonalizationConfig & ModelManagementFragment via real SettingPageActivity intents
            for ((type, label) in listOf(
                SettingPageActivity.TYPE_FRAGMENT_PERSONALIZATION to "personalization",
                SettingPageActivity.TYPE_FRAGMENT_MODEL_MANAGEMENT to "model-management",
            )) {
                val intent = Intent(app, SettingPageActivity::class.java)
                    .putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, type)
                val ctrl = Robolectric.buildActivity(SettingPageActivity::class.java, intent).setup()
                drainMainLooper()
                val frag = ctrl.get().supportFragmentManager.findFragmentById(R.id.fragmentContainerView)
                assertNotNull("$label fragment must mount", frag)
                writer.recordStep(
                    stepId = "mount-$label",
                    action = "Launch SettingPageActivity(fragment_type=$type)",
                    handle = "@id/fragmentContainerView",
                    observed = "Mounted ${frag!!.javaClass.simpleName}",
                )
                if (type == SettingPageActivity.TYPE_FRAGMENT_PERSONALIZATION) {
                    writer.captureViewTree("personalization", ctrl.get())
                }
                ctrl.pause().stop().destroy()
            }

            writer.captureState("settings-personalization", JSONObject().apply {
                put("execution_mode", TranslationExecutionMode.get(app))
                put("screenshot_method", prefs.getString("Screenshot_Method", "0"))
            })
            writer.finish(passed = true)
        } catch (t: Throwable) {
            writer.recordStep("failure", "Journey failed", "settings-personalization", t.toString(), passed = false)
            writer.finish(passed = false, failureReason = t.message ?: t.toString())
            throw t
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private fun activeFragmentName(navHost: NavHostFragment): String =
        navHost.childFragmentManager.fragments.firstOrNull { it.isVisible }?.javaClass?.simpleName
            ?: navHost.childFragmentManager.fragments.lastOrNull()?.javaClass?.simpleName
            ?: "<none>"

    private fun layoutRecyclerView(rv: RecyclerView) {
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        rv.layout(0, 0, 1080, 1920)
        drainMainLooper()
    }

    private fun drainMainLooper() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25L)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }

    private class LoopbackJsonServer(
        val port: Int,
        private val socket: ServerSocket,
        private val running: AtomicBoolean,
        private val worker: Thread,
    ) {
        fun stop() {
            running.set(false)
            runCatching { socket.close() }
            runCatching { worker.join(500L) }
        }
    }

    private fun startLoopbackJsonServer(responseJson: String, onRequestBody: (String) -> Unit): LoopbackJsonServer {
        val serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val bodyBytes = responseJson.toByteArray(Charsets.UTF_8)
        val worker = Thread({
            while (running.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                runCatching {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val headerBuf = ByteArrayOutputStream()
                        var prev = -1
                        var prev2 = -1
                        var prev3 = -1
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            headerBuf.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev == '\r'.code && b == '\n'.code) {
                                break
                            }
                            prev3 = prev2
                            prev2 = prev
                            prev = b
                        }
                        val headers = headerBuf.toString(Charsets.UTF_8.name())
                        val contentLength = headers.lineSequence()
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        val reqBytes = ByteArray(contentLength)
                        var readTotal = 0
                        while (readTotal < contentLength) {
                            val n = input.read(reqBytes, readTotal, contentLength - readTotal)
                            if (n <= 0) break
                            readTotal += n
                        }
                        onRequestBody(String(reqBytes, 0, readTotal, Charsets.UTF_8))

                        val respHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${bodyBytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(Charsets.UTF_8)
                        val out = sock.getOutputStream()
                        out.write(respHeader)
                        out.write(bodyBytes)
                        out.flush()
                    }
                }
            }
        }, "verify-loopback-http").apply {
            isDaemon = true
            start()
        }
        return LoopbackJsonServer(serverSocket.localPort, serverSocket, running, worker)
    }

    private fun createSampleMangaZip(dest: File): File {
        dest.parentFile?.mkdirs()
        val entries = listOf(
            "Chapter_01/page_001.png" to Color.WHITE,
            "Chapter_01/page_002.png" to Color.LTGRAY,
            "Chapter_02/page_001.png" to Color.CYAN,
        )
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            for ((name, color) in entries) {
                val bmp = Bitmap.createBitmap(120, 180, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(color)
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                bmp.recycle()
                zos.putNextEntry(ZipEntry(name))
                zos.write(baos.toByteArray())
                zos.closeEntry()
            }
        }
        return dest
    }
}
