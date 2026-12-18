package im.hiroki.rfcardstudio.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.dp
import im.hiroki.rfcardstudio.rfcard.LOW_BANDS
import im.hiroki.rfcardstudio.rfcard.RfCardInspect.Carrier

// The Android app's colours, type and band tints (app/…/ui/Theme.kt), so both look like one program.

/** Board green, contact copper and paper: the colours of the icon. The card face is the same in light and dark. */
internal object Board {
    val face = Color(0xFF123640)
    val faceQuiet = Color(0xFF55818A)
    val onFace = Color(0xFFF1F6F4)
    val onFaceQuiet = Color(0xFFB9D0D3)
    val copper = Color(0xFFFFA171)
    val ink = Color(0xFF0D2126)
}

private fun font(file: String, weight: FontWeight) =
    Font(file, checkNotNull(Board::class.java.getResourceAsStream("/$file")) { "$file is missing" }.use { it.readBytes() }, weight)

/** Band numbers and counts: condensed, like the print on a board. */
internal val Print = FontFamily(
    font("barlow_condensed_medium.ttf", FontWeight.Medium),
    font("barlow_condensed_semibold.ttf", FontWeight.SemiBold),
)

/** Where a band lies: what reaches far, and what carries much. */
internal enum class Range(val tint: Color) {
    LOW(Color(0xFFF2B05E)),
    MID(Color(0xFF7CCB9F)),
    HIGH(Color(0xFF79B8EC)),
    C_BAND(Color(0xFFC0A5F2)),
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
    secondary = Color(0xFF8CC3C6), onSecondary = Color(0xFF06292F), secondaryContainer = Color(0xFF244049), onSecondaryContainer = Color(0xFFD3ECEC),
    background = Color(0xFF101518), onBackground = Color(0xFFE4ECEA), surface = Color(0xFF101518), onSurface = Color(0xFFE4ECEA),
    onSurfaceVariant = Color(0xFFADBCC2), surfaceVariant = Color(0xFF253035), outline = Color(0xFF54696B), outlineVariant = Color(0xFF303B40),
    surfaceContainerLowest = Color(0xFF070F11), surfaceContainerLow = Color(0xFF151C20), surfaceContainer = Color(0xFF1B2327),
    surfaceContainerHigh = Color(0xFF202A2F), surfaceContainerHighest = Color(0xFF283339), surfaceTint = Color.Transparent,
    error = Color(0xFFFFA99D), errorContainer = Color(0xFF5C1D16), onErrorContainer = Color(0xFFFFDAD5),
)

private val Light = lightColorScheme(
    primary = Color(0xFFA94112), onPrimary = Color.White, primaryContainer = Color(0xFFFFDCC8), onPrimaryContainer = Color(0xFF3A1503),
    secondary = Color(0xFF1C5866), onSecondary = Color.White, secondaryContainer = Color(0xFFDCECEE), onSecondaryContainer = Color(0xFF062B33),
    background = Color(0xFFF8F9F9), onBackground = Board.ink, surface = Color(0xFFF8F9F9), onSurface = Board.ink,
    onSurfaceVariant = Color(0xFF475B5C), surfaceVariant = Color(0xFFDCE6E3), outline = Color(0xFF6C8182), outlineVariant = Color(0xFFD8DFE1),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFFFFFF), surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFFFFFFF), surfaceContainerHighest = Color(0xFFE0E9E6), surfaceTint = Color.Transparent,
)

@Composable
internal fun StudioTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (dark) Dark else Light,
    shapes = Shapes(small = RoundedCornerShape(6.dp), medium = RoundedCornerShape(10.dp), large = RoundedCornerShape(10.dp), extraLarge = RoundedCornerShape(18.dp)),
    content = content,
)
