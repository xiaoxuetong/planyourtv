package app.orchard.tv.policy

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.orchard.tv.quiz.QuizChallenge
import app.orchard.tv.quiz.QuizRecovery
import app.orchard.tv.quiz.QuizRuntime
import app.orchard.tv.quiz.QuizLaunchTarget
import app.orchard.tv.ui.policy.LockButton
import app.orchard.tv.ui.policy.QuizOverlayRoundHost
import app.orchard.tv.ui.policy.linearDpadFocus
import com.planyourtv.policy.LockReason
import com.planyourtv.policy.PolicyMode
import com.planyourtv.policy.PolicyUiState
import com.planyourtv.policy.SessionStartResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The composed root of the guard overlay. One window, three faces:
 *
 *  - REST: the rest countdown, huge, centered; OK is consumed by the object's key
 *    filter (pause playback), nothing here is focusable.
 *  - QUIZ: while a quiz session is running or settling, the full challenge faces
 *    render over the veil, the same composed tree the desktop entry shows.
 *  - CHOICE: the budget is spent (the rest just ended, or a short session ran out
 *    with no rest) — 时间用完 + 继续观看 / 答题闯关 / 退出, focusable. Watching
 *    needs a parked balance; without one only a quiz round or leaving works.
 *
 * The mode is read from the live states, so one window flips between faces without
 * being rebuilt: a round starting under the rest simply covers the veil.
 */
/**
 * The overlay window has no Activity behind it, so the composed faces' BackHandlers would
 * crash on the missing LocalOnBackPressedDispatcherOwner (the settle-time field crash).
 * This owner answers the local with a dispatcher whose callbacks are never invoked by a
 * key event — the overlay's key filter consumes Back itself — it exists only so the faces
 * compose safely.
 */
private class OverlayBackOwner(
    override val lifecycle: Lifecycle,
) : OnBackPressedDispatcherOwner {
    override val onBackPressedDispatcher = OnBackPressedDispatcher()
}

@Composable
fun RestOverlayRoot() {
    val policy by PolicyModeCoordinator.state.collectAsState()
    val quizState by QuizRuntime.state.collectAsState()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    CompositionLocalProvider(
        androidx.activity.compose.LocalOnBackPressedDispatcherOwner provides
            OverlayBackOwner(lifecycle),
    ) {
        OverlayRootBody(policy, quizState, context, lifecycle)
    }
}

@Composable
private fun OverlayRootBody(
    policy: PolicyUiState,
    quizState: QuizRuntime.UiState,
    context: Context,
    lifecycle: Lifecycle,
) {

    // The playback pause for the whole overlay follows the same chain as the quiz
    // round: focus held for the overlay's life + other sessions paused every tick.
    DisposableEffect(lifecycle, context) {
        var held = false
        fun hold() {
            if (!held) {
                QuizAudioGate.acquire(context)
                held = true
            }
        }

        fun release() {
            if (held) {
                QuizAudioGate.release()
                held = false
            }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> hold()
                Lifecycle.Event.ON_STOP -> release()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) hold()
        onDispose {
            lifecycle.removeObserver(observer)
            release()
        }
    }

    // Recover an interrupted round before choosing the face, exactly like the
    // desktop entry does on open.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            QuizRecovery.reconcile()
            QuizRuntime.refresh()
        }
    }

    val resting = policy.mode != PolicyMode.NONE &&
        policy.lockReason == LockReason.RESTING &&
        policy.restRemainingSeconds > 0L
    // The budget is spent: the rest just ended, or a short session ran out with no
    // rest. The runtime publishes SESSION_SPENT while the video app stays in front,
    // so the choice face rides the state — no countdown-crossing race to arm it.
    val spent = policy.mode != PolicyMode.NONE &&
        policy.lockReason == LockReason.SESSION_SPENT
    val quizRequest by OverlayQuizRequest.request.collectAsState()
    val sessionState = quizState.sessionState
    val inRound = sessionState == "running" || sessionState == "settling" ||
        sessionState == "starting"

    // A desktop quiz entry arms the round here: the same start the desktop's
    // PolicyQuizScreen ran, with the launch target from the request.
    LaunchedEffect(quizRequest) {
        val req = quizRequest ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            QuizRecovery.reconcile()
            QuizRuntime.refresh()
        }
        val levels = QuizRuntime.state.value.answerLevels
        when (val result = QuizChallenge.start(levelId = levels.firstOrNull()?.id)) {
            is QuizChallenge.BeginResult.Rejected ->
                OverlayQuizRequest.refuse(result.code)
            QuizChallenge.BeginResult.Started -> Unit
        }
    }

    // The guard filter hands keys to the window while the round or choice faces are up
    // (both focusable); the rest face keeps the remote with the app underneath.
    val choiceFace = spent && !inRound && quizRequest == null
    SideEffect {
        RestQuizOverlay.quizActive = inRound || choiceFace
        RestQuizOverlay.onFocusableChanged?.invoke(inRound || choiceFace)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // Near-opaque black: the video must not read through the quiz and rest
            // faces (the child would watch through the round), so only a hint of the
            // app underneath stays visible.
            .background(Color(0xE606060C)),
        contentAlignment = Alignment.Center,
    ) {
        if (inRound || quizRequest != null) {
            QuizOverlayRoundHost(
                targetPackage = quizRequest?.targetPackage,
                onFinished = {
                    QuizRuntime.refresh()
                    OverlayQuizRequest.close()
                },
            )
        } else if (choiceFace) {
            RestDoneChoiceFace(
                onStartQuiz = { OverlayQuizRequest.open(null) },
            )
        } else if (resting) {
            RestCountdownFace(seconds = policy.restRemainingSeconds)
        }
    }
}

/**
 * The budget is spent: three moves. 继续观看 spends the parked quiz balance (a fresh
 * balance restarts the session; with an empty balance the button is disabled — the child
 * must earn time first), 答题闯关 opens the quiz round in this same window, 退出 ends
 * the video app in front and returns the lock desktop to the front. The state collector
 * keeps this window up while the runtime holds SESSION_SPENT, so no local dismiss flag
 * is needed.
 */
@Composable
private fun RestDoneChoiceFace(
    onStartQuiz: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var balanceSeconds by remember {
        mutableStateOf(PolicyModeCoordinator.parkedQuizRewardSeconds())
    }
    val watchFocus = remember { FocusRequester() }
    val quizFocus = remember { FocusRequester() }
    val exitFocus = remember { FocusRequester() }
    val hasBalance = balanceSeconds > 0L
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { watchFocus.requestFocus() }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        BasicText(
            text = "时间用完了",
            style = TextStyle(
                color = Color.White,
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
            ),
        )
        Spacer(Modifier.height(12.dp))
        BasicText(
            text = if (hasBalance) {
                "积攒时长 %d 分钟".format(balanceSeconds / 60)
            } else {
                "答题可以积攒新的观看时长"
            },
            style = TextStyle(color = Color.White.copy(alpha = 0.75f), fontSize = 20.sp),
        )
        Spacer(Modifier.height(24.dp))
        Row {
            LockButton(
                label = "继续观看",
                onClick = {
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            // Spending resumes the very app under the veil: confirm it as the
                            // launch target before the session starts, so the gate opens it.
                            QuizLaunchTarget.confirm(RestQuizOverlay.currentForegroundApp())
                            PolicyModeCoordinator.spendParkedQuizReward()
                        }
                        when (result) {
                            is SessionStartResult.Started -> {
                                // The session is real: release the window, the child keeps
                                // the video app with the remote.
                                RestQuizOverlay.hideNow()
                            }
                            is SessionStartResult.Rejected -> {
                                QuizLaunchTarget.clear()
                                balanceSeconds = PolicyModeCoordinator.parkedQuizRewardSeconds()
                                message = "暂时不能继续观看"
                            }
                            SessionStartResult.Pending -> Unit
                        }
                    }
                },
                width = 180.dp,
                focusRequester = watchFocus,
                primary = true,
                enabled = hasBalance,
                onKey = linearDpadFocus(next = quizFocus),
            )
            Spacer(Modifier.width(16.dp))
            LockButton(
                label = "答题闯关",
                onClick = onStartQuiz,
                width = 180.dp,
                focusRequester = quizFocus,
                onKey = linearDpadFocus(previous = watchFocus, next = exitFocus),
            )
            Spacer(Modifier.width(16.dp))
            LockButton(
                label = "退出",
                onClick = {
                    // The child chose to leave: close the video app in front and front
                    // the lock desktop. The spent state clears with the desktop lock.
                    RestQuizOverlay.exitForegroundApp()
                },
                width = 180.dp,
                focusRequester = exitFocus,
                onKey = linearDpadFocus(previous = quizFocus),
            )
        }
        if (message.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            BasicText(
                text = message,
                style = TextStyle(color = Color(0xFFFFB74D), fontSize = 18.sp),
            )
        }
    }
}

@Composable
private fun RestCountdownFace(seconds: Long) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        BasicText(
            text = "%d:%02d".format(seconds / 60, seconds % 60),
            style = TextStyle(
                color = Color.White,
                fontSize = 88.sp,
                fontWeight = FontWeight.Bold,
            ),
        )
        Spacer(Modifier.height(18.dp))
        BasicText(
            text = "护眼休息中 · 按 OK 暂停播放",
            style = TextStyle(color = Color.White.copy(alpha = 0.78f), fontSize = 22.sp),
        )
    }
}
