package app.orchard.tv.policy

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import app.orchard.tv.quiz.QuizChallenge
import app.orchard.tv.quiz.QuizRuntime
import com.planyourtv.policy.LockReason
import com.planyourtv.policy.PolicyMode
import com.planyourtv.policy.PolicyUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * A floating rest card for the child guard, shown while a rule session's rest is running
 * (LockReason.RESTING). The firmware kills background apps on every foreground switch, so
 * rest must not pull the video app off the screen the way the lock screen did: the card
 * floats over whatever is in front instead.
 *
 * Two phases in one window:
 *  - Countdown: a big card with the rest countdown and an "answer to skip ahead" hint. The
 *    window is NOT_FOCUSABLE, so the remote keeps driving the app behind it; the guard's key
 *    filter routes OK here.
 *  - Quiz: the child pressed OK. The window takes focus and drives one quiz round through
 *    the same [QuizChallenge] engine the lock screen uses — question, options, feedback,
 *    summary. A round finished while still resting parks its earned seconds as a pending
 *    reward (see [QuizChallenge]); the rest itself runs out on its own clock.
 *
 * Modeled on [PolicyCountdownOverlay]: attached to the HomeGuardService token, so the
 * SYSTEM_ALERT_WINDOW permission does not matter; TYPE_ACCESSIBILITY_OVERLAY draws over
 * third-party apps on this firmware.
 */
object RestQuizOverlay {
    private const val TAG = "RestQuizCard"
    private const val CARD_WIDTH_DP = 560
    private const val CARD_HEIGHT_DP = 400

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var service: AccessibilityService? = null
    private var windowManager: WindowManager? = null
    private var cardView: RestCardView? = null
    private var windowFocused = false
    private var receiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            evaluate(PolicyModeCoordinator.state.value)
        }
    }

    /** Shown right now, in the countdown phase (the quiz phase owns the keys itself). */
    @Volatile
    var showing = false
        private set

    /** The guard's key filter asks here first while the card is up. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!showing) return false
        val view = cardView ?: return false
        return view.onKey(event)
    }

    /** Called once HomeGuardService is connected. */
    fun attach(service: AccessibilityService) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) {
            Log.i(TAG, "overlay not supported on API ${Build.VERSION.SDK_INT}")
            return
        }
        if (this.service === service && cardView != null) return
        Log.i(TAG, "attach")
        detach()
        this.service = service
        windowManager = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        registerScreenReceiver(service)
        scope.launch {
            PolicyModeCoordinator.state.collect { evaluate(it) }
        }
        evaluate(PolicyModeCoordinator.state.value)
    }

    /** Called when HomeGuardService is destroyed or unbound. */
    fun detach() {
        Log.i(TAG, "detach")
        scope.cancel()
        unregisterScreenReceiver()
        removeWindow()
        windowManager = null
        service = null
    }

    private fun registerScreenReceiver(service: AccessibilityService) {
        if (receiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ContextCompat.registerReceiver(
                service, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!receiverRegistered) return
        val current = service ?: return
        runCatching { current.unregisterReceiver(screenReceiver) }
        receiverRegistered = false
    }

    private fun evaluate(state: PolicyUiState) {
        val service = service ?: return
        val interactive = (service.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isInteractive ?: true
        val resting = state.mode != PolicyMode.NONE &&
            state.lockReason == LockReason.RESTING &&
            state.restRemainingSeconds > 0L &&
            interactive
        val view = cardView
        when {
            resting && view == null -> addWindow(state)
            resting && view != null -> view.updateRest(state.restRemainingSeconds)
            !resting && view != null -> removeWindow()
        }
    }

    private fun addWindow(state: PolicyUiState) {
        val service = service ?: return
        val windowManager = windowManager ?: return
        val context = service
        val size = cardSize(context)
        val view = RestCardView(context)
        view.updateRest(state.restRemainingSeconds)
        view.onQuizRoundDone = { removeWindow() }
        val params = WindowManager.LayoutParams(
            size.first, size.second,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
        }
        val added = runCatching { windowManager.addView(view, params) }
        added.onFailure {
            Log.w(TAG, "addView failed", it)
            return
        }
        cardView = view
        showing = true
        Log.i(TAG, "rest card shown")
    }

    private fun removeWindow() {
        val view = cardView ?: return
        cardView = null
        showing = false
        windowFocused = false
        runCatching { windowManager?.removeView(view) }
            .onFailure { Log.w(TAG, "removeView failed", it) }
        Log.i(TAG, "rest card removed")
    }

    private fun cardSize(context: Context): Pair<Int, Int> {
        val w = dp(context, CARD_WIDTH_DP)
        val h = dp(context, CARD_HEIGHT_DP)
        return w to h
    }

    private fun dp(context: Context, value: Int): Int =
        android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_DIP, value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()
}
