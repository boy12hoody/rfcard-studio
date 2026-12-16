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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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

@Composable
internal fun ListHeader(kind: Kind, onKind: (Kind) -> Unit, count: Int, anyAdded: Boolean, onlyAdded: Boolean, onOnlyAdded: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Kind.entries.forEachIndexed { index, each ->
                SegmentedButton(each == kind, { onKind(each) }, SegmentedButtonDefaults.itemShape(index, Kind.entries.size, MaterialTheme.shapes.large), Modifier.height(48.dp), icon = {}) {
                    Text(stringResource(when (each) { Kind.LTE -> R.string.lte_ca; Kind.ENDC -> R.string.en_dc; Kind.NRCA -> R.string.nr_ca }))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.list_count, count), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (anyAdded) FilterChip(onlyAdded, { onOnlyAdded(!onlyAdded) }, { Text(stringResource(R.string.only_added)) })
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (range in Range.entries) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(10.dp).background(range.tint, RoundedCornerShape(2.dp)))
                Text(stringResource(range.label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** A combo as the spectrum it takes: one block per component, as wide as the carriers it stands for. */
@Composable
internal fun ComboRow(listed: Listed, mark: Boolean, modifier: Modifier = Modifier) {
    val combo = listed.combo
    val says = listOfNotNull(
        combo.name, stringResource(R.string.added_mark).takeIf { listed.added },
        stringResource(R.string.variants, combo.variants).takeIf { combo.variants > 1 },
    ).joinToString(", ")
    Row(
        modifier.fillMaxWidth().padding(vertical = 5.dp).clearAndSetSemantics { contentDescription = says },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val unit = minOf(50f, 290f / listed.length).dp
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            combo.carriers.forEachIndexed { i, carrier ->
                val start = if (i == 0) 8.dp else 2.dp
                val end = if (i == combo.carriers.lastIndex) 8.dp else 2.dp
                Box(
                    Modifier.width(unit * carrier.carriers).height(38.dp)
                        .background(carrier.range.tint, RoundedCornerShape(topStart = start, bottomStart = start, topEnd = end, bottomEnd = end)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(carrier.label, fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 19.sp, color = Board.ink, maxLines = 1, softWrap = false)
                }
            }
        }
        if (combo.variants > 1) Text("×${combo.variants}", Modifier.padding(start = 8.dp), fontFamily = Print, fontWeight = FontWeight.Medium, fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Only where added and original combos stand together; it keeps its place, so the counts line up.
        if (mark) Box(Modifier.padding(start = 10.dp).size(8.dp).background(if (listed.added) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(2.dp)))
    }
}
