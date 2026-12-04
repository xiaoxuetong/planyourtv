package app.orchard.tv.quiz

import com.planyourtv.policy.TvStore
import com.planyourtv.policy.quiz.QuizItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QuizSpeechTest {
    private val item = QuizItem(
        questionId = "q1",
        prompt = "2+2=?",
        options = listOf("3", "4", "5"),
        answerIndex = 1,
    )

    @Before
    fun setUp() {
        TvStore.init(RuntimeEnvironment.getApplication())
        TvStore.remove("quiz.speechSettings")
        TvStore.remove("quiz.speechNoticeVersion")
        TvStore.sync()
    }

    @Test
    fun defaultIsBingOnWithoutASeparateSave() {
        val settings = QuizSpeechSettings()
        assertTrue(settings.initialized)
        assertTrue(settings.enabled)
        assertTrue(settings.active)
        assertEquals(QuizSpeechSource.BING, settings.source)
        assertEquals(BingTtsClient.DEFAULT_VOICE, settings.voice)
    }

    @Test
    fun activeRequiresSavedEnabledAndAtLeastOnePart() {
        assertTrue((QuizSpeechSettings(initialized = true)).active)
        assertFalse(QuizSpeechSettings(initialized = true, enabled = false).active)
        assertFalse(
            QuizSpeechSettings(
                initialized = true,
                readPrompt = false,
                readOptions = false,
                readAnswer = false,
            ).active,
        )
    }

    @Test
    fun manualReplayIgnoresTheAutomaticReadingSwitchButStillNeedsContent() {
        val paused = QuizSpeechSettings(initialized = true, enabled = false)
        assertFalse(paused.active)
        assertTrue(paused.manualActive)
        assertFalse(
            QuizSpeechSettings(
                initialized = true,
                enabled = false,
                readPrompt = false,
                readOptions = false,
                readAnswer = false,
            ).manualActive,
        )
    }

    @Test
    fun jsonRoundTripKeepsParentChoices() {
        val saved = QuizSpeechSettings(
            initialized = true,
            enabled = false,
            source = QuizSpeechSource.DEEPSEEK,
            voice = "zh-CN-YunxiNeural",
            readPrompt = true,
            readOptions = false,
            readAnswer = true,
        )
        assertEquals(saved, QuizSpeechSettings.fromJson(saved.toJson()))
    }

    @Test
    fun preSourceRecordFollowsTheBingDefault() {
        // A record from before the source switch now follows the same keyless
        // Bing default as a new local install.
        val legacy = org.json.JSONObject()
            .put("initialized", true)
            .put("enabled", true)
            .put("readPrompt", true)
            .put("readOptions", true)
            .put("readAnswer", true)
        val settings = QuizSpeechSettings.fromJson(legacy)
        assertTrue(settings.initialized)
        assertTrue(settings.active)
        assertEquals(QuizSpeechSource.BING, settings.source)
    }

    @Test
    fun unknownSavedVoiceFallsBackToTheDefault() {
        val raw = org.json.JSONObject()
            .put("initialized", true)
            .put("source", "bing")
            .put("voice", "not-a-voice")
        assertEquals(BingTtsClient.DEFAULT_VOICE, QuizSpeechSettings.fromJson(raw).voice)
        assertEquals(
            "zh-CN-YunxiaNeural",
            BingTtsClient.normalizeVoice(" ZH-CN-YUNXIANEURAL "),
        )
        assertNull(BingTtsClient.voice("not-a-voice"))
    }

    @Test
    fun bingSsmlEscapesMarkupAndKeepsTheVoiceAttributes() {
        val voice = requireNotNull(BingTtsClient.voice("zh-CN-YunxiNeural"))
        val ssml = BingTtsClient.buildSsml("1 < 2 & \"好\"\n下一行", voice)
        assertTrue(ssml.contains("name='zh-CN-YunxiNeural'"))
        assertTrue(ssml.contains("xml:gender='Male'"))
        assertTrue(ssml.contains("1 &lt; 2 &amp; \"好\""))
        assertTrue(ssml.contains("\n下一行"))
        assertFalse(ssml.contains("1 < 2"))
    }

    @Test
    fun bingCacheNamespaceIsPerVoice() {
        assertEquals("bing:zh-CN-XiaoxiaoNeural", BingTtsClient.namespace(""))
        assertNotEquals(
            BingTtsClient.namespace("zh-CN-XiaoxiaoNeural"),
            BingTtsClient.namespace("zh-CN-YunxiNeural"),
        )
    }

    @Test
    fun missingRecordDefaultsToBingOn() {
        val settings = QuizSpeechSettings.fromJson(org.json.JSONObject())
        assertTrue(settings.initialized)
        assertTrue(settings.active)
        assertEquals(QuizSpeechSource.BING, settings.source)
    }

    @Test
    fun questionReadingIncludesPromptAndOptionsButNeverTheAnswer() {
        val text = QuizSpeechText.question(item, QuizSpeechSettings(initialized = true))
        assertEquals("题目：2加2等于?\n选项A，3；选项B，4；选项C，5。", text)
        assertFalse(text!!.contains("正确答案"))
        assertFalse(text.contains("答案"))
    }

    @Test
    fun questionReadingHonoursEachContentChoice() {
        val promptOnly = QuizSpeechText.question(
            item,
            QuizSpeechSettings(initialized = true, readOptions = false),
        )
        assertEquals("题目：2加2等于?", promptOnly)

        val optionsOnly = QuizSpeechText.question(
            item,
            QuizSpeechSettings(initialized = true, readPrompt = false),
        )
        assertEquals("选项A，3；选项B，4；选项C，5。", optionsOnly)

        assertNull(
            QuizSpeechText.question(
                item,
                QuizSpeechSettings(
                    initialized = true,
                    readPrompt = false,
                    readOptions = false,
                ),
            ),
        )
    }

    @Test
    fun fillInBlanksAreSpokenAsWordsInsteadOfUnderscores() {
        val blank = item.copy(
            prompt = "she ___ to ___ school",
            options = listOf("go", "goes", "went"),
        )
        val text = QuizSpeechText.question(blank, QuizSpeechSettings(initialized = true))
        assertEquals(
            "Question: she blank to blank school\nOptions: A, go; B, goes; C, went.",
            text,
        )
        assertFalse(text!!.contains("_"))
    }
}