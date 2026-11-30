package app.orchard.tv.policy

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import app.orchard.tv.policy.QuizAudioGate
import app.orchard.tv.policy.LockAudioGate
import app.orchard.tv.quiz.QuizChallenge
import app.orchard.tv.quiz.QuizRuntime
import app.orchard.tv.quiz.QuizSpeechPlayer
import app.orchard.tv.ui.policy.QuizSfx
import app.orchard.tv.system.Sounds
import com.planyourtv.policy.PolicyVoiceBus
import com.planyourtv.policy.PolicyVoiceCue
import com.planyourtv.policy.quiz.QuizSessionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The rest card's own drawing. Four phases in one view, driven by the guard's key filter
 * (the window is not focusable in the countdown phase, so Android focus navigation never
 * runs here — the phase state machine consumes raw key codes):
 *
 *  REST   — big countdown ring, an OK hint for the quiz entry.
 *  QUIZ   — one question with its options; up/down moves the selection, OK submits.
 *  FEED   — the last answer's verdict; OK goes on (next question, or the summary).
 *  DONE   — the round's outcome: earned seconds parked for after the rest, or failed.
 *
 * All quiz work runs through [QuizChallenge], the same engine the lock screen drives; this
 * view only renders its state. Everything is read off [QuizRuntime.state] so a process
 * restart mid-round rehydrates without extra bookkeeping.
 */
internal class RestCardView(context: Context) : View(context) {

    enum class Phase { REST, QUIZ, FEED, DONE }

    /** The parent overlay tears the window down when the round ends outside a rest. */
    var onQuizRoundDone: (() -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null

    private var phase = Phase.REST
    private var restRemaining = 0L
    private var selectedIndex = 0
    private var quizStarted = false
    private var startError: String? = null
    private var lastCorrect = false
    private var lastExplanation = ""
    private var parkedSeconds = 0
    private var doneFailedCode: String? = null
    private var nowMs = System.currentTimeMillis()

    private val quizState get() = QuizRuntime.state.value
    private val session get() = quizState.session
    private val run get() = session?.run
    private val currentItem get() = session?.items?.getOrNull(run?.index ?: 0)

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(216, 10, 16, 30)
        style = Paint.Style.FILL
    }
    private val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(244, 18, 26, 44)
        style = Paint.Style.FILL
    }
    private val ringTrack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringProgress = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 196, 64)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(34f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 235, 240, 248)
        textSize = sp(20f)
    }
    private val optionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 240, 244, 252)
        textSize = sp(22f)
    }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 120, 130, 150)
        textSize = sp(20f)
    }
    private val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(40, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val boxSelected = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 196, 64)
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
    }
    private val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(80, 200, 120)
        style = Paint.Style.FILL
    }
    private val wrong = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(235, 90, 80)
        style = Paint.Style.FILL
    }

    init {
        startTicker()
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            // The rest began over the video app: hold the quiz audio gate for the whole
            // card's life, so players that follow focus pause and players that ignore it
            // are paused again every tick (same chain the lock screen round uses).
            QuizAudioGate.acquire(context)
            while (true) {
                nowMs = System.currentTimeMillis()
                if (phase == Phase.QUIZ) {
                    // The question deadline is the engine's; a timeout is submitted like an answer.
                    val deadline = run?.deadlineAt ?: 0L
                    if (deadline in 1..nowMs && session?.status == QuizSessionStatus.RUNNING &&
                        run?.feedbackOpen != true
                    ) {
                        submit(timedOut = true)
                    }
                }
                invalidate()
                delay(500)
            }
        }
    }

    fun updateRest(seconds: Long) {
        restRemaining = seconds
        if (phase == Phase.REST) invalidate()
    }

    /** The overlay switched the window to focusable: the quiz phase may begin. */
    fun requestFocusMode() {
        if (phase != Phase.REST) return
        scope.launch {
            val levels = quizState.answerLevels
            val levelId = levels.firstOrNull()?.id
            val result = QuizChallenge.start(levelId = levelId)
            when (result) {
                is QuizChallenge.BeginResult.Started -> {
                    quizStarted = true
                    startError = null
                    selectedIndex = 0
                    phase = Phase.QUIZ
                    QuizSfx.install(context)
                    PolicyVoiceBus.emit(PolicyVoiceCue.QUIZ_START)
                    speakCurrentQuestion()
                }
                is QuizChallenge.BeginResult.Rejected -> {
                    startError = result.code
                    phase = Phase.DONE
                    doneFailedCode = result.code
                }
            }
            invalidate()
        }
    }

    private fun speakCurrentQuestion() {
        val item = currentItem ?: return
        QuizSpeechPlayer.speakQuestion(context, item)
    }

    /** Raw key handling routed by the guard's filter. True when the key was consumed. */
    fun onKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        return when (phase) {
            // OK pauses the playback under the card (the same chain the lock
            // screen uses); the rest keeps running and cannot be exited.
            Phase.REST -> when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    LockAudioGate.pauseOthersNow(context, "rest-card")
                    true
                }
                else -> false
            }
            Phase.QUIZ -> when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { moveSelection(-1); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { moveSelection(1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> { submit(false); true }
                else -> false
            }
            Phase.FEED -> when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    closeFeedback()
                    true
                }
                else -> false
            }
            Phase.DONE -> when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BACK,
                -> {
                    // The rest is still running: go back to the countdown face instead of
                    // tearing the window down (evaluate would immediately put it back).
                    phase = Phase.REST
                    quizStarted = false
                    invalidate()
                    true
                }
                else -> false
            }
        }
    }

    /** The overlay's focusable window is up: run the same entry the OK press would. */
    fun beginQuizPhase() {
        requestFocusMode()
    }

    private fun moveSelection(delta: Int) {
        val item = currentItem ?: return
        if (run?.feedbackOpen == true) return
        val count = item.options.size
        if (count <= 0) return
        selectedIndex = ((selectedIndex + delta) % count + count) % count
        Sounds.focusMoved()
        QuizSpeechPlayer.stop()
        invalidate()
    }

    private fun submit(timedOut: Boolean) {
        val item = currentItem ?: return
        val chosen = if (timedOut) null else selectedIndex
        scope.launch {
            val outcome = QuizChallenge.answer(chosen, timedOut, System.currentTimeMillis())
            if (outcome is QuizChallenge.AnswerOutcome.Answered) {
                lastCorrect = chosen == item.answerIndex
                lastExplanation = item.explanation
                phase = Phase.FEED
                // Same audio chain the lock screen quiz uses: the short game sound under
                // the voice line, then TTS reads the wrong answer's explanation.
                announceAnswer(lastCorrect, timedOut)
                if (!lastCorrect) QuizSpeechPlayer.speakAnswer(context, item)
                invalidate()
            }
        }
    }

    private fun announceAnswer(correct: Boolean, timedOut: Boolean) {
        when {
            timedOut -> {
                QuizSfx.play(QuizSfx.Event.TIMEOUT)
                PolicyVoiceBus.emit(PolicyVoiceCue.QUIZ_TIMEOUT)
            }
            correct -> {
                QuizSfx.play(QuizSfx.Event.CORRECT)
                PolicyVoiceBus.emit(PolicyVoiceCue.QUIZ_CORRECT)
            }
            else -> {
                QuizSfx.play(QuizSfx.Event.WRONG)
                PolicyVoiceBus.emit(PolicyVoiceCue.QUIZ_WRONG)
            }
        }
    }

    private fun closeFeedback() {
        scope.launch {
            val outcome = QuizChallenge.closeFeedback()
            when (outcome) {
                is QuizChallenge.FeedbackOutcome.Resumed -> {
                    selectedIndex = 0
                    phase = Phase.QUIZ
                    speakCurrentQuestion()
                }
                is QuizChallenge.FeedbackOutcome.Finished -> {
                    // The round is over: park or start per the guard state. review() knows
                    // which; here the rest is still running, so expect Parked.
                    QuizSfx.play(QuizSfx.Event.SETTLE)
                    PolicyVoiceBus.emit(PolicyVoiceCue.QUIZ_SETTLE)
                    val review = QuizChallenge.completeReview(targetPackage = null)
                    when (review) {
                        is QuizChallenge.ReviewOutcome.Parked -> {
                            parkedSeconds = review.seconds
                            phase = Phase.DONE
                        }
                        is QuizChallenge.ReviewOutcome.Started -> {
                            onQuizRoundDone?.invoke()
                            return@launch
                        }
                        else -> {
                            doneFailedCode = review.logLabel()
                            phase = Phase.DONE
                        }
                    }
                }
                is QuizChallenge.FeedbackOutcome.Failed -> {
                    doneFailedCode = outcome.code
                    phase = Phase.DONE
                }
                QuizChallenge.FeedbackOutcome.Resumed -> Unit
            }
            invalidate()
        }
    }

    private fun releaseFocus() {
        // Nothing to free explicitly; removing the window returns the focus.
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawColor(Color.TRANSPARENT)
        // A dim veil behind the card, so the video under it reads as paused.
        canvas.drawRect(0f, 0f, w, h, bg)
        val margin = dp(28f)
        val radius = dp(24f)
        val rect = RectF(margin, margin, w - margin, h - margin)
        canvas.drawRoundRect(rect, radius, radius, cardBg)
        when (phase) {
            Phase.REST -> drawRest(canvas, rect)
            Phase.QUIZ -> drawQuiz(canvas, rect)
            Phase.FEED -> drawFeedback(canvas, rect)
            Phase.DONE -> drawDone(canvas, rect)
        }
    }

    private fun drawRest(canvas: Canvas, rect: RectF) {
        val cx = rect.centerX()
        val top = rect.top + dp(36f)
        val ringRadius = dp(74f)
        val stroke = dp(10f)
        ringTrack.strokeWidth = stroke
        ringProgress.strokeWidth = stroke
        val total = (restRemaining.coerceAtLeast(1L)).toFloat()
        canvas.drawCircle(cx, top + ringRadius, ringRadius, ringTrack)
        canvas.drawArc(
            cx - ringRadius, top, cx + ringRadius, top + ringRadius * 2,
            -90f, -360f * (restRemaining.toFloat() / (restRemaining + 1).coerceAtLeast(2)),
            false, ringProgress,
        )
        val text = String.format(Locale.US, "%d:%02d", restRemaining / 60, restRemaining % 60)
        drawCentered(canvas, text, titlePaint, cx, top + ringRadius)
        val hintY = top + ringRadius * 2 + dp(48f)
        drawCentered(canvas, "护眼休息中 · 按 OK 暂停播放", bodyPaint, cx, hintY)
        // A card with a reward parked answers nothing; the rest itself runs
        // to zero and the close button below is the only exit.
        if (parkedSeconds > 0) {
            drawCentered(
                canvas, "已存 ${parkedSeconds / 60} 分钟奖励，休息结束后可用",
                dimPaint, cx, hintY + dp(40f),
            )
        }
    }

    private fun drawQuiz(canvas: Canvas, rect: RectF) {
        val item = currentItem
        if (item == null || run == null) {
            drawCentered(canvas, "题目加载中…", bodyPaint, rect.centerX(), rect.centerY())
            return
        }
        val left = rect.left + dp(32f)
        val right = rect.right - dp(32f)
        var y = rect.top + dp(40f)
        val progress = "${(run!!.index) + 1}/${session?.items?.size ?: 0}  ·  已得 ${run!!.earnedSeconds / 60} 分钟"
        canvas.drawText(progress, left, y, dimPaint)
        y += dp(52f)
        drawWrapped(canvas, item.prompt, titlePaint, left, right, y)
        y += dp(64f) + wrappedLines(item.prompt, titlePaint, right - left) * sp(34f)
        item.options.forEachIndexed { index, option ->
            val boxTop = y - dp(26f)
            val boxBottom = y + dp(26f)
            val box = RectF(left, boxTop, right, boxBottom)
            canvas.drawRoundRect(box, dp(12f), dp(12f), boxFill)
            if (index == selectedIndex) canvas.drawRoundRect(box, dp(12f), dp(12f), boxSelected)
            canvas.drawText("${'A' + index}. $option", left + dp(20f), y + sp(8f), optionPaint)
            y = boxBottom + dp(16f)
        }
    }

    private fun drawFeedback(canvas: Canvas, rect: RectF) {
        val cx = rect.centerX()
        val dot = dp(14f)
        canvas.drawCircle(cx, rect.top + dp(70f), dot, if (lastCorrect) accent else wrong)
        val title = if (lastCorrect) "答对了!" else "答错了"
        drawCentered(canvas, title, titlePaint, cx, rect.top + dp(140f))
        if (lastExplanation.isNotBlank()) {
            drawWrapped(canvas, lastExplanation, bodyPaint, rect.left + dp(32f),
                rect.right - dp(32f), rect.top + dp(200f))
        }
        drawCentered(canvas, "按 OK 继续", dimPaint, cx, rect.bottom - dp(36f))
    }

    private fun drawDone(canvas: Canvas, rect: RectF) {
        val cx = rect.centerX()
        if (parkedSeconds > 0) {
            val minutes = (parkedSeconds + 59) / 60
            drawCentered(canvas, "本关完成", titlePaint, cx, rect.centerY() - dp(40f))
            drawCentered(canvas, "奖励 $minutes 分钟已存好", bodyPaint, cx, rect.centerY() + dp(10f))
            drawCentered(canvas, "休息结束后自动使用", dimPaint, cx, rect.centerY() + dp(52f))
            drawCentered(canvas, "按 OK 返回休息倒计时", dimPaint, cx, rect.bottom - dp(36f))
        } else {
            drawCentered(canvas, "本关没有可用的奖励", bodyPaint, cx, rect.centerY() - dp(20f))
            drawCentered(canvas, doneFailedCode ?: "", dimPaint, cx, rect.centerY() + dp(20f))
            drawCentered(canvas, "按 OK 返回休息倒计时", dimPaint, cx, rect.bottom - dp(36f))
        }
    }

    private fun drawCentered(canvas: Canvas, text: String, paint: Paint, cx: Float, y: Float) {
        val width = paint.measureText(text)
        canvas.drawText(text, cx - width / 2f, y, paint)
    }

    private fun wrappedLines(text: String, paint: Paint, maxWidth: Float): Int {
        if (maxWidth <= 0) return 1
        var lines = 1
        var x = 0f
        text.forEach { ch ->
            val charWidth = paint.measureText(ch.toString())
            if (x + charWidth > maxWidth) { lines++; x = charWidth } else x += charWidth
        }
        return lines
    }

    private fun drawWrapped(canvas: Canvas, text: String, paint: Paint, left: Float, right: Float, startY: Float) {
        val maxWidth = right - left
        var line = StringBuilder()
        var y = startY
        text.forEach { ch ->
            val candidate = line.toString() + ch
            if (paint.measureText(candidate) > maxWidth && line.isNotEmpty()) {
                canvas.drawText(line.toString(), left, y, paint)
                y += paint.textSize * 1.35f
                line = StringBuilder()
            }
            line.append(ch)
        }
        if (line.isNotEmpty()) canvas.drawText(line.toString(), left, y, paint)
    }

    private fun dp(value: Float): Float =
        android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics,
        )

    private fun sp(value: Float): Float =
        android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics,
        )

    override fun onDetachedFromWindow() {
        ticker?.cancel()
        QuizSpeechPlayer.stop()
        QuizAudioGate.release()
        super.onDetachedFromWindow()
    }
}
