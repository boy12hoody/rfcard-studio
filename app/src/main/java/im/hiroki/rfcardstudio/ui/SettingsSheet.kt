package im.hiroki.rfcardstudio.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import im.hiroki.rfcardstudio.BuildConfig
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.RfCardDonor
import im.hiroki.rfcardstudio.rfcard.RfCardEndc
import im.hiroki.rfcardstudio.rfcard.RfCardGenerator
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.InPlace

/** Everything that is not the next step: where combos come from, what to look for, going back, and about. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSheet(state: UiState, idle: Boolean, model: StudioViewModel, onDismiss: () -> Unit, onAsk: (Ask) -> Unit) {
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val choice = state.choice
            val preview = state.preview
            if (choice != null && preview != null) {
                Sources(choice, preview.candidate, idle, model::pick)
                HorizontalDivider()
            }
            LookFor(state.options, idle, model::change)
            state.phone?.let { phone ->
                HorizontalDivider()
                Part(R.string.restore_title) {
                    Quiet(stringResource(R.string.restore_note))
                    if (phone.inPlace != InPlace.None) Outlined(R.string.remove, idle) { onAsk(Ask.REMOVE) }
                    else {
                        Quiet(stringResource(R.string.stock_note))
                        Outlined(R.string.write_stock, idle) { onAsk(Ask.STOCK) }
                    }
                }
            }
            HorizontalDivider()
            About()
        }
    }
}

@Composable
private fun Part(title: Int, content: @Composable ColumnScope.() -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    content()
}

@Composable
private fun Quiet(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Outlined(text: Int, enabled: Boolean, onClick: () -> Unit) =
    OutlinedButton(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled, shape = MaterialTheme.shapes.large) { Text(stringResource(text)) }

@Composable
private fun Sources(choice: RfCardDonor.Choice, picked: RfCardDonor.Candidate, idle: Boolean, onPick: (RfCardDonor.Candidate) -> Unit) = Part(R.string.sources) {
    Quiet(stringResource(R.string.sources_note))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choice.merged?.let { FilterChip(picked === it, { onPick(it) }, { Text(stringResource(R.string.sources_all)) }, enabled = idle) }
        for (candidate in choice.ranked.filter { it.result.accepted }) FilterChip(picked === candidate, { onPick(candidate) }, { Text(candidate.card) }, enabled = idle)
    }
    val summary = picked.result.summary ?: return@Part
    if (picked === choice.merged) {
        val lines = summary.addedByDonor.keys.mapNotNull { card ->
            val lte = summary.addedByDonor[card] ?: 0
            val endc = summary.endc?.addedByDonor?.get(card) ?: 0
            if (lte + endc > 0) stringResource(R.string.source_gave, card, lte, endc) else null
        }
        Quiet(lines.joinToString("\n"))
    } else picked.rffe?.let { Quiet(stringResource(R.string.source_match, it.exactDeviceMatches, it.scanDevices)) }
    // A donor without EN-DC of its own is not worth a line; the base card without any, or a donor whose EN-DC step
    // failed its checks, is.
    val skipped = summary.endc?.skippedDonors.orEmpty()
    val endcLines = buildList {
        if (RfCardEndc.NO_ENDC in skipped.values) add(stringResource(R.string.endc_none))
        skipped.filterValues { it != RfCardEndc.NO_ENDC && it != RfCardEndc.NO_DONOR_ENDC }.keys
            .forEach { add(stringResource(R.string.endc_skipped, it)) }
    }
    if (endcLines.isNotEmpty()) Quiet(endcLines.joinToString("\n"))
    val left = picked.result.rejectedRecords.map { it.reason } + summary.endc?.dropped.orEmpty().map { it.reason }
    if (left.isNotEmpty()) {
        Text(stringResource(R.string.left_out), style = MaterialTheme.typography.titleSmall)
        Quiet(leftOutLines(left))
    }
}

@Composable
private fun LookFor(options: Options, idle: Boolean, onChange: (Options) -> Unit) = Part(R.string.options) {
    val (targets, wrong) = remember(options.targets) { RfCardGenerator.parseTargets(options.targets) }
    SwitchRow(R.string.option_endc, R.string.option_endc_note, options.endc, idle) { onChange(options.copy(endc = it)) }
    SwitchRow(R.string.option_ul_ca, R.string.option_ul_ca_note, options.ulCa, idle) { onChange(options.copy(ulCa = it)) }
    SwitchRow(R.string.option_lower_mimo, R.string.option_lower_mimo_note, options.lowerMimo, idle) { onChange(options.copy(lowerMimo = it)) }
    OutlinedTextField(
        options.targets, { onChange(options.copy(targets = it)) }, Modifier.fillMaxWidth(), enabled = idle,
        label = { Text(stringResource(R.string.targets)) }, isError = targets.isEmpty() || wrong.isNotEmpty(),
        supportingText = { Text(if (wrong.isEmpty()) stringResource(R.string.targets_note) else stringResource(R.string.targets_wrong, wrong.joinToString(", "))) },
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
    )
    if (options != Options()) TextButton({ onChange(Options()) }, enabled = idle) { Text(stringResource(R.string.options_reset)) }
}

@Composable
private fun SwitchRow(title: Int, note: Int, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    Column(Modifier.weight(1f)) {
        Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Switch(on, null, enabled = enabled)
}

@Composable
private fun About() = Part(R.string.about) {
    val context = LocalContext.current
    fun open(intent: Intent) {
        runCatching { context.startActivity(intent) }
    }
    Quiet(stringResource(R.string.about_tested))
    Quiet(stringResource(R.string.about_license))
    Column {
        if (Build.VERSION.SDK_INT >= 33) {
            Link(stringResource(R.string.about_language)) { open(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
        }
        Link(stringResource(R.string.about_source)) { open(Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE))) }
        Link(stringResource(R.string.about_efira)) { open(Intent(Intent.ACTION_VIEW, Uri.parse(EFIRA))) }
    }
    Quiet(stringResource(R.string.about_version, BuildConfig.VERSION_NAME, BuildConfig.COMMIT))
}

@Composable
private fun Link(text: String, onClick: () -> Unit) = Text(
    text, Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 13.dp),
    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge,
)

private const val SOURCE = "https://github.com/jason5545/rfcard-studio"
private const val EFIRA = "https://github.com/reyzzxx/efira"
