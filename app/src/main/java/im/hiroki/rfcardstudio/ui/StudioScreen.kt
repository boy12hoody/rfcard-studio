package im.hiroki.rfcardstudio.ui

import android.text.format.DateUtils
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.LeftOut
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.InPlace

/** What a confirmed dialog does. */
internal enum class Ask { MODIFIED, STOCK, REMOVE, RESTART, REBOOT, CHANNELS, UPPER_MAIN, UPPER_LISTED }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun StudioScreen(model: StudioViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var ask by rememberSaveable { mutableStateOf<Ask?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    val idle = state.step == null

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                },
                actions = { IconButton({ settings = true }) { Icon(painterResource(R.drawable.ic_tune), stringResource(R.string.settings)) } },
            )
        },
        bottomBar = { ActionBar(state, model) { ask = it } },
    ) { inner ->
        val phone = state.phone
        Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.TopCenter) {
            if (phone == null) {
                Column(Modifier.widthIn(max = 640.dp).padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
                    state.notice?.let { NoticeCard(it, state.report, idle, model::saveReport, model::dismissNotice) }
                    state.legacy?.let { LegacyPanel(it, idle, model) }
                }
            } else Phone(state, phone, model)
        }
    }

    if (settings) SettingsSheet(state, idle, model, { settings = false }) {
        settings = false
        ask = it
    }
    ask?.let { what ->
        ConfirmDialog(what, state, { ask = null }) { backup ->
            ask = null
            when (what) {
                Ask.MODIFIED -> model.writeModified(backup)
                Ask.STOCK -> model.writeStock(backup)
                Ask.REMOVE -> model.remove()
                Ask.RESTART -> model.restart()
                Ask.REBOOT -> model.rebootPhone()
                Ask.CHANNELS -> model.writeChannels()
                Ask.UPPER_MAIN -> model.allowUpperMain(true)
                Ask.UPPER_LISTED -> model.allowUpperMain(false)
            }
        }
    }
    AddBackDialogs(state, model)
}

/** The card and the combos on it: of the preview while there is one, else of what the modem reads now. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Phone(state: UiState, phone: Phone, model: StudioViewModel) {
    var kind by rememberSaveable { mutableStateOf(Kind.ENDC) }
    var onlyAdded by rememberSaveable { mutableStateOf(true) }
    var picked by rememberSaveable { mutableStateOf(emptyList<String>()) }

    val preview = state.preview?.takeIf { !it.same }
    val place = phone.inPlace
    val shown = preview?.contents ?: (place as? InPlace.Modified)?.contents ?: phone.stock
    val counts = remember(shown) { shown.counts }
    val stock = remember(phone.stock) { phone.stock.counts }
    val all = remember(shown, phone.stock, kind) {
        when (kind) {
            Kind.LTE -> listed(shown.lte, phone.stock.lte)
            Kind.ENDC -> listed(shown.endc, phone.stock.endc)
            Kind.NRCA -> listed(shown.nrca, phone.stock.nrca)
        }
    }
    val anyAdded = all.any { it.added }
    val listed = remember(all, onlyAdded) { if (onlyAdded && anyAdded) all.filter { it.added } else all }

    val bands = remember(listed) { listed.flatMap { it.combo.carriers }.distinctBy { it.bandName }.sortedWith(compareBy({ !it.nr }, { it.band })) }
    // A band picked in the other list that this one lacks must not empty it.
    val selected = picked.filterTo(LinkedHashSet()) { name -> bands.any { it.bandName == name } }
    val rows = remember(listed, selected) { listed.filter { row -> selected.all { name -> row.combo.carriers.any { it.bandName == name } } } }

    // A new preview or notice is told at the top.
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val headerIndex = 1 + (if (state.notice != null) 1 else 0) + (if (state.choice != null && state.preview == null) 1 else 0)
    fun resetPosition() {
        if (list.firstVisibleItemIndex > headerIndex || (list.firstVisibleItemIndex == headerIndex && list.firstVisibleItemScrollOffset > 0)) {
            scope.launch { list.scrollToItem(headerIndex) }
        }
    }
    val controls: @Composable () -> Unit = {
        Column(Modifier.background(MaterialTheme.colorScheme.background).padding(top = 8.dp)) {
            ComboTabs(kind, counts, stock) { kind = it; resetPosition() }
            BandFilters(
                kind, bands, selected, { picked = it.toList(); resetPosition() },
                rows.size, anyAdded, onlyAdded, { onlyAdded = it; resetPosition() },
            )
        }
    }
    val pinControls = LocalConfiguration.current.screenHeightDp / LocalDensity.current.fontScale >= 540f
    LaunchedEffect(state.preview, state.notice) { if (state.preview != null || state.notice != null) list.animateScrollToItem(0) }
    LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxSize(), list, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        state.notice?.let { item(key = "notice") { NoticeCard(it, state.report, state.step == null, model::saveReport, model::dismissNotice, Modifier.padding(bottom = 12.dp)) } }
        item(key = "card") {
            val warn = preview == null && (place == InPlace.Half || place == InPlace.Unreadable)
            CardFace(
                phone.card,
                stringResource(
                    when {
                        preview != null -> R.string.label_preview
                        warn -> R.string.label_problem
                        place is InPlace.Modified -> R.string.label_modified
                        else -> R.string.label_stock
                    },
                ),
                stringResource(
                    if (preview != null) R.string.note_preview else when (place) {
                        InPlace.None -> R.string.in_place_none
                        InPlace.Half -> R.string.in_place_half
                        InPlace.Stock -> R.string.in_place_stock
                        is InPlace.Modified -> R.string.in_place_modified
                        InPlace.Unreadable -> R.string.in_place_unreadable
                    },
                ),
                warn, preview != null,
            )
        }
        if (state.choice != null && state.preview == null) item(key = "none") {
            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.result_none), style = MaterialTheme.typography.titleMedium)
                Text(leftOutLines(state.choice.ranked.flatMap { c -> c.result.rejectedRecords.map { it.reason } }), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (pinControls) stickyHeader(key = "header") { controls() }
        else item(key = "header") { controls() }
        if (rows.isEmpty()) item(key = "empty") {
            Column(Modifier.fillMaxWidth().padding(vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(if (all.isEmpty()) R.string.empty_kind else R.string.no_match), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (all.isNotEmpty()) TextButton({ picked = emptyList(); onlyAdded = false }) { Text(stringResource(R.string.clear_filter)) }
            }
        }
        items(rows, key = { kind.name + it.combo.name }) { ComboRow(it, mark = anyAdded && !onlyAdded) }
    }
}

/** The next thing to do, always within reach of a thumb or a finger; while something runs, what it is. */
@Composable
private fun ActionBar(state: UiState, model: StudioViewModel, onAsk: (Ask) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        HorizontalDivider()
        Box(Modifier.fillMaxWidth().navigationBarsPadding(), contentAlignment = Alignment.Center) {
            AnimatedContent(state, Modifier.widthIn(max = 640.dp), contentKey = { listOf(it.step, it.preview, it.restartDue, it.rebootDue, it.phone == null, it.choice == null, it.legacy?.base, it.legacy?.shown, it.legacy?.saved) }, label = "action") { now ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val phone = now.phone
                    val preview = now.preview
                    when {
                        now.step != null -> {
                            Text(stringResource(stepText(now.step)), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge)
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 10.dp))
                        }
                        phone == null && now.legacy != null -> {
                            val shown = now.legacy.shown?.takeIf { it.accepted && it.baseCard == now.legacy.base }
                            if (shown != null && now.legacy.saved == null) Action(R.string.legacy_save, onClick = model::saveLegacy)
                            Action(R.string.legacy_build, now.legacy.base != null, quiet = shown != null, onClick = model::buildLegacy)
                        }
                        phone == null -> Action(R.string.check_again, onClick = model::check)
                        preview != null && !preview.same -> {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.not_written), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(model::discard) { Text(stringResource(R.string.discard)) }
                            }
                            Action(if (phone.restartsModem) R.string.write_and_restart else R.string.write) { onAsk(Ask.MODIFIED) }
                        }
                        now.rebootDue -> {
                            Text(stringResource(R.string.subband_reboot_due), style = MaterialTheme.typography.bodyMedium)
                            Action(R.string.restart_phone) { onAsk(Ask.REBOOT) }
                        }
                        now.restartDue -> {
                            Text(stringResource(if (phone.restartsModem) R.string.restart_due else R.string.restart_due_phone), style = MaterialTheme.typography.bodyMedium)
                            if (phone.restartsModem) Action(R.string.restart_modem) { onAsk(Ask.RESTART) }
                        }
                        else -> {
                            if (preview?.same == true) Text(stringResource(R.string.result_same), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            // Once the phone has more, looking again is not the thing to push.
                            Action(R.string.build, true, quiet = phone.inPlace is InPlace.Modified, onClick = model::build)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Action(text: Int, enabled: Boolean = true, quiet: Boolean = false, onClick: () -> Unit) = Button(
    onClick, Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled, shape = MaterialTheme.shapes.large,
    colors = if (quiet) ButtonDefaults.filledTonalButtonColors() else ButtonDefaults.buttonColors(),
) {
    if (text == R.string.build) {
        Icon(painterResource(R.drawable.ic_search), null, Modifier.size(21.dp))
        Spacer(Modifier.width(10.dp))
    }
    Text(stringResource(text), style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun NoticeCard(notice: Notice, report: ReportDone?, idle: Boolean, onReport: () -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val failed = notice is Notice.Failed
    val colors = MaterialTheme.colorScheme
    val on = if (failed) colors.onErrorContainer else colors.onSecondaryContainer
    Card(modifier, colors = CardDefaults.cardColors(containerColor = if (failed) colors.errorContainer else colors.secondaryContainer, contentColor = on)) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 14.dp, end = 8.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when (notice) {
                is Notice.Done -> {
                    Text(stringResource(doneText(notice.what)), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(if (notice.restarted) R.string.done_restarted else R.string.done_restart_phone), style = MaterialTheme.typography.bodyMedium)
                    if (!notice.synced) Text(stringResource(R.string.done_not_synced), style = MaterialTheme.typography.bodyMedium)
                    if (notice.crashes.isNotEmpty()) {
                        Text(stringResource(R.string.done_crashed, notice.crashes.size), style = MaterialTheme.typography.bodyMedium)
                        SelectionContainer { Text(notice.crashes.distinctBy { it.substringBefore(' ') }.joinToString("\n"), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                    }
                }
                is Notice.Failed -> {
                    Text(stringResource(failureText(notice.kind)), style = MaterialTheme.typography.titleMedium)
                    failureHelp(notice.kind)?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
                    if (notice.detail.isNotEmpty()) SelectionContainer { Text(notice.detail, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                }
            }
            // What went wrong goes into a file to send: the lines above are gone once this is closed.
            val reportable = notice is Notice.Failed || (notice as Notice.Done).crashes.isNotEmpty()
            if (reportable && report != null) ReportResult(report, on)
            Row(Modifier.align(Alignment.End)) {
                if (reportable) TextButton(onReport, enabled = idle, colors = ButtonDefaults.textButtonColors(contentColor = on)) { Text(stringResource(R.string.report_save)) }
                TextButton(onClose, colors = ButtonDefaults.textButtonColors(contentColor = on)) { Text(stringResource(R.string.close)) }
            }
        }
    }
}

/** Where the report was saved, with a way to send it; or why it was not saved. */
@Composable
internal fun ReportResult(report: ReportDone, color: androidx.compose.ui.graphics.Color) {
    val saved = report.saved
    if (saved == null) {
        Text(stringResource(R.string.report_failed, report.problem), style = MaterialTheme.typography.bodyMedium, color = color)
        return
    }
    val context = LocalContext.current
    Text(stringResource(R.string.report_saved, saved.name), style = MaterialTheme.typography.bodyMedium, color = color)
    TextButton(
        {
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("application/zip")
                .putExtra(android.content.Intent.EXTRA_STREAM, saved.uri).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { context.startActivity(android.content.Intent.createChooser(send, null)) }
        },
        colors = ButtonDefaults.textButtonColors(contentColor = color),
    ) { Text(stringResource(R.string.report_send)) }
}

/** The reasons sub-variants were left out for, each with how many, most first. */
@Composable
internal fun leftOutLines(reasons: List<String>): String {
    val resources = LocalResources.current
    return reasons.groupingBy(LeftOut::of).eachCount().entries.sortedByDescending { it.value }
        .joinToString("\n") { (kind, count) -> resources.getString(R.string.left_out_line, count, resources.getString(leftOutText(kind))) }
}

@Composable
private fun ConfirmDialog(what: Ask, state: UiState, onDismiss: () -> Unit, onConfirm: (backup: Boolean) -> Unit) {
    val phone = state.phone ?: return
    val writes = what == Ask.MODIFIED || what == Ask.STOCK
    // On until a backup exists, so the first write makes one without being asked.
    var backup by rememberSaveable { mutableStateOf(state.backup == null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    when (what) {
                        Ask.MODIFIED -> R.string.ask_modified
                        Ask.STOCK -> R.string.ask_stock
                        Ask.REMOVE -> R.string.ask_remove
                        Ask.RESTART -> R.string.ask_restart
                        Ask.REBOOT -> R.string.ask_reboot
                        Ask.CHANNELS, Ask.UPPER_LISTED -> R.string.ask_channels
                        Ask.UPPER_MAIN -> R.string.ask_upper_main
                    },
                ),
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (what == Ask.UPPER_MAIN) Text(stringResource(R.string.ask_upper_main_note))
                Text(stringResource(if (what == Ask.REBOOT) R.string.ask_reboot_note else if (phone.restartsModem) R.string.ask_signal else R.string.ask_phone_restart))
                if (writes) {
                    Text(stringResource(R.string.ask_undo))
                    Row(
                        Modifier.fillMaxWidth().toggleable(backup, role = Role.Switch, onValueChange = { backup = it }).padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.backup_first), style = MaterialTheme.typography.bodyLarge)
                            val last = state.backup
                            Text(
                                if (last == null) stringResource(R.string.backup_none)
                                else stringResource(R.string.backup_last, DateUtils.formatDateTime(LocalContext.current, last.madeAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(backup, null)
                    }
                }
            }
        },
        confirmButton = {
            Button({ onConfirm(writes && backup) }) {
                Text(
                    stringResource(
                        when (what) {
                            Ask.MODIFIED, Ask.STOCK, Ask.CHANNELS, Ask.UPPER_MAIN, Ask.UPPER_LISTED -> R.string.confirm_write
                            Ask.REMOVE -> R.string.confirm_remove
                            Ask.RESTART -> R.string.confirm_restart
                            Ask.REBOOT -> R.string.confirm_reboot
                        },
                    ),
                )
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
