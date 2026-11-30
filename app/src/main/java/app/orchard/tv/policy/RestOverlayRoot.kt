package app.orchard.tv.policy

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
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
import app.orchard.tv.ui.policy.QuizOverlayRoundHost
import com.planyourtv.policy.LockReason
import com.planyourtv.policy.PolicyMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The composed root of the guard overlay. One window, two faces:
 *
 *  - REST: the rest countdown, huge, centered; OK is consumed by the object's key
 *    filter (pause playback), nothing here is focusable.
 *  - QUIZ: while a quiz session is running or settling, the full challenge faces
 *    render over the veil, the same composed tree the desktop entry shows.
 *
 * The mode is read from the live states, so one window flips between faces without
 * being rebuilt: a round starting under the rest simply covers the veil.
 */
@Composable
fun RestOverlayRoot() {
    val policy by PolicyModeCoordinator.state.collectAsState()
    val quizState by QuizRuntime.state.collectAsState()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle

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

    // The guard filter hands keys to the window while the round faces are up, and the
    // window follows the face's focus need (quiz focusable, rest NOT_FOCUSABLE).
    SideEffect {
        RestQuizOverlay.quizActive = inRound
        RestQuizOverlay.onFocusableChanged?.invoke(inRound)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0x99101827), Color(0x9903060C)))),
        contentAlignment = Alignment.Center,
    ) {
        if (inRound || quizRequest != null) {
            QuizOverlayRoundHost(
                onFinished = {
                    QuizRuntime.refresh()
                    OverlayQuizRequest.close()
                },
            )
        } else if (resting) {
            RestCountdownFace(seconds = policy.restRemainingSeconds)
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
