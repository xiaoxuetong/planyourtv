package app.orchard.tv.quiz

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.orchard.tv.policy.PolicyVoicePlayer
import app.orchard.tv.policy.QuizAudioGate
import com.planyourtv.policy.quiz.QuizItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Reads a quiz question or a wrong-answer result.
 *
 * The parent picks the source: Bing needs no key and caches its MP3 in
 * [QuizTtsCache]; DeepSeek keeps the existing raw-PCM path through [AudioTrack]
 * instead of a WAV file through MediaPlayer, because some TV firmware hands
 * streamed WAV files to a vendor player that reports an empty stream. The
 * chosen source is never substituted for another: an unavailable provider
 * stays silent rather than uploading the text elsewhere.
 *
 * Playback therefore does not touch the network on the cache-hit path, and a
 * clip cached on the first hearing replays offline.
 *
 * Only one utterance is allowed at a time. A new question, an answer press, or
 * leaving the quiz bumps [generation], so an in-flight request cannot start
 * speaking after the child has moved on. Failures are intentionally quiet:
 * voice is an aid, never a gate on answering.
 */
object QuizSpeechPlayer {
    private const val TAG = "QuizSpeech"
    private const val CUE_WAIT_MS = 2_500L
    private const val WRITE_CHUNK_BYTES = 8 * 1024
    private const val TRACK_BUFFER_BYTES = 16 * 1024
    // Preview text is fixed here so the phone page cannot use the TV as a
    // general-purpose speech proxy.
    private const val PREVIEW_TEXT = "你好，我是答题语音。让我们一起开始练习吧。"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0)
    private val _speaking = MutableStateFlow(false)

    /**
     * True from the moment a reading is requested (including a cache wait or
     * synthesis) until it finishes, fails, or is stopped. The quiz page uses
     * this only to swap its read icon for the stop icon.
     */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()
    private var track: AudioTrack? = null
    private var mediaPlayer: MediaPlayer? = null
    private var appContext: Context? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusHeld = false

    private val attributes: AudioAttributes
        get() = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    fun speakQuestion(
        context: Context,
        item: QuizItem,
        manual: Boolean = false,
    ) {
        if (Looper.myLooper() != main.looper) {
            main.post { speakQuestion(context, item, manual) }
            return
        }
        val settings = QuizSessionStore.loadSpeechSettings()
        val allowed = if (manual) settings.manualActive else settings.active
        val text = if (allowed) QuizSpeechText.question(item, settings) else null
        if (text == null) {
            stop()
            return
        }
        startLocal(context.applicationContext, settings, text, partName = "question")
    }

    /**
     * Called only after a wrong or timed-out answer; never during the question.
     * [manual] is the child tapping the read icon, so it bypasses
     * [QuizSpeechSettings.enabled]; the quiz page saves the re-enabled
     * automatic-reading preference separately.
     */
    fun speakAnswer(
        context: Context,
        item: QuizItem,
        manual: Boolean = false,
    ) {
        if (Looper.myLooper() != main.looper) {
            main.post { speakAnswer(context, item, manual) }
            return
        }
        val settings = QuizSessionStore.loadSpeechSettings()
        val allowed = if (manual) settings.manualActive else settings.active
        val text = if (allowed) QuizSpeechText.answer(item, settings) else null
        if (text == null) {
            stop()
            return
        }
        startLocal(context.applicationContext, settings, text, partName = "answer")
    }

    /**
     * Reads one fixed sample with the parent's unsaved source/voice selection.
     * The request returns before synthesis; failures are silent by design.
     */
    fun preview(
        context: Context,
        source: QuizSpeechSource,
        voice: String,
    ) {
        if (Looper.myLooper() != main.looper) {
            main.post { preview(context, source, voice) }
            return
        }
        if (source == QuizSpeechSource.DEEPSEEK && !deepSeekTtsAvailable()) {
            stop()
            return
        }
        startLocal(
            context.applicationContext,
            QuizSpeechSettings(source = source, voice = voice),
            PREVIEW_TEXT,
            partName = "preview",
        )
    }

    /** DeepSeek speech needs an official host plus a key that still decrypts. */
    fun deepSeekTtsAvailable(): Boolean =
        QuizSessionStore.providerConfigured() &&
            QuizProviderMeta.isOfficialDeepSeek(QuizSessionStore.loadProviderMeta().baseUrl)

    /** Cancels synthesis or playback immediately. Safe to call repeatedly. */
    fun stop() {
        generation.incrementAndGet()
        _speaking.value = false
        if (Looper.myLooper() == main.looper) stopAudio() else main.post { stopAudio() }
    }

    /**
     * Clears the speaking state only when [request] is still the current one.
     * A superseded request must not flip the icon back while a newer reading
     * is already waiting or playing.
     */
    private fun endSpeaking(request: Long) {
        if (request == generation.get()) _speaking.value = false
    }

    private fun startLocal(
        context: Context,
        settings: QuizSpeechSettings,
        text: String,
        partName: String,
    ) {
        when (settings.source) {
            QuizSpeechSource.BING -> startBing(context, text, settings.voice, partName)
            QuizSpeechSource.DEEPSEEK -> {
                if (!deepSeekTtsAvailable()) {
                    stop()
                    return
                }
                startDeepSeek(context, text)
            }
        }
    }

    private fun startBing(context: Context, text: String, voice: String, partName: String) {
        stopAudio()
        val request = generation.incrementAndGet()
        _speaking.value = true
        appContext = context
        QuizTtsCache.install(context)
        val part = QuizTtsCache.Part(
            name = partName,
            cacheText = text,
            namespace = BingTtsClient.namespace(voice),
        )
        val protectedKeys = setOf(QuizTtsCache.keyFor(part))
        scope.launch {
            try {
                // The existing quiz cue ("correct", "wrong", ...) is short but uses
                // the same speaker. Let it finish instead of stacking two voices.
                if (!waitForCue(request)) return@launch
                val file = withContext(Dispatchers.IO) {
                    QuizTtsCache.ensureLocal(part, protectedKeys) {
                        BingTtsClient.synthesize(text, voice)
                    }
                } ?: return@launch
                if (request != generation.get()) return@launch
                // A cue can also begin while the audio is being synthesized.
                if (!waitForCue(request)) return@launch
                val hasFocus = requestFocus(context)
                try {
                    playMp3(file, request)
                } finally {
                    if (hasFocus && request == generation.get()) abandonFocus(context)
                }
            } finally {
                endSpeaking(request)
            }
        }
    }

    private fun startDeepSeek(context: Context, text: String) {
        stopAudio()
        val request = generation.incrementAndGet()
        _speaking.value = true
        appContext = context
        scope.launch {
            var playbackStarted = false
            try {
                // The existing quiz cue ("correct", "wrong", ...) is short but uses
                // the same speaker. Let it finish instead of stacking two voices.
                if (!waitForCue(request)) return@launch

                val key = withContext(Dispatchers.IO) { QuizSessionStore.providerKey() }
                    ?: return@launch
                if (request != generation.get()) return@launch
                val pcm = try {
                    withContext(Dispatchers.IO) { DeepSeekTtsClient.synthesize(key, text) }
                } catch (e: Exception) {
                    // Never log the text, answer or key. The class/code is enough to diagnose.
                    Log.w(TAG, "synth failed: ${e.javaClass.simpleName}${e.message?.take(32)?.let { " $it" }.orEmpty()}")
                    return@launch
                }
                if (request != generation.get()) return@launch
                // A cue can also begin while the audio is being synthesized.
                if (!waitForCue(request)) return@launch
                // playPcm owns the speaking flag once the track has started; it
                // clears it after the drain finishes, not when this launch returns.
                playbackStarted = playPcm(context, pcm, request)
            } finally {
                if (!playbackStarted) endSpeaking(request)
            }
        }
    }

    /** Waits for a generated cue, but never past the cap; false means a newer request won. */
    private suspend fun waitForCue(request: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + CUE_WAIT_MS
        while (PolicyVoicePlayer.isPlaying() && SystemClock.elapsedRealtime() < deadline) {
            delay(40)
        }
        return request == generation.get()
    }

    private suspend fun playMp3(file: File, request: Long) {
        val player = MediaPlayer()
        val released = AtomicBoolean(false)
        fun release() {
            if (!released.compareAndSet(false, true)) return
            if (mediaPlayer === player) mediaPlayer = null
            runCatching { player.stop() }
            runCatching { player.reset() }
            runCatching { player.release() }
        }
        mediaPlayer = player
        try {
            player.setAudioAttributes(attributes)
            player.setDataSource(file.absolutePath)
            suspendCancellableCoroutine<Unit> { continuation ->
                player.setOnPreparedListener { prepared ->
                    if (request != generation.get()) {
                        continuation.cancel()
                    } else {
                        try {
                            prepared.start()
                        } catch (e: Exception) {
                            Log.w(TAG, "mp3 start failed: ${e.javaClass.simpleName}")
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                }
                player.setOnCompletionListener {
                    if (continuation.isActive) continuation.resume(Unit)
                }
                player.setOnErrorListener { _, what, extra ->
                    Log.w(TAG, "mp3 error: $what/$extra")
                    if (continuation.isActive) continuation.resume(Unit)
                    true
                }
                continuation.invokeOnCancellation {
                    // MediaPlayer calls must run on the main thread.
                    main.post { release() }
                }
                player.prepareAsync()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "mp3 play failed: ${e.javaClass.simpleName}")
        } finally {
            release()
        }
    }

    /**
     * Starts streaming [pcm] on an [AudioTrack]. True means this call owns the
     * speaking flag until the write coroutine drains and finishes the track;
     * false means the caller must clear it, because nothing was started.
     */
    private fun playPcm(context: Context, pcm: ByteArray, request: Long): Boolean {
        if (request != generation.get()) return false
        val minBuffer = AudioTrack.getMinBufferSize(
            DeepSeekTtsClient.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "pcm unsupported: $minBuffer")
            return false
        }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(DeepSeekTtsClient.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val audio = try {
            AudioTrack(
                attributes,
                format,
                maxOf(minBuffer, TRACK_BUFFER_BYTES),
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
        } catch (e: Exception) {
            Log.w(TAG, "track create failed: ${e.javaClass.simpleName}")
            return false
        }
        if (audio.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "track not initialized: ${audio.state}")
            runCatching { audio.release() }
            return false
        }
        track = audio
        requestFocus(context)
        try {
            audio.play()
        } catch (e: Exception) {
            Log.w(TAG, "track play failed: ${e.javaClass.simpleName}")
            finish(audio)
            return false
        }
        scope.launch(Dispatchers.IO) {
            val complete = writePcm(audio, pcm, request)
            if (complete) waitForDrain(audio, pcm.size, request)
            withContext(Dispatchers.Main.immediate) {
                if (request == generation.get()) {
                    finish(audio)
                } else {
                    // stop() already paused and detached this track; the write
                    // coroutine owns the final release so release cannot race
                    // a blocking write.
                    runCatching { audio.release() }
                }
                endSpeaking(request)
            }
        }
        return true
    }

    private fun writePcm(audio: AudioTrack, pcm: ByteArray, request: Long): Boolean {
        var offset = 0
        while (offset < pcm.size) {
            if (request != generation.get()) return false
            val count = minOf(WRITE_CHUNK_BYTES, pcm.size - offset)
            val written = try {
                audio.write(pcm, offset, count)
            } catch (e: Exception) {
                Log.w(TAG, "pcm write failed: ${e.javaClass.simpleName}")
                return false
            }
            if (written <= 0) {
                Log.w(TAG, "pcm write stopped: $written")
                return false
            }
            offset += written
        }
        return true
    }

    private suspend fun waitForDrain(audio: AudioTrack, bytes: Int, request: Long) {
        val totalFrames = bytes / DeepSeekTtsClient.BYTES_PER_SAMPLE
        val durationMs = totalFrames * 1000L / DeepSeekTtsClient.SAMPLE_RATE_HZ
        val deadline = SystemClock.elapsedRealtime() + durationMs + 3_000L
        while (request == generation.get() && SystemClock.elapsedRealtime() < deadline) {
            val head = runCatching { audio.playbackHeadPosition }.getOrDefault(0)
            if (head >= totalFrames) return
            delay(50)
        }
    }

    private fun finish(audio: AudioTrack) {
        if (track !== audio) return
        track = null
        runCatching { audio.stop() }
        runCatching { audio.release() }
        appContext?.let { abandonFocus(it) }
    }

    private fun stopAudio() {
        // The playback coroutine owns the final release. Stopping here makes
        // cancellation immediate even before that coroutine resumes.
        runCatching { mediaPlayer?.stop() }
        val audio = track
        track = null
        audio?.let {
            // Do not release here: a write may be blocked in the playback
            // coroutine, which releases the track after it wakes up.
            runCatching { it.pause() }
            runCatching { it.flush() }
        }
        appContext?.let { abandonFocus(it) }
    }

    private fun requestFocus(context: Context): Boolean {
        // The round gate already holds a stronger focus. A second request would replace it
        // (and abandoning it at the end of the utterance would leave the round unprotected).
        if (QuizAudioGate.isActive() || focusHeld) return false
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener { }
                .build()
            val granted = manager.requestAudioFocus(request) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!granted) return false
            focusRequest = request
            focusHeld = true
        } else {
            @Suppress("DEPRECATION")
            val granted = manager.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!granted) return false
            focusHeld = true
        }
        return true
    }

    /** Only release focus this player actually obtained; the round gate owns its own. */
    private fun abandonFocus(context: Context) {
        if (!focusHeld) return
        focusHeld = false
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { manager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(null)
        }
    }
}
