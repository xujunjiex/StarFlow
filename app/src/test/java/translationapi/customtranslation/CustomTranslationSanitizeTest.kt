package translationapi.customtranslation

import com.moe.starflow.me.apiconfig.CustomPicAPIConfig
import com.moe.starflow.me.apiconfig.CustomTextAPIConfig
import com.moe.starflow.translate.ImageApiException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import translationapi.doubaotranslation.DoubaoTranslation
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class CustomTranslationSanitizeTest {

    @Test
    fun customTextParseResponse_stripsOrphanAndPairedThinkingTags() {
        val api = CustomTranslationText(
            CustomTextAPIConfig(
                method = "POST",
                baseUrl = "https://example.com/translate",
                queryParams = emptyList(),
                headers = emptyList(),
                jsonBody = emptyList(),
                jsonResponsePath = "choices[0].message.content",
            )
        )
        val body = """{"choices":[{"message":{"content":"</think>\n[1] 你好"}}]}"""
        assertEquals("[1] 你好", api.parseResponse(body))

        val thinkingOnly = """{"choices":[{"message":{"content":"<think>only thinking</think>"}}]}"""
        try {
            api.parseResponse(thinkingOnly)
            fail("纯思考回复应抛出 IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().isNotBlank())
        }
    }

    @Test
    fun customImageParseResponse_stripsThinkingTagsAndRejectsThinkingOnly() {
        val api = CustomTranslationImage(
            CustomPicAPIConfig(
                method = "POST",
                contentType = "application/json",
                baseUrl = "https://example.com/vision",
                queryParams = emptyList(),
                headers = emptyList(),
                body = emptyList(),
                jsonResponsePath = "data.text",
            )
        )
        val body = """{"data":{"text":"<think>check image</think>\n译文结果"}}"""
        assertEquals("译文结果", api.parseResponse(body))

        val thinkingOnly = """{"data":{"text":"reasoning only</think>"}}"""
        try {
            api.parseResponse(thinkingOnly)
            fail("纯思考图片响应应抛出 ImageApiException")
        } catch (e: ImageApiException) {
            assertEquals("empty", e.stage)
        }
    }

    @Test
    fun doubaoParseResponse_stripsThinkingTags() {
        val api = DoubaoTranslation(
            apiKey = "k",
            baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
            model = "m",
            systemPrompt = "",
            userPrompt = "",
        )
        val body = """{"status":"completed","output":[{"content":[{"type":"output_text","text":"</think>\n你好豆包"}]}]}"""
        assertEquals("你好豆包", api.parseResponse(body))
    }
}
