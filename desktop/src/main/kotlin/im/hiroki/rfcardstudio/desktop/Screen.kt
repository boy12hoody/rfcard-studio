package im.hiroki.rfcardstudio.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import im.hiroki.rfcardstudio.rfcard.RfCardDonor
import im.hiroki.rfcardstudio.rfcard.RfCardEndc
import im.hiroki.rfcardstudio.rfcard.RfCardInspect
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Carrier
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Combo
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Counts
import im.hiroki.rfcardstudio.rfcard.RfCardNrca
import im.hiroki.rfcardstudio.rfcard.LeftOut

/** What the window can ask for. */
internal class Actions(
    val change: (Settings) -> Unit = {},
    val check: () -> Unit = {},
    val build: () -> Unit = {},
    val pick: (RfCardDonor.Candidate) -> Unit = {},
    val writeModified: () -> Unit = {},
    val writeStock: () -> Unit = {},
    val remove: () -> Unit = {},
    val discard: () -> Unit = {},
    val export: () -> Unit = {},
    val chooseFolder: () -> Unit = {},
    val dismissNotice: () -> Unit = {},
    val enterFtm: () -> Unit = {},
    val ftmScreenSeen: () -> Unit = {},
    val ftmNormalBoot: () -> Unit = {},
    val leaveFtm: () -> Unit = {},
)

private enum class Ask { MODIFIED, STOCK, REMOVE, FTM }

internal enum class Kind { LTE, ENDC, NRCA }

/** A combo and whether the original card lacks it. */
internal class Listed(val combo: Combo, val added: Boolean) {
    val length: Int = combo.carriers.sumOf { it.carriers }
}

/** The shown res's combos of a kind: added ones first, then the longest. */
internal fun listed(combos: List<Combo>, stock: List<Combo>): List<Listed> {
    val original = stock.mapTo(HashSet()) { it.name }
    return combos.map { Listed(it, it.name !in original) }
        .sortedWith(compareByDescending<Listed> { it.added }.thenByDescending { it.length }.thenBy { it.combo.carriers.first().band }.thenBy { it.combo.name })
}

private fun RfCardInspect.Contents.of(kind: Kind) = when (kind) {
    Kind.LTE -> lte
    Kind.ENDC -> endc
    Kind.NRCA -> nrca
}

private fun Counts.total(kind: Kind) = when (kind) {
    Kind.LTE -> lte
    Kind.ENDC -> endc
    Kind.NRCA -> nrca
}

@Composable
internal fun StudioScreen(state: UiState, actions: Actions, version: String, dark: Boolean? = null) {
    val words = remember(state.settings.language) { Words.of(state.settings.language) }
    var ask by remember { mutableStateOf<Ask?>(null) }
    var about by remember { mutableStateOf(false) }
    val theme: @Composable (@Composable () -> Unit) -> Unit = { content -> if (dark == null) StudioTheme(content = content) else StudioTheme(dark, content) }
    theme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Row(Modifier.fillMaxSize()) {
                Side(state, actions, words, Modifier.width(430.dp).fillMaxHeight(), onAsk = { ask = it }, onAbout = { about = true })
                VerticalDivider()
                Main(state, actions, words, Modifier.weight(1f).fillMaxHeight())
            }
        }
        ask?.let { asked ->
            AlertDialog(
                onDismissRequest = { ask = null },
                title = {
                    Text(
                        when (asked) {
                            Ask.MODIFIED -> words.askModified
                            Ask.STOCK -> words.askStock
                            Ask.REMOVE -> words.askRemove
                            Ask.FTM -> words.askFtm
                        },
                    )
                },
                text = { Text(if (asked == Ask.FTM) words.askFtmText else words.askEffect + "\n\n" + words.askUndo) },
                confirmButton = {
                    Button({
                        ask = null
                        when (asked) {
                            Ask.MODIFIED -> actions.writeModified()
                            Ask.STOCK -> actions.writeStock()
                            Ask.REMOVE -> actions.remove()
                            Ask.FTM -> actions.enterFtm()
                        }
                    }) {
                        Text(
                            when (asked) {
                                Ask.REMOVE -> words.confirmRemove
                                Ask.FTM -> words.confirmRestart
                                else -> words.confirmWrite
                            },
                        )
                    }
                },
                dismissButton = { TextButton({ ask = null }) { Text(words.cancel) } },
            )
        }
        if (about) {
            AlertDialog(
                onDismissRequest = { about = false },
                title = { Text("RFCard Studio") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(words.aboutVersion(version), style = MaterialTheme.typography.bodyMedium)
                        Text(words.aboutTested, style = MaterialTheme.typography.bodyMedium)
                        Text(words.aboutLicense, style = MaterialTheme.typography.bodyMedium)
                        Text("https://github.com/jason5545/rfcard-studio", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        Text(words.language, style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((code, label) in listOf("" to words.languageAuto, "en" to "English", "zh-Hant" to "正體中文")) {
                                FilterChip(state.settings.language == code, { actions.change(state.settings.copy(language = code)) }, { Text(label) })
                            }
                        }
                    }
                },
                confirmButton = { TextButton({ about = false }) { Text(words.close) } },
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Left: the card, how the phone is reached, what is built, and what goes to the phone.

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Side(state: UiState, actions: Actions, words: Words, modifier: Modifier, onAsk: (Ask) -> Unit, onAbout: () -> Unit) {
    val settings = state.settings
    val idle = state.step == null
    val phone = state.phone
    val cards = phone?.cards
    val preview = state.preview
    val scroll = rememberScrollState()
    // How the phone is reached takes room; once it and its cards are read, a line says it until it is asked for again.
    var setup by remember { mutableStateOf(cards == null) }
    LaunchedEffect(cards != null) { setup = cards == null }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(18.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Face(state, words)

            if (state.ftm == Ftm.ON) {
                Column(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.secondaryContainer).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(words.ftmOnNote, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    Button(actions.leaveFtm, Modifier.fillMaxWidth(), enabled = idle) { Text(words.ftmLeave) }
                }
            }

            if (!setup) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        listOf(
                            if (settings.way == Way.USB) words.wayUsb + (settings.port.takeIf { it.isNotBlank() && it != "auto" }?.let { " $it" } ?: "") else words.wayAdb,
                            if (settings.cardsSource == CardsFrom.PHONE) words.fromPhone else settings.folder.substringAfterLast('/').substringAfterLast('\\'),
                        ).joinToString("  ·  "),
                        Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton({ setup = true }, enabled = idle) { Text(words.changeSetup) }
                }
            } else {
                Part(words.connection) {
                    Column(Modifier.selectableGroup()) {
                        Choice(settings.way == Way.USB, words.wayUsb, words.wayUsbNote, idle) { actions.change(settings.copy(way = Way.USB)) }
                        if (settings.way == Way.USB) {
                            OutlinedTextField(
                                settings.port, { actions.change(settings.copy(port = it)) }, Modifier.fillMaxWidth().padding(start = 40.dp, bottom = 8.dp),
                                enabled = idle, singleLine = true, label = { Text(words.port) }, supportingText = { Text(words.portNote) },
                            )
                            if (state.ftm == null) {
                                Column(Modifier.padding(start = 40.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    OutlinedButton({ onAsk(Ask.FTM) }, enabled = idle) { Text(words.ftmEnter) }
                                    Quiet(words.ftmEnterNote)
                                }
                            }
                        }
                        Choice(settings.way == Way.ADB, words.wayAdb, words.wayAdbNote, idle) { actions.change(settings.copy(way = Way.ADB)) }
                    }
                }

                Part(words.cardFiles) {
                    Column(Modifier.selectableGroup()) {
                        if (settings.way == Way.ADB) {
                            Choice(settings.cardsFrom == CardsFrom.PHONE, words.fromPhone, null, idle) { actions.change(settings.copy(cardsFrom = CardsFrom.PHONE)) }
                            Choice(settings.cardsFrom == CardsFrom.FOLDER, words.fromFolder, null, idle) { actions.change(settings.copy(cardsFrom = CardsFrom.FOLDER)) }
                        }
                    }
                    if (settings.cardsSource == CardsFrom.FOLDER) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                settings.folder.ifBlank { words.folderNone }, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium, fontFamily = if (settings.folder.isBlank()) null else FontFamily.Monospace,
                                color = if (settings.folder.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            )
                            OutlinedButton(actions.chooseFolder, enabled = idle) { Text(words.choose) }
                        }
                        Quiet(words.folderNote)
                    }
                }

            }

            if (phone == null) {
                Button(actions.check, Modifier.fillMaxWidth(), enabled = idle) { Text(words.read) }
            } else {
                OutlinedButton(actions.check, Modifier.fillMaxWidth(), enabled = idle) { Text(words.checkAgain) }
            }

            phone?.cardsProblem?.let { problem ->
                Column(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.errorContainer).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(words.failure(problem.problem), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                    val more = listOfNotNull(words.help(problem.problem), problem.detail.takeIf { it.isNotBlank() }).joinToString("\n")
                    if (more.isNotEmpty()) Text(more, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }

            if (cards != null) {
                Part(words.options) {
                    val options = settings.options
                    fun set(next: Options) = actions.change(settings.copy(options = next))
                    Toggle(words.optionEndc, words.optionEndcNote, options.endc, idle) { set(options.copy(endc = it)) }
                    Toggle(words.optionNrca, words.optionNrcaNote, options.nrca, idle) { set(options.copy(nrca = it)) }
                    Toggle(words.optionUlCa, words.optionUlCaNote, options.ulCa, idle) { set(options.copy(ulCa = it)) }
                    Toggle(words.optionLowerMimo, words.optionLowerMimoNote, options.lowerMimo, idle) { set(options.copy(lowerMimo = it)) }
                    cards.builtInPack?.let { pack ->
                        val fiveG = options.endc || options.nrca
                        Toggle(
                            words.builtIn5g, if (fiveG) words.builtInNote(pack.ids.size) else words.builtInNeeds5g,
                            options.useBuiltInPack && fiveG, idle && fiveG,
                        ) { set(options.copy(useBuiltInPack = it)) }
                    }
                    Button(actions.build, Modifier.fillMaxWidth().padding(top = 6.dp), enabled = idle) { Text(words.build) }
                }
            }

            val choice = state.choice
            if (choice != null && cards != null) {
                if (preview == null) {
                    Quiet(words.resultNone)
                } else {
                    // What goes to the phone comes before where it is from: with forty cards that list is long.
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (preview.same) Quiet(words.resultSame)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button({ onAsk(Ask.MODIFIED) }, Modifier.weight(1f), enabled = idle && !preview.same) { Text(words.write) }
                            OutlinedButton(actions.export, enabled = idle) { Text(words.export) }
                            TextButton(actions.discard, enabled = idle) { Text(words.discard) }
                        }
                        Quiet(words.exportNote)
                    }
                    Sources(choice, preview.candidate, idle, words, actions.pick)
                }
            }

            if (phone != null) {
                Part(words.restoreTitle) {
                    Quiet(words.restoreNote)
                    OutlinedButton({ onAsk(Ask.REMOVE) }, Modifier.fillMaxWidth(), enabled = idle && (phone.res != null || phone.cmn != null)) { Text(words.remove) }
                    if (cards != null && cards.inPlace == RfCardInspect.InPlace.None) {
                        Quiet(words.stockNote)
                        OutlinedButton({ onAsk(Ask.STOCK) }, Modifier.fillMaxWidth(), enabled = idle) { Text(words.writeStock) }
                    }
                }
            }

            TextButton(onAbout, Modifier.align(Alignment.End)) { Text(words.about) }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

@Composable
private fun Face(state: UiState, words: Words) {
    val phone = state.phone
    val cards = phone?.cards
    val preview = state.preview?.takeIf { !it.same }
    val (label, note, warn) = when {
        phone == null -> Triple(words.labelNone, words.noteNone, false)
        preview != null -> Triple(words.labelPreview, words.notePreview, false)
        cards == null -> if (phone.res != null || phone.cmn != null) Triple("", words.inPlaceUnknown, false) else Triple("", words.inPlaceUnknownNone, false)
        else -> when (cards.inPlace) {
            RfCardInspect.InPlace.None -> Triple(words.labelStock, words.inPlaceNone, false)
            RfCardInspect.InPlace.Half -> Triple(words.labelProblem, words.inPlaceHalf, true)
            RfCardInspect.InPlace.Stock -> Triple(words.labelStock, words.inPlaceStock, false)
            is RfCardInspect.InPlace.Modified -> Triple(words.labelModified, if (cards.subBands) words.inPlaceSubbands else words.inPlaceModified, false)
            RfCardInspect.InPlace.Unreadable -> Triple(words.labelProblem, words.inPlaceUnreadable, true)
        }
    }
    val accent = when {
        warn -> Color(0xFFFFA99D)
        preview != null -> Board.copper
        else -> Board.onFace
    }
    Column(
        Modifier.fillMaxWidth().clip(CutCornerShape(topEnd = 22.dp)).background(Board.face).padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(
                    listOf("RF CARD", if (state.settings.way == Way.USB) "DIAG" else "ADB").joinToString("  /  "),
                    color = Board.onFaceQuiet, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, letterSpacing = 0.6.sp,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(phone?.card ?: "----", fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 48.sp, lineHeight = 52.sp, color = if (phone == null) Board.faceQuiet else Board.onFace)
                    Text(label, color = accent, style = MaterialTheme.typography.titleSmall)
                }
            }
            Traces()
        }
        Text(note, style = MaterialTheme.typography.bodyMedium, color = if (warn) accent else Board.onFaceQuiet)
        if (state.restartDue) Text(words.restartDue, style = MaterialTheme.typography.bodyMedium, color = Board.copper)
    }
}

// The four traces of the launcher icon's contacts.
@Composable
private fun Traces() {
    Canvas(Modifier.size(76.dp, 56.dp)) {
        val stroke = Stroke(1.5.dp.toPx())
        for (i in 0..3) {
            val x = (51 - 14 * i).dp.toPx()
            val y = (34 - 7 * i).dp.toPx()
            val tint = if (i == 3) Board.copper else Board.faceQuiet
            val path = Path().apply {
                moveTo(x, size.height)
                lineTo(x, y + 12.dp.toPx())
                lineTo(x + 12.dp.toPx(), y)
                lineTo(size.width, y)
            }
            drawPath(path, tint, style = stroke)
            drawCircle(tint, 3.dp.toPx(), Offset(x, size.height - 3.dp.toPx()))
            drawCircle(Board.face, 1.25.dp.toPx(), Offset(x, size.height - 3.dp.toPx()))
        }
    }
}

@Composable
private fun Part(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

@Composable
private fun Quiet(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Choice(selected: Boolean, title: String, note: String?, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected, null, Modifier.padding(start = 8.dp, top = 1.dp), enabled = enabled)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (note != null && selected) Quiet(note)
        }
    }
}

@Composable
private fun Toggle(title: String, note: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Quiet(note)
        }
        Switch(checked, null, enabled = enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Sources(choice: RfCardDonor.Choice, picked: RfCardDonor.Candidate, idle: Boolean, words: Words, onPick: (RfCardDonor.Candidate) -> Unit) = Part(words.sources) {
    Quiet(words.sourcesNote)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choice.merged?.let { FilterChip(picked === it, { onPick(it) }, { Text(words.sourcesAll) }, enabled = idle) }
        for (candidate in choice.ranked.filter { it.result.accepted }) FilterChip(picked === candidate, { onPick(candidate) }, { Text(candidate.card) }, enabled = idle)
    }
    val summary = picked.result.summary ?: return@Part
    if (picked === choice.merged) {
        val from = summary.addedByDonor.keys + summary.endc?.addedByDonor.orEmpty().keys + summary.nrca?.addedByDonor.orEmpty().keys
        Column(Modifier.fillMaxWidth()) {
            SourceRow(listOf("RF", words.lteCa, words.enDc, words.nrCa), header = true)
            for (card in from) {
                val counts = listOf(summary.addedByDonor[card], summary.endc?.addedByDonor?.get(card), summary.nrca?.addedByDonor?.get(card))
                if (counts.any { (it ?: 0) > 0 }) SourceRow(listOf(card) + counts.map { if (it == null || it == 0) "—" else "+$it" })
            }
        }
    } else picked.rffe?.let { Quiet(words.sourceMatch(it.exactDeviceMatches, it.scanDevices)) }
    val skipped = summary.endc?.skippedDonors.orEmpty()
    val nrcaSkipped = summary.nrca?.skippedDonors.orEmpty()
    val lines = buildList {
        if (RfCardEndc.NO_ENDC in skipped.values) add(words.endcNone)
        skipped.filterValues { it != RfCardEndc.NO_ENDC && it != RfCardEndc.NO_DONOR_ENDC }.keys.forEach { add(words.endcSkipped(it)) }
        if (RfCardNrca.NO_NRCA in nrcaSkipped.values) add(words.nrcaNone)
        nrcaSkipped.filterValues { it != RfCardNrca.NO_NRCA && it != RfCardNrca.NO_DONOR_NRCA }.keys.forEach { add(words.nrcaSkipped(it)) }
    }
    if (lines.isNotEmpty()) Quiet(lines.joinToString("\n"))
    val left = picked.result.rejectedRecords.map { it.reason } + summary.endc?.dropped.orEmpty().map { it.reason } + summary.nrca?.dropped.orEmpty().map { it.reason }
    if (left.isNotEmpty()) {
        Text(words.leftOut, style = MaterialTheme.typography.titleSmall)
        Quiet(left.groupingBy(LeftOut::of).eachCount().entries.sortedByDescending { it.value }.joinToString("\n") { (kind, count) -> words.leftOutLine(count, words.leftOutText(kind)) })
    }
}

@Composable
private fun SourceRow(values: List<String>, header: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        values.forEachIndexed { index, value ->
            Text(
                value, Modifier.weight(1f), textAlign = if (index == 0) TextAlign.Start else TextAlign.End,
                style = if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
                fontFamily = if (header) null else Print, fontWeight = if (header) null else FontWeight.Medium, fontSize = if (header) 12.sp else 17.sp,
                color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Right: what the card holds, or would hold.

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Main(state: UiState, actions: Actions, words: Words, modifier: Modifier) {
    val cards = state.phone?.cards
    val preview = state.preview
    Column(modifier) {
        state.step?.let { step ->
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
                Text(words.step(step), Modifier.padding(horizontal = 22.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        state.notice?.let { Banner(it, words, actions.dismissNotice) }
        if (state.ftm == Ftm.ASKED) FtmAsked(words, actions, state.step == null)
        if (cards == null) {
            Start(words, Modifier.fillMaxSize())
            return@Column
        }
        val shown = preview?.contents ?: (cards.inPlace as? RfCardInspect.InPlace.Modified)?.contents ?: cards.stock
        var kind by remember { mutableStateOf(Kind.LTE) }
        var bands by remember(kind) { mutableStateOf(emptySet<String>()) }
        var onlyAdded by remember { mutableStateOf(false) }
        Tabs(kind, shown.counts, cards.stock.counts, words) { kind = it }
        val all = remember(shown, kind) { listed(shown.of(kind), cards.stock.of(kind)) }
        val inKind = remember(all) { all.flatMap { it.combo.carriers }.distinctBy { it.bandName }.sortedWith(compareBy<Carrier> { it.nr }.thenBy { it.band }) }
        val anyAdded = all.any { it.added }
        val rows = all.filter { item -> (!onlyAdded || !anyAdded || item.added) && bands.all { band -> item.combo.carriers.any { it.bandName == band } } }
        Column(Modifier.padding(horizontal = 22.dp)) {
            if (inKind.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    for (band in inKind) Band(band, band.bandName in bands) { name -> bands = if (name in bands) bands - name else bands + name }
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(words.listCount(rows.size), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                for ((range, label) in listOf(Range.LOW to words.rangeLow, Range.MID to words.rangeMid, Range.HIGH to words.rangeHigh, Range.C_BAND to words.rangeCBand)) {
                    Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(9.dp).background(range.tint))
                        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (bands.isNotEmpty()) TextButton({ bands = emptySet() }) { Text(words.clearBands + " (${bands.size})") }
                if (anyAdded) {
                    Row(
                        Modifier.toggleable(onlyAdded, role = Role.Checkbox, onValueChange = { onlyAdded = it }).heightIn(min = 44.dp).padding(start = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Checkbox(onlyAdded, null)
                        Text(words.onlyAdded, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        HorizontalDivider()
        if (rows.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (all.isEmpty()) words.emptyKind else words.noMatch, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            val grid = rememberLazyGridState()
            Box(Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    GridCells.Adaptive(330.dp), Modifier.fillMaxSize().padding(horizontal = 22.dp), grid,
                    horizontalArrangement = Arrangement.spacedBy(26.dp),
                ) {
                    items(rows, key = { it.combo.name }) { ComboRow(it, anyAdded) }
                }
                VerticalScrollbar(rememberScrollbarAdapter(grid), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

/** After `adb reboot ftm`: only the person at the phone sees what came of it, so the window asks. */
@Composable
private fun FtmAsked(words: Words, actions: Actions, idle: Boolean) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh).padding(horizontal = 22.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(words.ftmAskedTitle, style = MaterialTheme.typography.titleMedium)
        Quiet(words.ftmAskedNote)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f).clip(MaterialTheme.shapes.medium).background(Board.ink).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(words.ftmSeen, style = MaterialTheme.typography.titleSmall, color = Board.onFace)
                Text(words.ftmSeenNote, style = MaterialTheme.typography.bodySmall, color = Board.onFaceQuiet)
                Button(actions.ftmScreenSeen, enabled = idle) { Text(words.ftmSeenButton) }
            }
            Column(Modifier.weight(1f).clip(MaterialTheme.shapes.medium).background(colors.surfaceVariant).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(words.ftmNormal, style = MaterialTheme.typography.titleSmall)
                Text(words.ftmNormalNote, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                OutlinedButton(actions.ftmNormalBoot, enabled = idle) { Text(words.ftmNormalButton) }
            }
        }
        TextButton(actions.leaveFtm, enabled = idle) { Text(words.ftmLeave) }
    }
}

@Composable
private fun Start(words: Words, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 520.dp).padding(28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(words.startTitle, style = MaterialTheme.typography.headlineSmall)
            words.startSteps.forEachIndexed { index, step ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                    Text("${index + 1}", fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 26.sp, color = MaterialTheme.colorScheme.primary)
                    Text(step, Modifier.padding(top = 3.dp), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
private fun Banner(notice: Notice, words: Words, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val failed = notice is Notice.Failed
    Row(
        Modifier.fillMaxWidth().background(if (failed) colors.errorContainer else colors.secondaryContainer).padding(start = 22.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (failed) colors.onErrorContainer else colors.onSecondaryContainer
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val (title, lines) = when (notice) {
                is Notice.Done -> words.done(notice.what) to listOfNotNull(
                    words.doneRestartPhone, words.doneNotSynced.takeIf { !notice.synced }, notice.backup?.let(words::doneKept),
                )
                is Notice.Saved -> words.saved(notice.folder) to emptyList()
                Notice.FtmClosed -> words.ftmClosed to listOf(words.ftmClosedHelp)
                Notice.FtmLeft -> words.ftmLeft to emptyList()
                is Notice.Failed -> words.failure(notice.problem) to listOfNotNull(words.help(notice.problem), notice.detail.takeIf { it.isNotBlank() })
            }
            Text(title, style = MaterialTheme.typography.titleSmall, color = tint)
            for (line in lines) Text(line, style = MaterialTheme.typography.bodySmall, color = tint)
        }
        TextButton(onDismiss) { Text(words.close) }
    }
}

@Composable
private fun Tabs(kind: Kind, shown: Counts, stock: Counts, words: Words, onKind: (Kind) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        for (each in Kind.entries) {
            val selected = each == kind
            val total = shown.total(each)
            val delta = total - stock.total(each)
            val label = when (each) {
                Kind.LTE -> words.lteCa
                Kind.ENDC -> words.enDc
                Kind.NRCA -> words.nrCa
            }
            Column(
                Modifier.weight(1f).selectable(selected, role = Role.Tab, onClick = { onKind(each) }).background(if (selected) colors.surfaceContainerHighest else Color.Transparent),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(label, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelLarge, color = if (selected) colors.onSurface else colors.onSurfaceVariant)
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(total.toString(), fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 32.sp, lineHeight = 36.sp)
                    if (shown != stock) {
                        Text(
                            if (delta > 0) "+$delta" else if (delta == 0) "—" else delta.toString(), Modifier.padding(bottom = 4.dp),
                            fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 20.sp,
                            color = if (delta > 0) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
                Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(3.dp).background(if (selected) colors.primary else Color.Transparent))
            }
        }
    }
}

@Composable
private fun Band(band: Carrier, selected: Boolean, toggle: (String) -> Unit) {
    Column(
        Modifier.widthIn(min = 44.dp).clip(MaterialTheme.shapes.small).background(if (selected) band.range.tint else MaterialTheme.colorScheme.surfaceVariant)
            .toggleable(selected, role = Role.Checkbox, onValueChange = { toggle(band.bandName) }),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(24.dp, 3.dp).background(if (selected) Board.ink else band.range.tint))
        Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
            Text(
                band.bandName, fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 20.sp,
                color = if (selected) Board.ink else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComboRow(listed: Listed, mark: Boolean) {
    val combo = listed.combo
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        // A carrier's width stands for how many carriers it is.
        val unit = when {
            listed.length > 6 -> 34.dp
            listed.length > 5 -> 40.dp
            else -> 46.dp
        }
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            combo.carriers.forEach { carrier ->
                val tint = carrier.range.tint
                Box(
                    Modifier.widthIn(min = unit * carrier.carriers).heightIn(min = 32.dp).background(tint.copy(alpha = 0.21f), RoundedCornerShape(4.dp))
                        .drawBehind { drawRect(tint, Offset(3.dp.toPx(), size.height - 3.dp.toPx()), Size(size.width - 6.dp.toPx(), 3.dp.toPx())) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(carrier.label, Modifier.padding(start = 3.dp, end = 3.dp, bottom = 3.dp), fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 21.sp)
                }
            }
        }
        Text(
            "×${combo.variants}", Modifier.widthIn(min = 36.dp).padding(start = 4.dp), textAlign = TextAlign.End,
            fontFamily = Print, fontWeight = FontWeight.Medium, fontSize = 16.sp, color = colors.onSurfaceVariant,
        )
        if (mark) Box(Modifier.padding(start = 6.dp).size(7.dp).background(if (listed.added) colors.primary else Color.Transparent, RoundedCornerShape(2.dp)))
    }
}
