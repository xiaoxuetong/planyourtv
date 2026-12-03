package app.orchard.tv.policy

import android.accessibilityservice.AccessibilityService
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.util.Log
import app.orchard.tv.system.DiagLog
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.planyourtv.policy.LockReason
import com.planyourtv.policy.PolicyMode
import com.planyourtv.policy.PolicyUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The child-guard overlay, in the two faces the child meets without ever leaving the app
 * in front (this firmware kills background apps on every foreground switch):
 *
 *  - REST: a translucent fullscreen veil with the rest countdown, window NOT focusable.
 *    OK pauses the playback under it; the rest cannot be exited and keeps its own clock.
 *    When it runs out the window goes away and the video app is still in front.
 *  - QUIZ: the full quiz-challenge round — the same composed faces the desktop's quiz
 *    entry shows (start/levels, question, feedback, report) — hosted here while the
 *    video stays under the veil. The window takes focus so Compose drives the D-pad.
 *
 * The guard's key filter hands keys to the window by making it focusable in the quiz
 * face; in the rest face the filter consumes OK itself to pause playback.
 */
object RestQuizOverlay {
    private const val TAG = "RestQuizCard"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var service: AccessibilityService? = null
    private var host: OverlayComposeHost? = null
    private var receiverRegistered = false
    private var collector: kotlinx.coroutines.Job? = null

    /** Set by the composed root: true while the quiz faces own the remote. */
    @Volatile
    var quizActive = false

    /**
     * The choice face dismissed the window on purpose: keep the state collector from
     * re-showing it until a new rest or request arrives.
     */
    @Volatile
    private var suppressed = false

    /** Shown right now, in either face. */
    @Volatile
    var showing = false
        private set

    /** Called by the composed root when the face (and so the needed focus) changes. */
    @Volatile
    var onFocusableChanged: ((Boolean) -> Unit)? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            evaluate(PolicyModeCoordinator.state.value)
        }
    }

    /**
     * The guard's key filter asks here first while the overlay is up. In the rest face
     * OK pauses the playback under the card and is consumed; everything else passes to
     * the app behind. In the quiz face every key is left for the focusable window.
     */
    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!showing) return false
        if (quizActive) return false
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            -> {
                LockAudioGate.pauseOthersNow(service ?: return false, "rest-card")
                true
            }
            else -> false
        }
    }

    /** Called once HomeGuardService is connected. */
    fun attach(service: AccessibilityService) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Log.i(TAG, "overlay not supported on API ${Build.VERSION.SDK_INT}")
            return
        }
        if (this.service === service && host != null) return
        Log.i(TAG, "attach")
        detach()
        this.service = service
        registerScreenReceiver(service)
        collector?.cancel()
        collector = scope.launch {
            // Either a rest (LockReason.RESTING) or a quiz request from the desktop puts
            // the window up; the composed root picks the face from the live states.
            kotlinx.coroutines.flow.combine(
                PolicyModeCoordinator.state,
                OverlayQuizRequest.request,
            ) { state, quizRequest ->
                state to quizRequest
            }.collect { (state, quizRequest) ->
                // The main state now emits only on real changes, but this fast path keeps the
                // common idle case free of the PowerManager lookup even when emissions land.
                val showingNow = showing
                val resting = state.mode != PolicyMode.NONE &&
                    state.lockReason == LockReason.RESTING &&
                    state.restRemainingSeconds > 0L
                val spent = state.mode != PolicyMode.NONE &&
                    state.lockReason == LockReason.SESSION_SPENT
                if (!(resting || spent || quizRequest != null) && !showingNow && suppressed) {
                    return@collect
                }
                val interactive = (service.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.isInteractive ?: true
                val restingNow = resting && interactive
                if (restingNow || spent || quizRequest != null) {
                    suppressed = false
                    show(service)
                } else if (!suppressed) {
                    hide()
                }
            }
        }
        evaluate(PolicyModeCoordinator.state.value)
    }

    /** Called when HomeGuardService is destroyed or unbound. */
    fun detach() {
        Log.i(TAG, "detach")
        collector?.cancel()
        collector = null
        unregisterScreenReceiver()
        host?.destroy()
        host = null
        showing = false
        quizActive = false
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
        val spent = state.mode != PolicyMode.NONE &&
            state.lockReason == LockReason.SESSION_SPENT
        if (resting || spent || OverlayQuizRequest.request.value != null) {
            suppressed = false
            show(service)
        } else if (!suppressed) {
            hide()
        }
    }

    private fun show(service: AccessibilityService) {
        val host = this.host ?: OverlayComposeHost(service).also { this.host = it }
        showing = true
        // The quiz faces need window focus (Compose's D-pad walk); the rest face keeps
        // the remote with the app underneath and the filter only eats its OK. The face
        // flips inside the window, so the root reports the needed focus back here.
        onFocusableChanged = { focusable ->
            host.show({ RestOverlayRoot() }, focusable = focusable)
        }
        host.show({ RestOverlayRoot() }, focusable = quizActive)
        DiagLog.i("overlay shown")
    }

    private fun hide() {
        if (!showing && host == null) return
        showing = false
        quizActive = false
        app.orchard.tv.ui.policy.QuizSfx.release()
        host?.hide()
        // Once per real transition, not once per state emission: the collector runs on every
        // publish while the child watches, and a hidden overlay hid nothing after the first.
        DiagLog.i("overlay hidden")
    }

    /**
     * The choice face's explicit dismiss (Back / 返回首页 / a started session): tear the
     * window down now, regardless of what the live states would show again.
     */
    fun hideNow() {
        suppressed = true
        hide()
    }

    /** 返回首页 from the choice face: hide the window, then front the lock desktop. */
    fun bringLockHome() {
        hideNow()
        service?.let { svc ->
            if (svc is app.orchard.tv.guard.HomeGuardService) svc.goHomeFromOverlay()
        }
    }

    /**
     * 退出 from the spent-choice face: just go home. The desktop in front ends the
     * spent-choice state through the runtime's own foreground evaluation (the video app
     * no longer sits under the card), no force-stop needed — the unspent budget was
     * already refunded when the session ended, so nothing is lost by leaving the app
     * alive in the background.
     */
    fun exitForegroundApp() {
        val svc = service ?: return
        hideNow()
        svc.let { guard ->
            if (guard is app.orchard.tv.guard.HomeGuardService) guard.goHomeFromOverlay()
        }
    }

    /**
     * The foreground app the child is watching right now (its own package excluded), for the
     * spend-and-resume path: the watch button must reopen the very app under the veil.
     */
    fun currentForegroundApp(): String? = service?.let { svc ->
        currentForegroundPackage(svc)?.takeIf { it != svc.applicationContext.packageName }
    }

    /** The last foreground package usage stats saw, or null when nothing was seen. */
    private fun currentForegroundPackage(context: Context): String? = runCatching {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 5_000L, now)
        val event = UsageEvents.Event()
        var last: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            @Suppress("DEPRECATION")
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND &&
                event.packageName != null
            ) {
                last = event.packageName
            }
        }
        last
    }.getOrNull()
}
