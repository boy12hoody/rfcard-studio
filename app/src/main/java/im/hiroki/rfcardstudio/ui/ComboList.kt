package im.hiroki.rfcardstudio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Counts
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Combo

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

private fun Counts.total(kind: Kind) = when (kind) {
    Kind.LTE -> lte
    Kind.ENDC -> endc
    Kind.NRCA -> nrca
}

@Composable
internal fun ComboTabs(kind: Kind, shown: Counts, stock: Counts, onKind: (Kind) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        for (each in Kind.entries) {
            val selected = each == kind
            val total = shown.total(each)
            val delta = total - stock.total(each)
            val label = when (each) {
                Kind.LTE -> R.string.lte_ca
                Kind.ENDC -> R.string.en_dc
                Kind.NRCA -> R.string.nr_ca
            }
            Column(
                Modifier.weight(1f).selectable(selected, role = Role.Tab, onClick = { onKind(each) })
                    .background(if (selected) colors.surfaceContainerHighest else Color.Transparent),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(label), Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelLarge,
                    color = if (selected) colors.onSurface else colors.onSurfaceVariant)
                Text(total.toString(), fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 32.sp, lineHeight = 36.sp)
                if (shown != stock) {
                    Text(if (delta > 0) "+$delta" else if (delta == 0) "—" else delta.toString(),
                        fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 20.sp,
                        color = if (delta > 0) colors.primary else colors.onSurfaceVariant)
                }
                Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(3.dp).background(if (selected) colors.primary else Color.Transparent))
            }
        }
    }
}

@Composable
internal fun ComboRow(listed: Listed, mark: Boolean, modifier: Modifier = Modifier) {
    val combo = listed.combo
    val colors = MaterialTheme.colorScheme
    val says = listOfNotNull(
        combo.name, stringResource(R.string.added_mark).takeIf { listed.added },
        stringResource(R.string.variants, combo.variants).takeIf { combo.variants > 1 },
    ).joinToString(", ")
    Row(
        modifier.fillMaxWidth().padding(vertical = 5.dp).clearAndSetSemantics { contentDescription = says },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 寬度對應載波數。窄螢幕或大字級時讓整個頻段換行，保留完整標記。
        val unit = when {
            listed.length > 6 -> 39.dp
            listed.length > 5 -> 45.dp
            else -> 51.dp
        }
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            combo.carriers.forEach { carrier ->
                val tint = carrier.range.tint
                Box(
                    Modifier.widthIn(min = unit * carrier.carriers).heightIn(min = 36.dp)
                        .background(tint.copy(alpha = 0.21f), RoundedCornerShape(4.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.align(Alignment.BottomCenter).matchParentSize().padding(horizontal = 3.dp)) {
                        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(tint))
                    }
                    Text(carrier.label, Modifier.padding(start = 3.dp, end = 3.dp, bottom = 3.dp),
                        fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 23.sp)
                }
            }
        }
        Text("×${combo.variants}", Modifier.widthIn(min = 36.dp).padding(start = 4.dp), textAlign = TextAlign.End,
            fontFamily = Print, fontWeight = FontWeight.Medium, fontSize = 17.sp, color = colors.onSurfaceVariant)
        if (mark) Box(Modifier.padding(start = 6.dp).size(7.dp).background(if (listed.added) colors.primary else Color.Transparent, RoundedCornerShape(2.dp)))
    }
}
