// Rewrites the overlay round host section at the end of PolicyQuizScreen.kt.
const fs = require("fs");
const PATH = "D:/myws/tvhelp/planyourtv/app/src/main/java/app/orchard/tv/ui/policy/PolicyQuizScreen.kt";
const MARKER = "// ---------------------------------------------------------------------------";

const NEW = `// ---------------------------------------------------------------------------
// Overlay round host (2026-11-30): the full quiz round, composed inside the
// guard's accessibility overlay instead of the desktop. Same faces, same key
// flow; the exit gate and settlement differ (see QuizChallenge's immersive
// extensions) and Back is routed by the overlay host, not a BackHandler.
// ---------------------------------------------------------------------------

@Composable
internal fun QuizOverlayRoundHost(onFinished: () -> Unit) {
    val state by QuizRuntime.state.collectAsState()
    val context = LocalContext.current
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    var confirmExit by remember { mutableStateOf(false) }
    var reward by remember { mutableStateOf<QuizReward?>(null) }
    var errorFace by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // The overlay round owns the speakers exactly like the desktop round does.
    DisposableEffect(lifecycle, context) {
        QuizSfx.install(context)
        QuizAudioGate.acquire(context)
        onDispose {
            QuizAudioGate.release()
            QuizSfx.release()
            QuizSpeechPlayer.stop()
        }
    }

    val session = state.session

    when {
        errorFace != null -> {
            QuizFeedbackRecovery {
                QuizSpeechPlayer.stop()
                QuizChallenge.abandon()
                onFinished()
            }
        }
        session == null -> onFinished()
        session.status == QuizSessionStatus.SETTLING ||
            session.status == QuizSessionStatus.STARTING -> QuizOverlayReview(
            session = session,
            onComplete = onFinished,
        )
        session.status == QuizSessionStatus.RUNNING -> {
            if (session.run?.feedbackOpen == true) {
                val submission = session.run.submissions.lastOrNull()
                val answeredItem = submission?.let { sub ->
                    session.items.firstOrNull { it.questionId == sub.questionId }
                }
                if (submission != null && answeredItem != null) {
                    if (submission.correct) {
                        // Correct answers skip the feedback page, exactly like the
                        // desktop round: flash the reward, close the feedback at once.
                        val minutes = QuizScoring.rewardMinutes(
                            answeredItem.difficulty,
                            session.config,
                        )
                        LaunchedEffect(submission.answeredAt) {
                            reward = QuizReward(
                                answeredAt = submission.answeredAt,
                                minutes = minutes,
                            )
                            QuizSfx.play(QuizSfx.Event.CORRECT)
                            PolicyVoiceBus.emit(PolicyVoiceCue.QUIZ_CORRECT)
                            QuizChallenge.closeFeedback()
                        }
                    } else {
                        QuizOverlayFeedback(submission, answeredItem, session)
                    }
                } else {
                    QuizChallenge.abandon()
                    onFinished()
                }
            } else {
                val item = session.items.getOrNull(session.run?.index ?: 0)
                if (item == null) {
                    QuizChallenge.abandon()
                    onFinished()
                } else {
                    QuizOverlayQuestion(item, session, onAskExit = { confirmExit = true })
                }
            }
        }
        else -> onFinished()
    }

    reward?.let { burst ->
        QuizRewardBurst(burst, onDone = { reward = null })
    }

    if (confirmExit) {
        QuizExitConfirm(
            onCancel = { confirmExit = false },
            onConfirm = {
                confirmExit = false
                QuizSpeechPlayer.stop()
                // The child's exit settles the round as it stands; completeReview
                // starts the earned session (or parks it during a rest) itself.
                scope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        QuizChallenge.completeReview(targetPackage = null)
                    }
                    onFinished()
                }
            },
        )
    }
}

/**
 * The overlay's question face: the same composed body as the desktop's
 * [QuizQuestionPage], with the exit button gated by the immersive minimum.
 * The exit press opens the desktop's own confirm dialog rendering here.
 */
@Composable
private fun QuizOverlayQuestion(
    item: QuizItem,
    session: QuizSession,
    onAskExit: () -> Unit,
) {
    val config = session.config
    val run = session.run ?: return
    val canExit = QuizChallenge.canExitImmersive()
    val exitFocus = remember(item.questionId) { FocusRequester() }
    var needsSelection by remember(item.questionId) { mutableStateOf(false) }
    var submitting by remember(item.questionId) { mutableStateOf(false) }
    var selectedIndices by remember(item.questionId) { mutableStateOf(emptySet<Int>()) }
    var error by remember(item.questionId) { mutableStateOf(false) }
    var remaining by remember(item.questionId, run.deadlineAt) {
        mutableLongStateOf(QuizChallenge.remainingSeconds())
    }
    val promptFocus = remember(item.questionId) { FocusRequester() }
    val optionFocuses = remember(item.questionId, item.options.size) {
        List(item.options.size) { FocusRequester() }
    }
    val confirmFocus = remember(item.questionId) { FocusRequester() }
    val scope = rememberCoroutineScope()

    fun submit(selected: List<Int>, timedOut: Boolean) {
        if (submitting) return
        QuizSpeechPlayer.stop()
        submitting = true
        error = false
        needsSelection = false
        val answeredAt = System.currentTimeMillis()
        scope.launch {
            val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                QuizChallenge.answer(selected, timedOut, answeredAt)
            }
            when (outcome) {
                QuizChallenge.AnswerOutcome.Answered -> {
                    val latest = QuizRuntime.state.value.session?.run?.submissions?.lastOrNull()
                    if (latest != null) announceAnswer(latest.correct, latest.timedOut)
                }
                is QuizChallenge.AnswerOutcome.Failed -> {
                    submitting = false
                    error = true
                }
            }
        }
    }

    LaunchedEffect(item.questionId, run.deadlineAt) {
        remaining = QuizChallenge.remainingSeconds()
        while (kotlinx.coroutines.isActive) {
            val left = QuizChallenge.remainingSeconds()
            remaining = left
            if (left <= 0L) {
                submit(emptyList(), true)
                break
            }
            kotlinx.coroutines.delay(1_000)
        }
    }
    LaunchedEffect(item.questionId) {
        withFrameNanos { }
        runCatching { promptFocus.requestFocus() }
    }
    LaunchedEffect(item.questionId) {
        QuizSpeechPlayer.speakQuestion(context, item)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                BasicText(
                    stringResource(R.string.policy_quiz_challenge_kicker),
                    style = Type.Caption.copy(color = Palette.SecondaryLabel),
                )
                Spacer(Modifier.height(2.dp))
                BasicText(
                    stringResource(
                        R.string.policy_quiz_progress,
                        run.index + 1,
                        session.items.size,
                    ),
                    style = Type.Headline,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                BasicText(
                    stringResource(R.string.policy_quiz_time_left, remaining),
                    style = Type.Title.copy(
                        color = when {
                            remaining <= 5 -> Palette.Red
                            remaining <= 10 -> Palette.Orange
                            else -> Palette.Label
                        },
                    ),
                )
                BasicText(
                    stringResource(
                        R.string.policy_quiz_points_hint,
                        QuizScoring.rewardMinutes(item.difficulty, config),
                    ),
                    style = Type.Caption.copy(
                        color = Palette.SecondaryLabel,
                        textAlign = TextAlign.End,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        QuizFormatBanner(multiple = item.isMultipleChoice)
        Spacer(Modifier.height(8.dp))
        QuizQuestionBodyRouter(
            item = item,
            submitting = submitting,
            selectedIndices = selectedIndices,
            promptFocus = promptFocus,
            optionFocuses = optionFocuses,
            confirmFocus = confirmFocus,
            exitFocus = exitFocus,
            onOptionClick = { index ->
                if (item.isMultipleChoice) {
                    selectedIndices = if (index in selectedIndices) {
                        selectedIndices - index
                    } else {
                        selectedIndices + index
                    }
                    needsSelection = false
                } else {
                    submit(listOf(index), false)
                }
            },
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                when {
                    error -> stringResource(R.string.policy_quiz_error)
                    needsSelection -> stringResource(R.string.policy_quiz_select_at_least_one)
                    else -> stringResource(R.string.policy_quiz_question_scroll_hint)
                },
                style = Type.Caption.copy(
                    color = if (error || needsSelection) Palette.Orange else Palette.SecondaryLabel,
                ),
                modifier = Modifier.weight(1f),
            )
            if (item.isMultipleChoice) {
                LockButton(
                    label = stringResource(R.string.policy_quiz_confirm_answer),
                    onClick = {
                        if (selectedIndices.isEmpty()) {
                            error = false
                            needsSelection = true
                        } else {
                            submit(selectedIndices.sorted(), false)
                        }
                    },
                    width = 200.dp,
                    focusRequester = confirmFocus,
                    enabled = !submitting,
                    primary = true,
                    onKey = linearDpadFocus(
                        previous = optionFocuses.lastOrNull() ?: promptFocus,
                        next = exitFocus,
                    ),
                )
                Spacer(Modifier.width(8.dp))
            }
            // Immersive: the exit exists only past the configured minimum.
            if (canExit) {
                LockButton(
                    label = stringResource(R.string.policy_quiz_exit),
                    onClick = {
                        QuizSpeechPlayer.stop()
                        onAskExit()
                    },
                    width = 160.dp,
                    focusRequester = exitFocus,
                    enabled = !submitting,
                    onKey = linearDpadFocus(
                        previous = if (item.isMultipleChoice) confirmFocus else {
                            optionFocuses.lastOrNull() ?: promptFocus
                        },
                    ),
                )
            }
        }
    }
}

/** The overlay's wrong/timeout feedback face; the desktop's page without its own exit. */
@Composable
private fun QuizOverlayFeedback(
    submission: QuizSubmission,
    item: QuizItem,
    session: QuizSession,
) {
    val config = session.config
    val holdMs = submission.feedbackHoldMs
        ?: (normalizeAnswerHoldSec(config.answerDisplaySec) * 1_000L)
    QuizFeedbackPage(
        item = item,
        submission = submission,
        questionNumber = (session.run?.index ?: 1).coerceIn(1, session.items.size),
        total = session.items.size,
        isLast = (session.run?.index ?: 0) >= session.items.size,
        rewardMinutes = QuizScoring.rewardMinutes(item.difficulty, config),
        penaltyMinutes = QuizScoring.penaltyMinutes(item.difficulty, config),
        holdMs = holdMs,
    )
}

/** The overlay's report face: the same card, completing into the overlay's close. */
@Composable
private fun QuizOverlayReview(
    session: QuizSession,
    onComplete: () -> Unit,
) {
    // The desktop's review screen minus its target-app logic; the earned
    // session starts behind the overlay, the overlay just leaves.
    QuizReviewScreen(
        session = session,
        startTarget = null,
        onComplete = onComplete,
        onStarted = onComplete,
        onDismiss = onComplete,
        onExit = {
            QuizSpeechPlayer.stop()
            QuizChallenge.abandon()
            onComplete()
        },
    )
}
`;

let src = fs.readFileSync(PATH, "utf8");
const idx = src.indexOf(MARKER);
if (idx > 0) src = src.slice(0, idx).replace(/\s+$/, "") + "\n";
fs.writeFileSync(PATH, src + "\n" + NEW, "utf8");
console.log("rewritten ok");
