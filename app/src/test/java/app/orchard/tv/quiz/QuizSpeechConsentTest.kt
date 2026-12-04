package app.orchard.tv.quiz

import com.planyourtv.policy.TvStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QuizSpeechConsentTest {
    private val speechKey = "quiz.speechSettings"
    private val noticeKey = "quiz.speechNoticeVersion"

    @Before
    fun setUp() {
        TvStore.init(RuntimeEnvironment.getApplication())
        TvStore.remove(speechKey)
        TvStore.remove(noticeKey)
        TvStore.sync()
    }

    @Test
    fun freshInstallNeedsTheNoticeBecauseBingIsOnByDefault() {
        assertFalse(QuizSessionStore.speechNoticeAccepted())
        assertTrue(QuizSessionStore.speechConsentNeeded())
    }

    @Test
    fun acceptingTheNoticeStopsAskingOnLaterEnables() {
        QuizSessionStore.acceptSpeechNotice()
        assertTrue(QuizSessionStore.speechNoticeAccepted())
        assertFalse(QuizSessionStore.speechConsentNeeded())
    }

    @Test
    fun aSavedDeepSeekChoiceNeedsNoBingNotice() {
        QuizSessionStore.saveSpeechSettings(
            QuizSpeechSettings(source = QuizSpeechSource.DEEPSEEK),
        )
        assertFalse(QuizSessionStore.speechNoticeAccepted())
        assertFalse(QuizSessionStore.speechConsentNeeded())
    }

    @Test
    fun automaticReadingOffStillNeedsTheBingNoticeForManualReads() {
        // The TV read icon can replay a page even after automatic reading was
        // stopped, and that replay sends the same text to Bing.
        QuizSessionStore.saveSpeechSettings(QuizSpeechSettings(enabled = false))
        assertFalse(QuizSessionStore.speechNoticeAccepted())
        assertTrue(QuizSessionStore.speechConsentNeeded())
    }

    @Test
    fun lastToggleWinsAndPausedReadingStillAllowsManualReplay() {
        assertTrue(QuizSessionStore.setSpeechAutoRead(false))
        assertFalse(QuizSessionStore.loadSpeechSettings().enabled)
        assertTrue(QuizSessionStore.loadSpeechSettings().manualActive)
        assertTrue(QuizSessionStore.setSpeechAutoRead(true))
        assertTrue(QuizSessionStore.loadSpeechSettings().enabled)
    }

    @Test
    fun toggleDoesNotDisturbSourceVoiceOrContent() {
        val saved = QuizSpeechSettings(
            source = QuizSpeechSource.DEEPSEEK,
            voice = "zh-CN-YunxiNeural",
            readOptions = false,
        )
        QuizSessionStore.saveSpeechSettings(saved)
        QuizSessionStore.setSpeechAutoRead(false)
        val after = QuizSessionStore.loadSpeechSettings()
        assertEquals(saved.copy(enabled = false), after)
    }
}