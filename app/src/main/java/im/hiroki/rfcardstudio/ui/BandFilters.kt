package im.hiroki.rfcardstudio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Carrier

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BandFilters(
    kind: Kind, bands: List<Carrier>, selected: Set<String>, onPick: (Set<String>) -> Unit,
    count: Int, anyAdded: Boolean, onlyAdded: Boolean, onOnlyAdded: (Boolean) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val toggle: (String) -> Unit = { name -> onPick(if (name in selected) selected - name else selected + name) }
    if (bands.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            key(kind) {
                LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    items(bands, key = { it.bandName }) { band -> Band(band, band.bandName in selected, toggle) }
                }
            }
            IconButton({ expanded = true }) {
                Icon(painterResource(R.drawable.ic_bands), stringResource(R.string.filter_bands),
                    tint = if (selected.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
            }
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.list_count, count), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        if (selected.isNotEmpty()) TextButton({ onPick(emptySet()) }) {
            Text(stringResource(R.string.clear_bands) + " (${selected.size})")
        }
        if (anyAdded) {
            Row(
                Modifier.toggleable(onlyAdded, role = Role.Checkbox, onValueChange = onOnlyAdded)
                    .heightIn(min = 48.dp).padding(start = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Checkbox(onlyAdded, null)
                Text(stringResource(R.string.only_added), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
    HorizontalDivider()
    if (expanded) {
        ModalBottomSheet(
            onDismissRequest = { expanded = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SheetTitle(R.string.filter_bands) { expanded = false }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                for (nr in listOf(true, false)) {
                    val group = bands.filter { it.nr == nr }
                    if (group.isEmpty()) continue
                    Text(if (nr) "5G NR" else "LTE", Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (band in group) Band(band, band.bandName in selected, toggle)
                    }
                }
                FlowRow(Modifier.padding(vertical = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (range in Range.entries) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(10.dp).background(range.tint))
                        Text(stringResource(range.label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.list_count, count), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton({ onPick(emptySet()) }, enabled = selected.isNotEmpty()) { Text(stringResource(R.string.clear_bands)) }
            }
        }
    }
}

@Composable
private fun Band(band: Carrier, selected: Boolean, toggle: (String) -> Unit) {
    Column(
        Modifier.widthIn(min = 48.dp).clip(MaterialTheme.shapes.small)
            .background(if (selected) band.range.tint else MaterialTheme.colorScheme.surfaceVariant)
            .toggleable(selected, role = Role.Checkbox, onValueChange = { toggle(band.bandName) }),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(24.dp, 3.dp).background(if (selected) Board.ink else band.range.tint))
        Box(Modifier.heightIn(min = 45.dp).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
            Text(band.bandName, fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 19.sp, lineHeight = 22.sp,
                color = if (selected) Board.ink else MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
internal fun SheetTitle(title: Int, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        TextButton(onClose) { Text(stringResource(R.string.close)) }
    }
    HorizontalDivider()
}
