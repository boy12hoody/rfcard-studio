package im.hiroki.rfcardstudio.ui

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun CardFace(card: String, label: String, note: String, warn: Boolean, preview: Boolean) {
    val accent = when {
        warn -> Color(0xFFFFA99D)
        preview -> Board.copper
        else -> Board.onFace
    }
    Column(
        Modifier.fillMaxWidth().clip(CutCornerShape(topEnd = 22.dp)).background(Board.face)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(
                    listOf("RF CARD", Build.SOC_MODEL, Build.MODEL).filter { it.isNotBlank() && it != Build.UNKNOWN }.distinct().joinToString("  /  "),
                    color = Board.onFaceQuiet, style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace, letterSpacing = 0.6.sp,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(card, fontFamily = Print, fontWeight = FontWeight.SemiBold, fontSize = 48.sp, lineHeight = 52.sp, color = Board.onFace)
                    Text(label, color = accent, style = MaterialTheme.typography.titleSmall)
                }
            }
            Traces()
        }
        Text(note, style = MaterialTheme.typography.bodyMedium, color = if (warn) accent else Board.onFaceQuiet)
    }
}

// 電路板上的四條走線，沿用啟動圖示的四個接點。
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
