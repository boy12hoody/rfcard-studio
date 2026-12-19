package im.hiroki.rfcardstudio.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.FiveGAddBack

/**
 * What the test of the built-in 5G combos ([AddBack]) asks and tells: before it runs, everything a person needs to
 * decide, at length; while it runs, where it is and how to stop it; after it, what was seen and no more than that,
 * and the record to send if they choose to.
 */
@Composable
internal fun AddBackDialogs(state: UiState, model: StudioViewModel) {
    val idle = state.step == null
    when (val test = state.addBack) {
        null -> Unit
        is AddBack.Offer -> AlertDialog(
            onDismissRequest = model::dismissAddBack,
            title = { Text(stringResource(R.string.add_back_title)) },
            text = {
                Paragraphs(
                    if (test.crashes > 0) stringResource(R.string.add_back_crashed, test.crashes) else stringResource(R.string.add_back_manual),
                    stringResource(R.string.add_back_how),
                    stringResource(R.string.add_back_cost),
                    stringResource(R.string.add_back_scope),
                    stringResource(R.string.add_back_privacy),
                )
            },
            confirmButton = { Button(model::startAddBack, enabled = idle) { Text(stringResource(R.string.add_back_start)) } },
            dismissButton = { TextButton(model::dismissAddBack) { Text(stringResource(R.string.add_back_later)) } },
        )
        // It can be put off, and is asked again the next time the phone is read: the plan stays until it is ended.
        is AddBack.Interrupted -> AlertDialog(
            onDismissRequest = model::dismissAddBack,
            title = { Text(stringResource(R.string.add_back_interrupted_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.add_back_interrupted, test.trials, test.undecided))
                    test.report?.let { ReportResult(it, MaterialTheme.colorScheme.onSurface) }
                    TextButton(model::saveAddBackReport, enabled = idle) { Text(stringResource(R.string.add_back_save)) }
                }
            },
            confirmButton = { Button(model::resumeAddBack, enabled = idle) { Text(stringResource(R.string.add_back_resume)) } },
            dismissButton = { TextButton(model::endAddBack, enabled = idle) { Text(stringResource(R.string.add_back_end)) } },
        )
        is AddBack.Running -> {
            // The test goes on with the screen off, but a phone left to sleep may close the app under it.
            val view = LocalView.current
            DisposableEffect(Unit) {
                view.keepScreenOn = true
                onDispose { view.keepScreenOn = false }
            }
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                title = { Text(stringResource(R.string.add_back_running_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            when {
                                test.phase == null -> stringResource(R.string.add_back_preparing)
                                test.phase == FiveGAddBack.Phase.BASELINE -> stringResource(R.string.add_back_baseline)
                                test.phase == FiveGAddBack.Phase.FINISHING -> stringResource(R.string.add_back_finishing)
                                test.alone -> stringResource(R.string.add_back_trial_alone, test.trial)
                                else -> stringResource(R.string.add_back_trial, test.trial, test.batch, test.groups, test.undecided)
                            },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        when (test.phase) {
                            FiveGAddBack.Phase.WRITING -> Text(stringResource(R.string.add_back_writing))
                            FiveGAddBack.Phase.WATCHING -> Text(stringResource(R.string.add_back_watching))
                            FiveGAddBack.Phase.RECHECKING -> Text(stringResource(R.string.add_back_rechecking))
                            else -> Unit
                        }
                        Text(stringResource(R.string.add_back_running_note), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (test.stopping) Text(stringResource(R.string.add_back_stopping), style = MaterialTheme.typography.bodyMedium)
                    }
                },
                confirmButton = { TextButton(model::stopAddBack, enabled = !test.stopping) { Text(stringResource(R.string.add_back_stop)) } },
            )
        }
        is AddBack.Finished -> AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = {
                Text(
                    stringResource(
                        when {
                            !test.baseline -> R.string.add_back_no_baseline_title
                            test.reason == FiveGAddBack.COMPLETED -> R.string.add_back_done_title
                            else -> R.string.add_back_ended_title
                        },
                    ),
                )
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!test.baseline) {
                        Text(stringResource(if (test.reason == FiveGAddBack.BASELINE_CRASHED) R.string.add_back_baseline_crashed else R.string.add_back_baseline_unseen))
                    } else {
                        Text(
                            if (test.kept == test.groups) stringResource(R.string.add_back_done_all, test.groups)
                            else stringResource(R.string.add_back_done_some, test.groups, test.kept),
                        )
                        if (test.out.isNotEmpty()) {
                            Text(stringResource(R.string.add_back_done_out, test.out.size))
                            val lines = test.out.map { out ->
                                val cause = stringResource(if (out.cause == FiveGAddBack.Cause.CRASH) R.string.add_back_out_crash else R.string.add_back_out_registration)
                                val alone = stringResource(
                                    when (out.alone) {
                                        FiveGAddBack.Verdict.FAILED -> R.string.add_back_alone_failed
                                        FiveGAddBack.Verdict.PASSED -> R.string.add_back_alone_passed
                                        else -> R.string.add_back_alone_unknown
                                    },
                                )
                                stringResource(R.string.add_back_out_line, out.group.replace("+", " + "), cause, alone)
                            }
                            SelectionContainer { Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace) }
                        }
                        if (test.undecided > 0) Text(stringResource(R.string.add_back_done_undecided, test.undecided))
                        if (test.reason != FiveGAddBack.COMPLETED) {
                            Text(
                                stringResource(
                                    R.string.add_back_done_reason,
                                    when {
                                        "by the person" in test.reason || "without going on" in test.reason -> stringResource(R.string.add_back_reason_stopped)
                                        "limit" in test.reason -> stringResource(R.string.add_back_reason_limit)
                                        "told nothing" in test.reason -> stringResource(R.string.add_back_reason_unclear)
                                        else -> test.reason
                                    },
                                ),
                            )
                        }
                        if (!test.verified) Text(stringResource(R.string.add_back_done_unverified), color = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.add_back_done_scope), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(stringResource(R.string.add_back_send_ask))
                    ReportResult(test.report, MaterialTheme.colorScheme.onSurface)
                }
            },
            confirmButton = { TextButton(model::dismissAddBack) { Text(stringResource(R.string.close)) } },
        )
    }
}

@Composable
private fun Paragraphs(vararg texts: String) =
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { texts.forEach { Text(it) } }
