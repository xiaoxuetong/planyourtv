package app.orchard.tv.quiz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class QuizTtsCacheTest {
    @Before
    fun setUp() {
        QuizTtsCache.install(RuntimeEnvironment.getApplication())
    }

    @Test
    fun keyIsStableAndNamespaceSeparated() {
        val part = QuizTtsCache.Part(name = "question", cacheText = "你好")
        assertEquals(QuizTtsCache.keyFor(part), QuizTtsCache.keyFor(part))
        assertFalse(
            QuizTtsCache.keyFor(part) ==
                QuizTtsCache.keyFor(part.copy(namespace = "bing:v")),
        )
    }

    @Test
    fun ensureLocalSynthesizesAndReplaysFromCache() {
        var calls = 0
        val part = QuizTtsCache.Part(
            name = "question",
            cacheText = "2+2",
            namespace = "bing:zh-CN-XiaoxiaoNeural",
        )
        val mp3 = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00, 0x01) // "ID3" header
        val first = QuizTtsCache.ensureLocal(part) { calls++; mp3 }
        assertNotNull(first)
        val second = QuizTtsCache.ensureLocal(part) { calls++; mp3 }
        assertNotNull(second)
        assertEquals(1, calls)
        assertEquals(first!!.canonicalPath, second!!.canonicalPath)
    }

    @Test
    fun aFailedSynthesisReturnsNullWithoutCaching() {
        val part = QuizTtsCache.Part(name = "answer", cacheText = "x", namespace = "bing:v")
        assertNull(QuizTtsCache.ensureLocal(part) { error("synth down") })
        var calls = 0
        val mp3 = byteArrayOf(0xFF.toByte(), 0xF0.toByte(), 0x01)
        assertNotNull(QuizTtsCache.ensureLocal(part) { calls++; mp3 })
        assertEquals(1, calls)
    }

    @Test
    fun validateMp3RejectsNonAudio() {
        QuizTtsCache.validateMp3(byteArrayOf(0x49, 0x44, 0x33, 0x00))
        QuizTtsCache.validateMp3(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00))
        try {
            QuizTtsCache.validateMp3(byteArrayOf(1, 2, 3))
            assertFalse("should throw", true)
        } catch (expected: Exception) {
        }
    }

    @Test
    fun keyForKeepsTheLegacyQbNamespaceByteIdentical() {
        // The default namespace must keep existing QB cache entries valid.
        assertEquals(
            QuizTtsCache.keyFor(QuizTtsCache.Part(name = "q", cacheText = "t")),
            QuizTtsCache.keyFor(QuizTtsCache.Part(name = "q", cacheText = "t", namespace = "qb")),
        )
    }
}