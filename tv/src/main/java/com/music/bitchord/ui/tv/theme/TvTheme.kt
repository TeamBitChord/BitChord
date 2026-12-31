package com.music.bitchord.ui.tv.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.R
import com.music.bitchord.data.settings.TvSettings

/** A theme: the screen-filling background gradient, and whether it picks up a tint from the playing song's artwork. */
@Immutable
data class TvColorPalette(
    val canvasTop: Color,
    val canvasBottom: Color,
    val tintsCanvas: Boolean = true,
)

val TvDarkPalette = TvColorPalette(canvasTop = Color(0xFF26272C), canvasBottom = Color(0xFF101012))

/** True black, which switches an OLED panel's pixels off. */
val TvOledPalette = TvColorPalette(canvasTop = Color.Black, canvasBottom = Color.Black, tintsCanvas = false)

val TvMidnightPalette = TvColorPalette(canvasTop = Color(0xFF18213A), canvasBottom = Color(0xFF070A12))

val LocalTvColors = compositionLocalOf { TvDarkPalette }

// ─────────────────────────────────────────────────────────────────────────────
// Font family
// ─────────────────────────────────────────────────────────────────────────────

val TvSFProDisplay = FontFamily(
    Font(R.font.sf_pro_display_regular, FontWeight.W400),
    Font(R.font.sf_pro_display_medium, FontWeight.W500),
    Font(R.font.sf_pro_display_semibold, FontWeight.W600),
    Font(R.font.sf_pro_display_bold, FontWeight.W700),
    Font(R.font.sf_pro_display_heavy, FontWeight.W800),
)

object TvDimensions {
    val SafeMarginHorizontal = 38.dp
    val CardSpacing = 16.dp
    val ShelfSpacing = 24.dp

    /** Where scrolling content starts so its first row clears the floating tab bar. */
    val ContentTop = 69.dp
}

/**
 * tvOS "materials" on a dark canvas. Everything is white at an alpha so the same
 * values read correctly on every theme, and nothing here needs a theme lookup.
 */
object TvGlass {
    /** Resting fill for buttons, rows, the tab bar's capsule. */
    val Fill = Color.White.copy(alpha = 0.10f)
    /** Resting fill for a primary button, a touch brighter than [Fill]. */
    val FillStrong = Color.White.copy(alpha = 0.18f)
    /** The selected-but-unfocused tab or segment. */
    val FillSelected = Color.White.copy(alpha = 0.28f)
    /** The tab bar's own capsule. */
    val Bar = Color.White.copy(alpha = 0.08f)
    /** Placeholder behind artwork that hasn't loaded. */
    val Placeholder = Color(0xFF2E2F33)
    val Hairline = Color.White.copy(alpha = 0.10f)

    /** The focused platter: tvOS inverts a focused control to white. */
    val Platter = Color.White
    val OnPlatter = Color(0xFF0C0C0E)
    val OnPlatterSecondary = Color(0xFF0C0C0E).copy(alpha = 0.60f)

    val TextPrimary = Color.White
    val TextSecondary = Color.White.copy(alpha = 0.60f)
    val TextTertiary = Color.White.copy(alpha = 0.38f)

    /** Apple Music red, kept for the few places that mean "music": playing, liked. */
    val AppleRed = Color(0xFFFA2D48)
    val Destructive = Color(0xFFFF453A)
}

/** The 10-foot type ramp, in the dp space of a 1080p panel (960 × 540 dp). */
object TvType {
    val LargeTitle = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W700, fontSize = 29.sp, lineHeight = 34.sp, letterSpacing = (-0.3).sp)
    val Title = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W700, fontSize = 22.sp, lineHeight = 27.sp, letterSpacing = (-0.3).sp)
    val Headline = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W600, fontSize = 16.sp, lineHeight = 20.sp)
    val Body = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W500, fontSize = 14.sp, lineHeight = 18.sp)
    val Callout = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W400, fontSize = 13.sp, lineHeight = 18.sp)
    val CardTitle = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W500, fontSize = 13.sp, lineHeight = 16.sp)
    val Caption = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W400, fontSize = 12.sp, lineHeight = 15.sp)
    val Tab = TextStyle(fontFamily = TvSFProDisplay, fontWeight = FontWeight.W600, fontSize = 13.sp, lineHeight = 17.sp)
}

// ─────────────────────────────────────────────────────────────────────────────
// Theme wrapper — reacts directly to TvSettings.tvTheme
// ─────────────────────────────────────────────────────────────────────────────

/**
 * The density at which these pages fit a screen this big: they are drawn for
 * 960 x 540 dp, which is what Android TV reports at 720p, 1080p and 4K alike.
 * Boxes and projectors that report some other density get the same layout, not
 * a tiny or a cramped one. How large or far away the screen is, no TV says.
 */
internal fun tvRecommendedDensity(widthPx: Int, heightPx: Int): Float = minOf(widthPx / 960f, heightPx / 540f)

@Composable
fun BitChordTvTheme(
    content: @Composable () -> Unit,
) {
    val tvThemeId by TvSettings.tvTheme.collectAsState()
    val tvUiScale by TvSettings.tvUiScale.collectAsState()

    val palette = when (tvThemeId.lowercase()) {
        "pure_black", "oled", "pure_black_oled" -> TvOledPalette
        "midnight" -> TvMidnightPalette
        else -> TvDarkPalette // Dynamic Artwork (default) — light/white mode removed
    }

    // Apply user DPI scale by overriding LocalDensity for the entire TV UI tree
    val baseDensity = LocalDensity.current
    val screen = LocalResources.current.displayMetrics
    val scaledDensity = remember(baseDensity, tvUiScale, screen.widthPixels, screen.heightPixels) {
        // Not the fontScale as well: text is sized through the density already.
        Density(density = tvRecommendedDensity(screen.widthPixels, screen.heightPixels) * tvUiScale, fontScale = baseDensity.fontScale)
    }

    CompositionLocalProvider(
        LocalTvColors provides palette,
        LocalDensity provides scaledDensity,
        content = content,
    )
}
