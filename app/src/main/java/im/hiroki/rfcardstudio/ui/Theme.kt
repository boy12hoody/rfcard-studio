package im.hiroki.rfcardstudio.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.rfcard.LOW_BANDS
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Carrier

/** Board green, contact copper and paper: the colours of the icon. The card face is the same in light and dark. */
internal object Board {
    val face = Color(0xFF0F4250)
    val faceQuiet = Color(0xFF2C6472)
    val onFace = Color(0xFFF1F6F4)
    val onFaceQuiet = Color(0xFFA9C5C6)
    val copper = Color(0xFFF08A52)
    val ink = Color(0xFF0D2126)
}

/** Band numbers and counts: condensed, like the print on a board. */
internal val Print = FontFamily(
    Font(R.font.barlow_condensed_medium, FontWeight.Medium),
    Font(R.font.barlow_condensed_semibold, FontWeight.SemiBold),
)

/** Where a band lies: what reaches far, and what carries much. */
internal enum class Range(val tint: Color, val label: Int) {
    LOW(Color(0xFFF2B05E), R.string.range_low),
    MID(Color(0xFF7CCB9F), R.string.range_mid),
    HIGH(Color(0xFF79B8EC), R.string.range_high),
    C_BAND(Color(0xFFC0A5F2), R.string.range_c_band),
    ;

    companion object {
        private val HIGH_BANDS = setOf(7, 30, 38, 40, 41, 53, 69, 90)
        private val C_BANDS = setOf(22, 42, 43, 48, 49, 52, 77, 78, 79)

        fun of(band: Int): Range = when (band) {
            in LOW_BANDS, 105 -> LOW
            in HIGH_BANDS -> HIGH
            in C_BANDS -> C_BAND
            else -> MID
        }
    }
}

internal val Carrier.range: Range get() = Range.of(band)

private val Dark = darkColorScheme(
    primary = Board.copper, onPrimary = Color(0xFF2B1104), primaryContainer = Color(0xFF5A2C12), onPrimaryContainer = Color(0xFFFFDCC8),
    secondary = Color(0xFF8CC3C6), onSecondary = Color(0xFF06292F), secondaryContainer = Color(0xFF1C4650), onSecondaryContainer = Color(0xFFD3ECEC),
    background = Color(0xFF0A1417), onBackground = Color(0xFFE4ECEA), surface = Color(0xFF0A1417), onSurface = Color(0xFFE4ECEA),
    onSurfaceVariant = Color(0xFFA0B3B1), surfaceVariant = Color(0xFF1B2E33), outline = Color(0xFF54696B), outlineVariant = Color(0xFF26393D),
    surfaceContainerLowest = Color(0xFF070F11), surfaceContainerLow = Color(0xFF0F1D21), surfaceContainer = Color(0xFF132429),
    surfaceContainerHigh = Color(0xFF182B30), surfaceContainerHighest = Color(0xFF1F343A), surfaceTint = Color.Transparent,
)

private val Light = lightColorScheme(
    primary = Color(0xFFAF4A17), onPrimary = Color.White, primaryContainer = Color(0xFFFFDCC8), onPrimaryContainer = Color(0xFF3A1503),
    secondary = Color(0xFF1C5866), onSecondary = Color.White, secondaryContainer = Color(0xFFD0E6E7), onSecondaryContainer = Color(0xFF062B33),
    background = Color(0xFFEDF2F0), onBackground = Board.ink, surface = Color(0xFFEDF2F0), onSurface = Board.ink,
    onSurfaceVariant = Color(0xFF475B5C), surfaceVariant = Color(0xFFDCE6E3), outline = Color(0xFF6C8182), outlineVariant = Color(0xFFC6D3D0),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF7FAF8), surfaceContainer = Color(0xFFF7FAF8),
    surfaceContainerHigh = Color(0xFFFFFFFF), surfaceContainerHighest = Color(0xFFE0E9E6), surfaceTint = Color.Transparent,
)

@Composable
internal fun StudioTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (isSystemInDarkTheme()) Dark else Light,
    shapes = Shapes(small = RoundedCornerShape(6.dp), medium = RoundedCornerShape(10.dp), large = RoundedCornerShape(14.dp), extraLarge = RoundedCornerShape(20.dp)),
    content = content,
)
