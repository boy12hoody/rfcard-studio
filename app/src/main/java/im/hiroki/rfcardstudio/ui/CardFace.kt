package im.hiroki.rfcardstudio.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.RfCardInspect

/** A card with its top right corner cut, as in the icon. */
@Composable
private fun cardShape(): GenericShape {
    val density = LocalDensity.current
    val cut = with(density) { 34.dp.toPx() }
    val r = with(density) { 16.dp.toPx() }
    return GenericShape { size, _ ->
        moveTo(r, 0f)
        lineTo(size.width - cut, 0f)
        lineTo(size.width, cut)
        lineTo(size.width, size.height - r)
        arcTo(Rect(size.width - 2 * r, size.height - 2 * r, size.width, size.height), 0f, 90f, false)
        lineTo(r, size.height)
        arcTo(Rect(0f, size.height - 2 * r, 2 * r, size.height), 90f, 90f, false)
        lineTo(0f, r)
        arcTo(Rect(0f, 0f, 2 * r, 2 * r), 180f, 90f, false)
        close()
    }
}

/**
 * The RF card in use, drawn as one: its number, how many combos it holds (original, and added in copper), and along
 * its edge one contact per band. A contact filters the list below.
 */
@Composable
internal fun CardFace(
    card: String, label: String, note: String, warn: Boolean, shown: RfCardInspect.Counts, stock: RfCardInspect.Counts,
    bands: List<RfCardInspect.Carrier>, selected: Set<String>, onBand: (String) -> Unit, modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().clip(cardShape()).background(Board.face)) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(card, fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 64.sp, lineHeight = 60.sp, color = Board.onFace)
                    Text(
                        label, Modifier.padding(bottom = 10.dp).background(if (warn) MaterialTheme.colorScheme.error else Board.copper, RoundedCornerShape(4.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelLarge, color = if (warn) MaterialTheme.colorScheme.onError else Board.ink,
                    )
                }
                Text(note, style = MaterialTheme.typography.bodyMedium, color = if (warn) Board.onFace else Board.onFaceQuiet)
            }
            Meter(stringResource(R.string.lte_ca), shown.lte, stock.lte)
            Meter(stringResource(R.string.en_dc), shown.endc, stock.endc)
            Meter(stringResource(R.string.nr_ca), shown.nrca, stock.nrca)
        }
        LazyRow(
            Modifier.fillMaxWidth().padding(top = 20.dp), contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            items(bands, key = { it.bandName }) { band -> Contact(band, band.bandName in selected) { onBand(band.bandName) } }
        }
    }
}

/**
 * One count on its own scale: the full bar is the larger of [shown] and [stock], grey the original combos, copper the
 * added ones. Full means what the card shows; LTE CA, EN-DC and NR-CA are not drawn against each other.
 */
@Composable
private fun Meter(label: String, shown: Int, stock: Int) {
    val most = maxOf(shown, stock, 1)
    val original by animateFloatAsState(minOf(shown, stock) / most.toFloat(), tween(600), label = "original")
    val added by animateFloatAsState(maxOf(shown - stock, 0) / most.toFloat(), tween(600), label = "added")
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(label, Modifier.weight(1f).padding(bottom = 3.dp), style = MaterialTheme.typography.labelLarge, color = Board.onFaceQuiet)
            if (shown > stock) {
                Text("+${shown - stock}", Modifier.padding(end = 10.dp, bottom = 2.dp), fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, color = Board.copper)
            }
            Text(shown.toString(), fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 32.sp, lineHeight = 32.sp, color = Board.onFace)
        }
        Row(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(3.dp)).background(Color.Black.copy(alpha = 0.22f))) {
            if (original > 0f) Box(Modifier.fillMaxHeight().fillMaxWidth(original).background(Board.onFaceQuiet))
            // A share of what the first bar left over.
            if (added > 0f && original < 1f) Box(Modifier.fillMaxHeight().fillMaxWidth((added / (1f - original)).coerceIn(0f, 1f)).background(Board.copper))
        }
    }
}

@Composable
private fun Contact(band: RfCardInspect.Carrier, on: Boolean, onToggle: () -> Unit) {
    Column(
        Modifier.width(46.dp).clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp))
            .background(if (on) band.range.tint else Board.faceQuiet)
            .toggleable(on, role = Role.Checkbox, onValueChange = { onToggle() }),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().height(5.dp).background(band.range.tint))
        Text(
            band.bandName, Modifier.padding(top = 9.dp, bottom = 13.dp), fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 20.sp,
            color = if (on) Board.ink else Board.onFace, maxLines = 1,
        )
    }
}
