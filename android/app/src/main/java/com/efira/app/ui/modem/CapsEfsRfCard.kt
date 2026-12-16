package com.efira.app.ui.modem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.qc.EfsStat
import com.efira.app.modem.qc.RfFrontEnds
import com.efira.app.modem.qc.rfcard.RfCardDonor
import com.efira.app.modem.qc.rfcard.RfCardGenerator
import com.efira.app.modem.qc.rfcard.RfCardMbn
import com.efira.app.modem.qc.rfcard.RfCardOverride
import com.efira.app.modem.qc.rfcard.RfCardPhone
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.settings.SwitchRow
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The phone's RF cards as read for a build: the active card's MBN, and the donor choice over the others. */
private class RfCardRead(val card: String, val base: ByteArray, val choice: RfCardDonor.Choice?)

/**
 * RF card override (modem/qc/rfcard): the modem reads `/rfc/<card>_0_res.dat` + `_cmn.dat` from EFS instead of its
 * RF card MBN when both are there. Builds a res with more LTE CA combos (routes taken from a donor card), writes the
 * stock pair or the modified one, or removes the override. Writes go through the editor ([EfsEditor.run]: locked
 * until unlocked, after the partition backup it offers); the restart row above the views follows a write.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.EfsRfCard(modem: ModemMonitor, visible: Boolean, editor: EfsEditor) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
    var card by remember { mutableStateOf<String?>(null) }
    var resStat by remember { mutableStateOf<EfsStat?>(null) }
    var cmnStat by remember { mutableStateOf<EfsStat?>(null) }
    var looked by remember { mutableStateOf(false) }
    var lookError by remember { mutableStateOf<String?>(null) }
    var targetsText by rememberSaveable { mutableStateOf(RfCardGenerator.DEFAULT_TARGETS.joinToString(", ")) }
    var ulCa by rememberSaveable { mutableStateOf(RfCardGenerator.DEFAULT_UL_CA) }
    var lowerMimo by rememberSaveable { mutableStateOf(RfCardGenerator.DEFAULT_LOWER_MIMO) }
    var endc by rememberSaveable { mutableStateOf(RfCardGenerator.DEFAULT_ENDC) }
    var read by remember { mutableStateOf<RfCardRead?>(null) }
    var donor by remember { mutableStateOf<String?>(null) }
    var building by remember { mutableStateOf(false) }
    var buildError by remember { mutableStateOf<String?>(null) }
    var turn by remember { mutableStateOf(0) }
    // rffe_scan.dat as read for the card number, kept for the donor choice; or why it could not be read.
    var scanBytes by remember { mutableStateOf<ByteArray?>(null) }
    var scanError by remember { mutableStateOf<String?>(null) }
    val (targets, notTargets) = RfCardGenerator.parseTargets(targetsText)

    suspend fun look() {
        lookError = null
        try {
            val scan = try {
                modem.efsRead(RfFrontEnds.SCAN, SCAN_MAX).also { scanError = if (it == null) context.getString(R.string.efs_rfcard_scan_absent) else null }
            } catch (failure: Exception) {
                scanError = failure.message ?: failure.javaClass.simpleName
                null
            }
            scanBytes = scan
            val found = scan?.let(RfFrontEnds::fromScan)?.card?.let(RfCardPhone::cardId)
            card = found
            resStat = found?.let { modem.efsStat(RfCardPhone.resPath(it)) }
            cmnStat = found?.let { modem.efsStat(RfCardPhone.cmnPath(it)) }
        } catch (failure: Exception) {
            lookError = failure.message ?: failure.javaClass.simpleName
        }
        looked = true
    }
    LaunchedEffect(visible, turn) { if (visible) look() }

    /** Reads the active card's MBN and, with [withDonors], every other card for the donor choice. Blocking. */
    fun readCards(active: String, withDonors: Boolean, scan: ByteArray? = null, scanProblem: String? = null): RfCardRead {
        val listed = RfCardPhone.list()
        val basePath = listed[active] ?: throw java.io.IOException(context.getString(R.string.efs_rfcard_no_mbn, active))
        val paths = if (withDonors) listed.values else listOf(basePath)
        val mbns = RfCardPhone.read(paths)
        val base = mbns.getValue(basePath)
        val choice = if (withDonors) RfCardDonor.choose(active, base, listed.mapValues { mbns.getValue(it.value) }, targets, scan, scanProblem, ulCa, lowerMimo, endc) else null
        return RfCardRead(active, base, choice)
    }

    /** The stock res + cmn of the active card in the EFS layout (the MBN's DATs minus their metadata byte). */
    fun stockPair(base: ByteArray, active: String): Pair<ByteArray, ByteArray> {
        val dats = RfCardMbn.rfcardDats(base)
        val res = dats.firstOrNull { it.path == RfCardPhone.resPath(active) } ?: throw java.io.IOException("${RfCardPhone.resPath(active)} is not in the MBN")
        val cmn = dats.firstOrNull { it.path == RfCardPhone.cmnPath(active) } ?: throw java.io.IOException("${RfCardPhone.cmnPath(active)} is not in the MBN")
        return res.efs to cmn.efs
    }

    val override = remember(modem) {
        RfCardOverride(object : RfCardOverride.Files {
            override suspend fun write(path: String, content: ByteArray) = modem.efsWrite(path, content, item = false)
            override suspend fun read(path: String, max: Int) = modem.efsRead(path, max)
            override suspend fun remove(path: String) {
                modem.efsRemove(path)
            }
        })
    }

    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = maxOf(LocalCapsBottom.current, keyboard + 8.dp))) {
        LockedNote(editor)
        EfsNote(stringResource(R.string.efs_rfcard_note))
        Warnings()

        // The active card and whether its override is there.
        val active = card
        lookError?.let { Problem(it) }
        when {
            !looked -> EfsNote(stringResource(R.string.modem_caps_reading))
            active == null -> Problem(stringResource(R.string.efs_rfcard_no_card))
            else -> {
                Line(stringResource(R.string.efs_rfcard_card), active)
                Line(RfCardPhone.resPath(active), present(resStat))
                Line(RfCardPhone.cmnPath(active), present(cmnStat))
                if ((resStat == null) != (cmnStat == null)) Problem(stringResource(R.string.efs_rfcard_half))
            }
        }

        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f), Modifier.padding(top = 10.dp))
        Text(stringResource(R.string.efs_rfcard_targets), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        AppTextField(
            targetsText, { targetsText = it; read = null; donor = null }, RfCardGenerator.DEFAULT_TARGETS.first(),
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false), textStyle = AppType.monoSm,
        )
        if (notTargets.isNotEmpty()) Problem(stringResource(R.string.efs_rfcard_bad_targets, notTargets.joinToString(", ")))
        SwitchRow(stringResource(R.string.efs_rfcard_ul_ca), stringResource(R.string.efs_rfcard_ul_ca_hint), ulCa, enabled = !building) {
            ulCa = it
            read = null
            donor = null
        }
        SwitchRow(stringResource(R.string.efs_rfcard_lower_mimo), stringResource(R.string.efs_rfcard_lower_mimo_hint), lowerMimo, enabled = !building) {
            lowerMimo = it
            read = null
            donor = null
        }
        SwitchRow(stringResource(R.string.efs_rfcard_endc), stringResource(R.string.efs_rfcard_endc_hint), endc, enabled = !building) {
            endc = it
            read = null
            donor = null
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallButton(stringResource(R.string.efs_rfcard_defaults), enabled = !building) { targetsText = RfCardGenerator.DEFAULT_TARGETS.joinToString(", "); read = null; donor = null }
            AppButton(stringResource(R.string.efs_rfcard_build), {
                val forCard = active ?: return@AppButton
                val scan = scanBytes
                val scanProblem = scanError
                building = true
                buildError = null
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { readCards(forCard, withDonors = true, scan, scanProblem) } }
                        .onSuccess { read = it; donor = (it.choice?.merged ?: it.choice?.best)?.card }
                        .onFailure { read = null; donor = null; buildError = it.message ?: it.javaClass.simpleName }
                    building = false
                }
            }, kind = ButtonKind.OUTLINE, height = 32.dp, enabled = active != null && !building && targets.isNotEmpty() && notTargets.isEmpty(), loading = building)
        }
        buildError?.let { Problem(it) }

        // The build: the donor (others that work can be picked), its summary or why nothing was built.
        val built = read?.takeIf { it.card == active }
        val choice = built?.choice
        val picked = choice?.merged?.takeIf { it.card == donor } ?: choice?.ranked?.firstOrNull { it.card == donor }
        if (choice != null) {
            val accepted = choice.ranked.filter { it.result.accepted }
            if (accepted.isEmpty()) {
                Problem(stringResource(R.string.efs_rfcard_no_donor, choice.ranked.size))
                for (candidate in choice.ranked) {
                    val reasons = candidate.result.rejections
                    val more = if (reasons.size > REASONS_SHOWN) "\n" + stringResource(R.string.efs_rfcard_more, reasons.size - REASONS_SHOWN) else ""
                    EfsNote("${candidate.card}: " + reasons.take(REASONS_SHOWN).joinToString("\n") + more)
                }
            } else {
                Text(stringResource(R.string.efs_rfcard_donor), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
                FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    choice.merged?.let { merged ->
                        ChoicePill(merged.card == donor, stringResource(R.string.efs_rfcard_donor_merged), { donor = merged.card })
                    }
                    for (candidate in accepted) {
                        val rffe = candidate.rffe
                        val label = if (rffe != null) stringResource(R.string.efs_rfcard_donor_rffe, candidate.card, rffe.exactDeviceMatches, rffe.scanDevices) else candidate.card
                        ChoicePill(candidate.card == donor, label, { donor = candidate.card })
                    }
                }
                if (choice.merged != null) EfsNote(stringResource(R.string.efs_rfcard_donor_merged_note))
                val scanProblem = choice.scanProblem
                if (scanProblem == null) {
                    EfsNote(stringResource(R.string.efs_rfcard_donor_note, accepted.size, choice.ranked.size))
                } else {
                    EfsNote(stringResource(R.string.efs_rfcard_donor_note_noscan, accepted.size, choice.ranked.size))
                    Problem(stringResource(R.string.efs_rfcard_scan_unused, scanProblem))
                }
                accepted.filter { it.rffeProblem != null }.forEach { Problem(stringResource(R.string.efs_rfcard_rffe_unread, it.card, it.rffeProblem.orEmpty())) }
            }
        }
        picked?.let { BuildSummary(it) }

        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f), Modifier.padding(top = 10.dp))
        Text(stringResource(R.string.efs_rfcard_write_title), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        val modified = picked?.result?.takeIf { it.accepted }
        FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallButton(stringResource(R.string.efs_rfcard_write_stock), enabled = editor.unlocked && !editor.busy && active != null) {
                val forCard = active ?: return@SmallButton
                editor.run(context.getString(R.string.efs_rfcard_wrote_stock, forCard), { look() }) {
                    val base = read?.takeIf { it.card == forCard }?.base ?: withContext(Dispatchers.IO) { readCards(forCard, withDonors = false).base }
                    val (res, cmn) = stockPair(base, forCard)
                    override.write(forCard, res, cmn)
                    context.getString(R.string.efs_rfcard_wrote_note, res.size, cmn.size)
                }
            }
            SmallButton(stringResource(R.string.efs_rfcard_write_modified), enabled = editor.unlocked && !editor.busy && active != null && modified != null) {
                val forCard = active ?: return@SmallButton
                val result = modified ?: return@SmallButton
                val base = built?.base ?: return@SmallButton
                val donorCard = if (picked.card == RfCardDonor.MERGED) donorsOf(picked).joinToString(" + ") else picked.card
                editor.run(context.getString(R.string.efs_rfcard_wrote_modified, forCard, donorCard), { look() }) {
                    val (_, cmn) = stockPair(base, forCard)
                    val res = result.efsRes!!
                    override.write(forCard, res, cmn)
                    context.getString(R.string.efs_rfcard_wrote_note, res.size, cmn.size)
                }
            }
            SmallButton(stringResource(R.string.efs_rfcard_remove), danger = true, enabled = editor.unlocked && !editor.busy && active != null && (resStat != null || cmnStat != null)) {
                val forCard = active ?: return@SmallButton
                editor.run(context.getString(R.string.efs_rfcard_removed, forCard), { look() }) {
                    override.remove(forCard)
                    null
                }
            }
        }
        EfsNote(stringResource(R.string.efs_rfcard_write_note))
    }
}

@Composable
private fun Warnings() {
    val colors = appColors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .background(colors.amber.copy(alpha = if (colors.isDark) 0.14f else 0.1f), RoundedCornerShape(10.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (text in listOf(R.string.efs_rfcard_warn_signal, R.string.efs_rfcard_warn_tested, R.string.efs_rfcard_warn_network)) {
            Text("• " + stringResource(text), style = AppType.xs, color = colors.foreground)
        }
    }
}

@Composable
private fun Line(label: String, value: String) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = AppType.monoXs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
        // A long value (route rows of several tables) wraps itself instead of squeezing the label to one letter a line.
        Text(value, style = AppType.sm, color = colors.foreground, textAlign = TextAlign.End, modifier = Modifier.padding(start = 8.dp).weight(2f, fill = false))
    }
}

@Composable
private fun present(stat: EfsStat?): String =
    if (stat == null) stringResource(R.string.efs_rfcard_absent) else stringResource(R.string.efs_rfcard_present, stat.size)

/** The cards a merged build took anything from, in the order they were used. */
private fun donorsOf(candidate: RfCardDonor.Candidate): List<String> {
    val summary = candidate.result.summary ?: return emptyList()
    return summary.addedByDonor.keys.filter { (summary.addedByDonor[it] ?: 0) + (summary.endc?.addedByDonor?.get(it) ?: 0) > 0 }
}

@Composable
private fun BuildSummary(candidate: RfCardDonor.Candidate) {
    val colors = appColors
    val context = LocalContext.current
    val result = candidate.result
    val summary = result.summary ?: return
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        if (candidate.card == RfCardDonor.MERGED) {
            for (card in donorsOf(candidate)) {
                Line(card, stringResource(R.string.efs_rfcard_donor_gave, summary.addedByDonor[card] ?: 0, summary.endc?.addedByDonor?.get(card) ?: 0))
            }
        }
        Line("LTE CA", stringResource(R.string.efs_rfcard_arrow, summary.lteBefore, summary.lteAfter))
        Line(stringResource(R.string.efs_rfcard_descriptors), stringResource(R.string.efs_rfcard_arrow, summary.descriptorsBefore, summary.descriptorsAfter))
        Line(stringResource(R.string.efs_rfcard_mappings), stringResource(R.string.efs_rfcard_arrow, summary.mappingsBefore, summary.mappingsAfter))
        Line(
            stringResource(R.string.efs_rfcard_rows),
            summary.routeRowsAppended.entries.joinToString(" · ") { (field, rows) -> context.getString(R.string.efs_rfcard_rows_of, componentsOf(field), rows) }.ifEmpty { "0" },
        )
        if (summary.ulCaRecords > 0) {
            Line(stringResource(R.string.efs_rfcard_ul_ca_line), stringResource(R.string.efs_rfcard_ul_ca_value, summary.ulCaRecords, summary.ulCaRouteRows))
        }
        if (summary.loweredRecords > 0) {
            Line(stringResource(R.string.efs_rfcard_lowered_line), summary.loweredRecords.toString())
        }
        if (summary.resourcesAppended > 0) {
            Line(stringResource(R.string.efs_rfcard_resources), stringResource(R.string.efs_rfcard_arrow, summary.resourcesBefore, summary.resourcesAfter))
        }
        summary.endc?.let { e ->
            Line(stringResource(R.string.efs_rfcard_endc_line), stringResource(R.string.efs_rfcard_arrow, e.endcBefore, e.endcAfter))
            if (e.loweredRecords > 0) Line(stringResource(R.string.efs_rfcard_endc_lowered), e.loweredRecords.toString())
            if (e.dropped.isNotEmpty()) {
                val reasons = e.dropped.groupingBy { it.reason.replace(LEFT_OUT_NUMBER, "#") }.eachCount()
                EfsNote(stringResource(R.string.efs_rfcard_endc_left_out, e.dropped.size) + "\n" +
                    reasons.entries.sortedByDescending { it.value }.joinToString("\n") { (reason, count) -> "$count × $reason" })
            }
            if (e.targets.isNotEmpty()) EfsNote(e.targets.entries.joinToString(", ") { (target, variants) -> "$target ×${variants.size}" })
        }
        Line(stringResource(R.string.efs_rfcard_size), stringResource(R.string.efs_rfcard_bytes, result.efsRes!!.size))
        if (result.unbuiltTargets.isNotEmpty() || result.missingTargets.isNotEmpty()) {
            Line(stringResource(R.string.efs_rfcard_unbuilt), (result.unbuiltTargets + result.missingTargets).joinToString(", "))
        }
        if (result.rejectedRecords.isNotEmpty()) {
            // "B7 sig_path 101 has no base counterpart", "9 mid/high-band sig_path pairs …": grouped without the numbers.
            val reasons = result.rejectedRecords.groupingBy { it.reason.replace(LEFT_OUT_NUMBER, "#") }.eachCount()
            EfsNote(stringResource(R.string.efs_rfcard_left_out, result.rejectedRecords.size) + "\n" +
                reasons.entries.joinToString("\n") { (reason, count) -> "$count × $reason" })
        }
        for ((target, variants) in summary.targets) {
            Text(
                stringResource(R.string.efs_rfcard_target_line, target, variants.size),
                style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            )
            for (variant in variants) {
                Text(
                    "${variant.rrcExpression} · ${variant.routeStatus}" +
                        if (variant.loweredBands.isEmpty()) "" else " · " + stringResource(R.string.efs_rfcard_lowered_variant, variant.loweredBands.joinToString(", ") { "B$it" }),
                    style = AppType.monoXs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 1.dp),
                )
            }
        }
    }
}

/** Route table field → the component count it is for (res_twca_routes.py TABLE_FOR_COMPONENTS: 36 = 1 … 44 = 5). */
private fun componentsOf(field: Int): Int = com.efira.app.modem.qc.rfcard.TABLE_FOR_COMPONENTS.entries.firstOrNull { it.value == field }?.key ?: field

private const val REASONS_SHOWN = 4

/** The path number or pair count in a left-out sub-variant's reason. */
private val LEFT_OUT_NUMBER = Regex("""(?<=sig_path )\d+|^\d+(?= mid)""")

/** Largest rffe_scan.dat read: the RF front end's limit is the same order (a few kB). */
private const val SCAN_MAX = 65_536
