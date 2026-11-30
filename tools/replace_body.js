// Replaces QuizOverlayQuestionBody's stale body with a parameterized one.
const fs = require("fs");
const p = "app/src/main/java/app/orchard/tv/ui/policy/PolicyQuizScreen.kt";
const lines = fs.readFileSync(p, "utf8").split("\n");
const decl = lines.findIndex(l => l.startsWith("private fun QuizOverlayQuestionBody("));
let bodyStart = -1;
for (let i = decl; i < decl + 30; i++) {
  if (lines[i].trim() === ") {") { bodyStart = i; break; }
}
let bodyEnd = -1;
for (let i = bodyStart; i < lines.length; i++) {
  if (lines[i].includes("The overlay's wrong/timeout feedback face")) { bodyEnd = i - 1; break; }
}
while (lines[bodyEnd].trim() === "") bodyEnd--;
if (lines[bodyEnd].trim() !== "}") { console.log("end mismatch"); process.exit(1); }

const body = `) {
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
                        QuizScoring.rewardMinutes(item.difficulty, session.config),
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
            onOptionClick = onOptionClick,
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
                    onClick = onConfirmMultiple,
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
                    onClick = onAskExit,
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
}`;

lines.splice(bodyStart, bodyEnd - bodyStart + 1, ...body.split("\n"));
fs.writeFileSync(p, lines.join("\n"), "utf8");
console.log("replaced", bodyStart + 1, "-", bodyEnd + 1);
