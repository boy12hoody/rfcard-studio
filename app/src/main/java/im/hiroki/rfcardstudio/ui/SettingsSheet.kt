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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import im.hiroki.rfcardstudio.BuildConfig
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.RfCardDonor
import im.hiroki.rfcardstudio.rfcard.RfCardEndc
import im.hiroki.rfcardstudio.rfcard.RfCardNrca
import im.hiroki.rfcardstudio.nvbk.NvbkModule
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.InPlace
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import im.hiroki.rfcardstudio.nvbk.SubbandCheck
import im.hiroki.rfcardstudio.nvbk.UpperB28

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
            state.moreCards?.let { more ->
                HorizontalDivider()
                MoreCardsPart(more, state.options, idle, model::change)
            }
            state.phone?.subband?.let { subband ->
                HorizontalDivider()
                SubBands(subband, state, idle, model, onAsk)
            }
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

/** B28 / n28 sub-bands: the calibration module first, then the switch that adds them to a build. */
@Composable
private fun SubBands(subband: Subband, state: UiState, idle: Boolean, model: StudioViewModel, onAsk: (Ask) -> Unit) = Part(if (subband.secondaryOnly) R.string.upper_title else R.string.subband_title) {
    val options = state.options
    val check = state.subbandCheck
    Quiet(stringResource(if (subband.secondaryOnly) R.string.upper_note else R.string.subband_note))
    val named = state.channels?.wanted.orEmpty()
    if (subband.secondaryOnly) Channels(named, idle, model)
    // The limit on B28 goes with the module, so a channel has to be named before it can be installed.
    val mayInstall = idle && (!subband.secondaryOnly || named.isNotEmpty())
    // On hardware nobody tried, the check comes first, and the module only after it found nothing in the way.
    if (!subband.verified && (subband.module?.state ?: NvbkModule.State.NONE) == NvbkModule.State.NONE) {
        Quiet(stringResource(R.string.subband_unverified, subband.hardware.orEmpty()))
        Outlined(R.string.subband_check, idle, model::checkSubbands)
        if (check != null) CheckResult(check)
        if (check?.report?.verdict == SubbandCheck.Verdict.READY) Outlined(R.string.subband_install, mayInstall, model::prepareSubbands)
        return@Part
    }
    val unsupported = subband.unsupported
    if (unsupported != null) {
        Quiet(stringResource(R.string.subband_unsupported, unsupported))
        return@Part
    }
    val paths = subband.twins?.values?.sorted()?.joinToString().orEmpty()
    when (subband.module?.state ?: NvbkModule.State.NONE) {
        NvbkModule.State.NONE -> {
            Quiet(stringResource(R.string.subband_none, subband.donor.orEmpty()))
            Outlined(R.string.subband_install, mayInstall, model::prepareSubbands)
        }
        NvbkModule.State.PENDING -> {
            Quiet(stringResource(R.string.subband_pending))
            Outlined(R.string.restart_phone, idle) { onAsk(Ask.REBOOT) }
        }
        NvbkModule.State.REMOVING -> {
            Quiet(stringResource(R.string.subband_removing))
            Outlined(R.string.restart_phone, idle) { onAsk(Ask.REBOOT) }
        }
        NvbkModule.State.ACTIVE -> {
            Quiet(stringResource(R.string.subband_active, paths, subband.donor.orEmpty()))
            subband.limit?.let { limit ->
                // A module from before the app knew of the limit: building it again takes the limit out of the backups.
                val old = subband.module?.looksForLimit == false
                Quiet(stringResource(if (old) R.string.subband_limited else R.string.subband_limited_elsewhere, "${limit.first}–${limit.last}"))
                if (old) Outlined(R.string.subband_install_again, mayInstall, model::prepareSubbands)
            }
            if (subband.secondaryOnly) {
                if (state.channels?.written == false) {
                    Quiet(stringResource(R.string.upper_differs))
                    Outlined(R.string.upper_write, idle) { onAsk(Ask.CHANNELS) }
                }
                SwitchRow(R.string.option_upper, R.string.option_upper_note, options.subBands, idle && (named.isNotEmpty() || options.subBands)) { model.change(options.copy(subBands = it)) }
            } else {
                SwitchRow(R.string.option_subband, R.string.option_subband_note, options.subBands, idle) { model.change(options.copy(subBands = it)) }
            }
            if (subband.inPlace) Quiet(stringResource(R.string.subband_remove_first))
            Outlined(R.string.subband_remove, idle && !subband.inPlace, model::removeSubbands)
        }
        NvbkModule.State.FAILED -> {
            Quiet(stringResource(R.string.subband_failed))
            subband.module?.detail?.takeIf { it.isNotEmpty() }?.let {
                SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
            }
            if (subband.inPlace) Quiet(stringResource(R.string.subband_failed_in_place))
            Outlined(R.string.subband_install_again, mayInstall, model::prepareSubbands)
            Outlined(R.string.subband_remove, idle && !subband.inPlace, model::removeSubbands)
        }
    }
}

/** The upper B28 channels ([UpperB28]), filled in where the SIM's country is known. */
@Composable
private fun Channels(named: List<Int>, idle: Boolean, model: StudioViewModel) {
    var text by rememberSaveable { mutableStateOf(UpperB28.text(named)) }
    val typed = UpperB28.parse(text)
    OutlinedTextField(
        text,
        { text = it; UpperB28.parse(it)?.let(model::nameChannels) },
        Modifier.fillMaxWidth(), enabled = idle, singleLine = true, isError = typed == null, shape = MaterialTheme.shapes.large,
        label = { Text(stringResource(R.string.upper_channels)) },
        supportingText = {
            Text(
                when {
                    typed == null -> stringResource(R.string.upper_wrong, UpperB28.CHANNELS.first, UpperB28.CHANNELS.last, UpperB28.MAX)
                    typed.isEmpty() -> stringResource(R.string.upper_needed)
                    else -> stringResource(R.string.upper_more)
                },
            )
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    )
}

/** The check's verdict, what stops it, where the report is, and a button to copy it. */
@Composable
private fun CheckResult(check: SubbandCheckDone) {
    val clipboard = LocalClipboardManager.current
    val report = check.report
    Quiet(
        stringResource(
            when (report.verdict) {
                SubbandCheck.Verdict.READY -> R.string.subband_check_possible
                SubbandCheck.Verdict.NOT_NEEDED -> R.string.subband_check_not_needed
                SubbandCheck.Verdict.BLOCKED -> R.string.subband_check_blocked
            },
        ),
    )
    if (report.blockers.isNotEmpty()) {
        SelectionContainer { Text(report.blockers.joinToString("\n") { "• $it" }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
    }
    Quiet(stringResource(R.string.subband_check_saved, check.path))
    Outlined(R.string.subband_check_copy, true) { clipboard.setText(AnnotatedString(check.json)) }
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
            val nrca = summary.nrca?.addedByDonor?.get(card) ?: 0
            if (lte + endc + nrca > 0) stringResource(R.string.source_gave, card, lte, endc, nrca) else null
        }
        Quiet(lines.joinToString("\n"))
    } else picked.rffe?.let { Quiet(stringResource(R.string.source_match, it.exactDeviceMatches, it.scanDevices)) }
    // A donor without EN-DC of its own is not worth a line; the base card without any, or a donor whose EN-DC step
    // failed its checks, is.
    val skipped = summary.endc?.skippedDonors.orEmpty()
    val nrcaSkipped = summary.nrca?.skippedDonors.orEmpty()
    val endcLines = buildList {
        if (RfCardEndc.NO_ENDC in skipped.values) add(stringResource(R.string.endc_none))
        skipped.filterValues { it != RfCardEndc.NO_ENDC && it != RfCardEndc.NO_DONOR_ENDC }.keys
            .forEach { add(stringResource(R.string.endc_skipped, it)) }
        if (RfCardNrca.NO_NRCA in nrcaSkipped.values) add(stringResource(R.string.nrca_none))
        nrcaSkipped.filterValues { it != RfCardNrca.NO_NRCA && it != RfCardNrca.NO_DONOR_NRCA }.keys
            .forEach { add(stringResource(R.string.nrca_skipped, it)) }
    }
    if (endcLines.isNotEmpty()) Quiet(endcLines.joinToString("\n"))
    val left = picked.result.rejectedRecords.map { it.reason } + summary.endc?.dropped.orEmpty().map { it.reason } +
        summary.nrca?.dropped.orEmpty().map { it.reason }
    if (left.isNotEmpty()) {
        Text(stringResource(R.string.left_out), style = MaterialTheme.typography.titleSmall)
        Quiet(leftOutLines(left))
    }
}

@Composable
private fun LookFor(options: Options, idle: Boolean, onChange: (Options) -> Unit) = Part(R.string.options) {
    SwitchRow(R.string.option_endc, R.string.option_endc_note, options.endc, idle) { onChange(options.copy(endc = it)) }
    SwitchRow(R.string.option_nrca, R.string.option_nrca_note, options.nrca, idle) { onChange(options.copy(nrca = it)) }
    SwitchRow(R.string.option_ul_ca, R.string.option_ul_ca_note, options.ulCa, idle) { onChange(options.copy(ulCa = it)) }
    SwitchRow(R.string.option_lower_mimo, R.string.option_lower_mimo_note, options.lowerMimo, idle) { onChange(options.copy(lowerMimo = it)) }
    // The sub-band and more-cards switches have parts of their own and stay as they are.
    val defaults = Options(subBands = options.subBands, moreCards = options.moreCards)
    if (options != defaults) TextButton({ onChange(defaults) }, enabled = idle) { Text(stringResource(R.string.options_reset)) }
}

/**
 * EN-DC and NR-CA from another phone's cards ([Options.moreCards]): those that come with the app, the switch, and the
 * folder for more.
 */
@Composable
private fun MoreCardsPart(more: MoreCards, options: Options, idle: Boolean, onChange: (Options) -> Unit) = Part(R.string.more_cards_title) {
    Quiet(stringResource(R.string.more_cards_note))
    if (more.builtIn > 0) Quiet(stringResource(R.string.more_cards_built_in, more.builtInName, more.builtIn))
    SwitchRow(R.string.option_more_cards, R.string.option_more_cards_note, options.moreCards, idle && (more.builtIn > 0 || more.cards.isNotEmpty())) {
        onChange(options.copy(moreCards = it))
    }
    if (options.moreCards && !options.endc && !options.nrca) Quiet(stringResource(R.string.more_cards_needs_5g))
    Quiet(stringResource(R.string.more_cards_folder))
    SelectionContainer { Text(more.dir, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
    Quiet(
        if (more.cards.isEmpty()) stringResource(R.string.more_cards_none)
        else stringResource(R.string.more_cards_found, more.cards.size, more.cards.joinToString()),
    )
    if (more.ignored.isNotEmpty()) Quiet(stringResource(R.string.more_cards_ignored, more.ignored.joinToString()))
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
