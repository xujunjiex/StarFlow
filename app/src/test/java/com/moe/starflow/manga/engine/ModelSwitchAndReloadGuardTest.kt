package com.moe.starflow.manga.engine

import android.app.Application
import com.moe.starflow.llamacpp.LlamaCppModelStore
import com.moe.starflow.translate.cc.CcPack
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import translationapi.TranslatorFactory
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ModelSwitchAndReloadGuardTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetState() {
        CustomPreference::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        CustomPreference.getInstance(context).getSharedPreferences().edit().clear().commit()
        PPOcrV6Engine.release()
        PPOcrV5Engine.release()
    }

    @Test
    fun translatorConfigFingerprintDetectsSubModelProviderAndCcChanges() {
        val prefs = CustomPreference.getInstance(context)
        val shared = prefs.getSharedPreferences()

        // 1. OpenAI provider switch and provider config edit must change fingerprint
        prefs.setInt("Text_API", Constants.TextApi.OPENAI.id)
        prefs.setInt("OpenAI_Selected_Provider", 0)
        prefs.setString("OpenAI_Providers", """[{"name":"DeepSeek","modelName":"deepseek-chat"}]""")
        val fpOai0 = TranslatorFactory.textConfigFingerprint(context, prefs)

        prefs.setInt("OpenAI_Selected_Provider", 1)
        val fpOai1 = TranslatorFactory.textConfigFingerprint(context, prefs)
        assertNotEquals("Switching OpenAI provider must invalidate fingerprint", fpOai0, fpOai1)

        prefs.setString("OpenAI_Providers", """[{"name":"DeepSeek","modelName":"deepseek-reasoner"}]""")
        val fpOaiEdited = TranslatorFactory.textConfigFingerprint(context, prefs)
        assertNotEquals("Editing OpenAI model/key config must invalidate fingerprint", fpOai1, fpOaiEdited)

        // 2. Custom text API switch and edit must change fingerprint
        prefs.setInt("Text_API", Constants.TextApi.CUSTOM_TEXT.id)
        prefs.setInt("Custom_Text_API", 0)
        prefs.setString("Custom_Text_APIs", """[{"name":"A"}]""")
        val fpCustom0 = TranslatorFactory.textConfigFingerprint(context, prefs)

        prefs.setInt("Custom_Text_API", 1)
        val fpCustom1 = TranslatorFactory.textConfigFingerprint(context, prefs)
        assertNotEquals("Switching Custom_Text_API must invalidate fingerprint", fpCustom0, fpCustom1)

        // 3. Taiwan wording toggle must change fingerprint
        shared.edit().putBoolean(CcPack.KEY_ENABLED, true).putBoolean(CcPack.KEY_TW_WORDING, false).commit()
        val fpCcOff = TranslatorFactory.textConfigFingerprint(context, prefs)
        shared.edit().putBoolean(CcPack.KEY_TW_WORDING, true).commit()
        val fpCcOn = TranslatorFactory.textConfigFingerprint(context, prefs)
        assertNotEquals("Toggling CcPack TW wording must invalidate fingerprint", fpCcOff, fpCcOn)

        // 4. Listener key predicate must recognize every sub-model/provider key
        assertTrue(TranslatorFactory.isTextTranslatorPrefKey("OpenAI_Selected_Provider"))
        assertTrue(TranslatorFactory.isTextTranslatorPrefKey("OpenAI_Providers"))
        assertTrue(TranslatorFactory.isTextTranslatorPrefKey("Custom_Text_API"))
        assertTrue(TranslatorFactory.isTextTranslatorPrefKey("Custom_Text_APIs"))
        assertTrue(TranslatorFactory.isTextTranslatorPrefKey("Custom_Text_API_0"))
        assertTrue(TranslatorFactory.isTextTranslatorPrefKey(LlamaCppModelStore.PREF_ACTIVE_ID))
        assertTrue(TranslatorFactory.isTextTranslatorPrefKey(CcPack.KEY_TW_WORDING))
        assertFalse(TranslatorFactory.isTextTranslatorPrefKey("unrelated_pref"))
    }

    @Test
    fun ppOcrV6FingerprintTracksTierAndBothDetAndRecMediumFiles() {
        val prefs = CustomPreference.getInstance(context)
        val dir = PPOcrModelFiles.getV6ModelDir(context).apply { mkdirs() }
        val detMed = File(dir, "det_v6_medium.onnx")
        val recMed = File(dir, "rec_v6_medium.onnx")
        detMed.delete()
        recMed.delete()

        prefs.setString("ppocrv6_tier", "small")
        val fpSmall = PPOcrV6Engine.resolveModelFingerprint(context)

        // Medium selected, neither file present yet
        prefs.setString("ppocrv6_tier", "medium")
        val fpMedEmpty = PPOcrV6Engine.resolveModelFingerprint(context)
        assertNotEquals(fpSmall, fpMedEmpty)

        // Only det downloaded
        detMed.writeBytes(byteArrayOf(1, 2, 3, 4))
        val fpDetOnly = PPOcrV6Engine.resolveModelFingerprint(context)
        assertNotEquals("Downloading det medium must change fingerprint", fpMedEmpty, fpDetOnly)

        // Later rec downloaded — MUST also change fingerprint so recSession reloads
        recMed.writeBytes(byteArrayOf(5, 6, 7, 8, 9))
        val fpBoth = PPOcrV6Engine.resolveModelFingerprint(context)
        assertNotEquals("Downloading rec medium after det must change fingerprint", fpDetOnly, fpBoth)

        recMed.delete()
        val fpAfterRecDeleted = PPOcrV6Engine.resolveModelFingerprint(context)
        assertNotEquals("Deleting rec medium must change fingerprint", fpBoth, fpAfterRecDeleted)
        detMed.delete()
    }
}
