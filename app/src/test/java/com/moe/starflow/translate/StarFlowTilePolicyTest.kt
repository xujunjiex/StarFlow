package com.moe.starflow.translate

import android.os.Build
import com.moe.starflow.StarFlowApplication
import com.moe.starflow.me.ManageActivity
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.TranslationExecutionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = StarFlowApplication::class)
class StarFlowTilePolicyTest {

    private lateinit var prefs: CustomPreference

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        prefs = CustomPreference.getInstance(app)
        prefs.getSharedPreferences().edit().clear().commit()
        prefs.setString("Source_Language", "ja")
        prefs.setString("Target_Language", "zh")
        prefs.setInt("Text_API", Constants.TextApi.BING.id)
        prefs.setString("Screenshot_Method", "0")
    }

    @Test
    fun evaluatePrecheck_overlayMissing_blocksBothModes() {
        val app = RuntimeEnvironment.getApplication()
        val gameOutcome = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.GAME,
            canDrawOverlays = false,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = true,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        val mangaOutcome = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.MANGA,
            canDrawOverlays = false,
            areNotificationsEnabled = false,
            isAccessibilityEnabled = true,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        assertEquals(PrecheckOutcome.Blocked(PrecheckIssue.OverlayPermission), gameOutcome)
        assertEquals(PrecheckOutcome.Blocked(PrecheckIssue.OverlayPermission), mangaOutcome)
    }

    @Test
    fun evaluatePrecheck_gameMode_missingApiKey_returnsSpecificConfigIssue() {
        val app = RuntimeEnvironment.getApplication()
        prefs.setInt("Text_API", Constants.TextApi.DEEPL.id)
        prefs.setString("DeepL_Translate_APIKEY_EncryptedKey", "")

        val outcome = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.GAME,
            canDrawOverlays = true,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = true,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        assertTrue(outcome is PrecheckOutcome.Blocked)
        val issue = (outcome as PrecheckOutcome.Blocked).issue
        assertTrue(issue is PrecheckIssue.ApiNotConfigured)
        assertEquals(
            ManageActivity.TYPE_FRAGMENT_MANAGE_DEEPL_API,
            (issue as PrecheckIssue.ApiNotConfigured).manageFragmentType,
        )
    }

    @Test
    fun evaluatePrecheck_gameMode_sameLanguage_blocked() {
        val app = RuntimeEnvironment.getApplication()
        prefs.setString("Source_Language", "ja")
        prefs.setString("Target_Language", "ja")

        val outcome = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.GAME,
            canDrawOverlays = true,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = true,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        assertEquals(PrecheckOutcome.Blocked(PrecheckIssue.SameLanguageCombination), outcome)
    }

    @Test
    fun evaluatePrecheck_imageMode_checksPicApiNotTextApi() {
        val app = RuntimeEnvironment.getApplication()
        TranslationExecutionMode.set(app, TranslationExecutionMode.IMAGE)
        prefs.setInt("Text_API", Constants.TextApi.DEEPL.id)
        prefs.setInt("Pic_API", Constants.PicApi.BAIDU.id)
        prefs.setString("Baidu_Translate_ACCOUNT_EncryptedKey", "")

        val outcome = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.GAME,
            canDrawOverlays = true,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = true,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        assertTrue(outcome is PrecheckOutcome.Blocked)
        val issue = (outcome as PrecheckOutcome.Blocked).issue as PrecheckIssue.ApiNotConfigured
        assertEquals(ManageActivity.TYPE_FRAGMENT_MANAGE_BAIDU_API, issue.manageFragmentType)
    }

    @Test
    fun evaluatePrecheck_accessibilityMode_respectsApiLevelAndServiceState() {
        val app = RuntimeEnvironment.getApplication()
        prefs.setString("Screenshot_Method", "1")

        val api29 = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.MANGA,
            canDrawOverlays = true,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = true,
            sdkInt = Build.VERSION_CODES.Q,
        )
        assertEquals(PrecheckOutcome.Blocked(PrecheckIssue.AccessibilityUnsupportedOnApi), api29)

        val disabled = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.MANGA,
            canDrawOverlays = true,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = false,
            sdkInt = Build.VERSION_CODES.R,
        )
        assertEquals(PrecheckOutcome.Blocked(PrecheckIssue.AccessibilityNotEnabled), disabled)

        val ready = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.MANGA,
            canDrawOverlays = true,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = true,
            sdkInt = Build.VERSION_CODES.R,
        )
        assertEquals(PrecheckOutcome.ReadyAccessibility, ready)
    }

    @Test
    fun evaluatePrecheck_mediaProjectionMode_requestsProjection() {
        val app = RuntimeEnvironment.getApplication()
        prefs.setString("Screenshot_Method", "0")

        val outcome = FloatingBallLaunchPrecheck.evaluate(
            context = app,
            prefs = prefs,
            mode = FloatingBallMode.GAME,
            canDrawOverlays = true,
            areNotificationsEnabled = true,
            isAccessibilityEnabled = false,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        assertEquals(PrecheckOutcome.NeedMediaProjection, outcome)
    }

    @Test
    fun tilePresentation_reflectsRunningServiceAndPreferredDefaultMode() {
        val gameRunning = StarFlowTilePolicy.resolvePresentation(
            gameRunning = true,
            mangaRunning = false,
            preferredMode = FloatingBallMode.MANGA,
        )
        assertTrue(gameRunning.isActive)
        assertEquals(FloatingBallMode.GAME, gameRunning.displayMode)

        val mangaRunning = StarFlowTilePolicy.resolvePresentation(
            gameRunning = false,
            mangaRunning = true,
            preferredMode = FloatingBallMode.GAME,
        )
        assertTrue(mangaRunning.isActive)
        assertEquals(FloatingBallMode.MANGA, mangaRunning.displayMode)

        val idle = StarFlowTilePolicy.resolvePresentation(
            gameRunning = false,
            mangaRunning = false,
            preferredMode = FloatingBallMode.MANGA,
        )
        assertEquals(false, idle.isActive)
        assertEquals(FloatingBallMode.MANGA, idle.displayMode)
    }
}
