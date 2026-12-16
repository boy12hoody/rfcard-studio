package im.hiroki.rfcardstudio.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.RfCardLegacy

/** An SM8650 phone: pick its card, build and check a modified one, look at the checks; nothing is written to it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LegacyPanel(legacy: Legacy, idle: Boolean, model: StudioViewModel) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.legacy_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.legacy_note), style = MaterialTheme.typography.bodyMedium, color = muted)

        Text(stringResource(R.string.legacy_base), style = MaterialTheme.typography.titleMedium)
        legacy.scanCard?.let { Text(stringResource(R.string.legacy_from_scan, it), style = MaterialTheme.typography.bodyMedium) }
        legacy.scanProblem?.let {
            Text(stringResource(R.string.legacy_no_scan), style = MaterialTheme.typography.bodyMedium)
            SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = muted) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (card in legacy.cards.keys) {
                FilterChip(card == legacy.base, { model.pickLegacyBase(card) }, { Text(card) }, enabled = idle)
            }
        }

        val choice = legacy.choice
        val shown = legacy.shown
        if (choice != null && choice.ranked.firstOrNull()?.baseCard == legacy.base) {
            if (shown == null) Text(stringResource(R.string.legacy_nothing), style = MaterialTheme.typography.bodyMedium)
            else BuildCard(shown)
            val options = listOfNotNull(choice.merged?.takeIf { it.accepted }) + choice.ranked.filter { it.accepted }
            if (options.size > 1) {
                Text(stringResource(R.string.legacy_sources), style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (build in options) {
                        FilterChip(build === shown, { model.showLegacy(build) }, { Text("${source(build)} +${build.added}") }, enabled = idle)
                    }
                }
            }
            if (choice.unreadable.isNotEmpty()) {
                SelectionContainer {
                    Text(choice.unreadable.entries.joinToString("\n") { "${it.key}: ${it.value}" }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = muted)
                }
            }
        }
        legacy.saved?.let { SelectionContainer { Text(stringResource(R.string.legacy_saved, it), style = MaterialTheme.typography.bodyMedium) } }
    }
}

@Composable
private fun source(build: RfCardLegacy.Build): String =
    if (build.donors.size > 1) stringResource(R.string.legacy_merged, build.donors.size) else build.donors.joinToString()

@Composable
private fun BuildCard(build: RfCardLegacy.Build) {
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.legacy_donor, source(build)), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.legacy_counts, build.lteBefore, build.lteAfter, build.bgBefore, build.bgAfter), style = MaterialTheme.typography.bodyLarge)
            if (build.skipped > 0) Text(stringResource(R.string.legacy_skipped, build.skipped), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.legacy_checks), style = MaterialTheme.typography.titleSmall)
            SelectionContainer {
                Text(
                    (build.checks.map { (if (it.passed) "✓ " else "✗ ") + it.name + " — " + it.detail } +
                        listOfNotNull(build.rejection, build.outputSha256?.let { "SHA-256 $it" })).joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                )
            }
            Text(stringResource(R.string.legacy_not_deployed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
