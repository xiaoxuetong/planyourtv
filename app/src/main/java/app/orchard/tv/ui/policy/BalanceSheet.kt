package app.orchard.tv.ui.policy

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import app.orchard.tv.policy.LocalPolicyRuntime
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.orchard.tv.R
import app.orchard.tv.policy.PolicyModeCoordinator
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import com.planyourtv.policy.PolicyMode
import com.planyourtv.policy.PolicySource
import com.planyourtv.policy.SessionState

/**
 * The child's time-balance sheet, opened from the desktop's control-center menu. One
 * glass card with the numbers a parent asks about:
 *
 *  - 时长余额: the parked quiz reward, earned in the rest overlay's round, not yet used.
 *  - 今日还可用: today's entertainment seconds left (quota minus used); a running
 *    session shows its own remaining seconds.
 *  - 今日已获得: quiz routes granted today (the count), plus the round size potential.
 *  - 今日还可获得: what one more quiz round could still grant, clamped by cap and quota.
 *
 * The numbers come from the runtime's own V44 projection ([app.orchard.tv.policy.
 * LocalPolicyRuntime] publishes [com.planyourtv.policy.UnlockRoutePlan]); this sheet
 * never recomputes them.
 */
@Composable
fun BalanceSheet(onDismiss: () -> Unit) {
    val state by PolicyModeCoordinator.state.collectAsState()
    // The session seconds move every second while the sheet is open; they ride the ticking
    // flow now (the main state publishes on real changes only).
    val tick by LocalPolicyRuntime.ticking.collectAsState()
    val plan = state.unlockRoutePlan

    val parkedSeconds = PolicyModeCoordinator.parkedQuizRewardSeconds()
    // What the child can actually watch right now: the parked balance leads; a running
    // session shows its own remaining seconds; the day quota only counts when there is no
    // balance to spend (the balance converts to a session on spend).
    val remainingToday = when {
        state.sessionState == SessionState.ACTIVE -> tick.remainingSeconds
        parkedSeconds > 0L -> parkedSeconds
        plan != null -> plan.quotaRemainingSeconds ?: -1L
        else -> -1L
    }
    val usedMinutes = plan?.quiz?.used ?: 0
    val dailyLimit = plan?.quiz?.dailyLimit ?: 0
    val earnableSeconds = plan?.quiz?.grantSeconds ?: 0L

    val dismissFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { dismissFocus.requestFocus() }
    }
    BackHandler(onBack = onDismiss)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 640.dp)
                .liquidGlass(28.dp)
                .padding(horizontal = 36.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(
                stringResource(R.string.balance_title),
                style = Type.LargeTitle,
            )
            Spacer(Modifier.height(6.dp))
            BasicText(
                stringResource(R.string.balance_subtitle),
                style = Type.Caption.copy(color = Palette.SecondaryLabel),
            )
            Spacer(Modifier.height(18.dp))

            BalanceRow(
                label = stringResource(R.string.balance_parked),
                value = formatMinutes(parkedSeconds),
            )
            BalanceRow(
                label = stringResource(R.string.balance_remaining_today),
                value = if (remainingToday >= 0) formatMinutes(remainingToday) else "—",
            )
            BalanceRow(
                label = stringResource(R.string.balance_quiz_used_today),
                value = if (dailyLimit < 0) {
                    "$usedMinutes / 不限"
                } else {
                    "$usedMinutes / $dailyLimit 次"
                },
            )
            BalanceRow(
                label = stringResource(R.string.balance_earnable_now),
                value = if (earnableSeconds > 0) formatMinutes(earnableSeconds) else "—",
            )

            Spacer(Modifier.height(22.dp))
            LockButton(
                label = stringResource(R.string.policy_back),
                onClick = onDismiss,
                width = 200.dp,
                focusRequester = dismissFocus,
                onKey = linearDpadFocus(),
            )
        }
    }
}

@Composable
private fun BalanceRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            label,
            style = Type.Body.copy(color = Palette.SecondaryLabel),
            modifier = Modifier.weight(1f),
        )
        BasicText(
            value,
            style = Type.Title.copy(textAlign = TextAlign.End),
        )
    }
}

/** "45 分钟" / "1 小时 15 分钟"; a half hour reads "30 分钟". */
private fun formatMinutes(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0)
    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    return when {
        hours > 0 && minutes > 0 -> "$hours 小时 $minutes 分钟"
        hours > 0 -> "$hours 小时"
        else -> "$minutes 分钟"
    }
}
