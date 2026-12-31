// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.caimack.R

@Immutable
data class Palette(
    val background: Color,
    val card: Color,
    val popover: Color,
    val raised: Color,
    val accent: Color,
    val foreground: Color,
    val muted: Color,
    val faint: Color,
    val primary: Color,
    val onPrimary: Color,
    val primarySoft: Color,
    val action: Color,
    val onAction: Color,
    val destructive: Color,
    val warning: Color,
    val success: Color,
    val sleeves: List<Color>,
    val dark: Boolean,
) {
    val selection: Color get() = primarySoft.compositeOver(card)
    val cabinet: Color get() = lerp(card, raised, if (dark) 0.3f else 0.18f)
    val cabinetEdge: Color get() = foreground.copy(alpha = if (dark) 0.09f else 0.11f)
    val border = foreground.copy(alpha = 0.12f)
    val borderStrong = foreground.copy(alpha = 0.24f)
    val controlBorder = foreground.copy(alpha = 0.58f)
}

enum class Colorway(val key: String) {
    Coffee("coffee"),
    Graphite("graphite"),
    Midnight("midnight"),
    Plum("plum"),
    Studio("studio"),
    Dodo("dodo"),
    Lagoon("lagoon"),
    Iris("iris"),
    Cover("cover"),
    NewYear("new-year");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Coffee
    }
}
private val CoffeeDark = Palette(
    background = Color(0xFF161515),
    card = Color(0xFF242120),
    popover = Color(0xFF2C2826),
    raised = Color(0xFF34302E),
    accent = Color(0xFF403935),
    foreground = Color(0xFFFAF6F1),
    muted = Color(0xFFC6BFB8),
    faint = Color(0xFFB1A8A2),
    primary = Color(0xFFF4C384),
    onPrimary = Color(0xFF271A0F),
    primarySoft = Color(0x1FF4C384),
    action = Color(0xFFF6B969),
    onAction = Color(0xFF26190C),
    destructive = Color(0xFFFF9487),
    warning = Color(0xFFF3C268),
    success = Color(0xFFA6CB8C),
    sleeves = listOf(
        Color(0xFF543628), Color(0xFF494127), Color(0xFF364039),
        Color(0xFF5A4728), Color(0xFF583423), Color(0xFF443338),
    ),
    dark = true,
)

private val CoffeeLight = Palette(
    background = Color(0xFFF7F5F1),
    card = Color(0xFFFFFDFA),
    popover = Color(0xFFFFFFFF),
    raised = Color(0xFFFFFAF4),
    accent = Color(0xFFEEE5D9),
    foreground = Color(0xFF2C2521),
    muted = Color(0xFF605952),
    faint = Color(0xFF6C6156),
    primary = Color(0xFF844710),
    onPrimary = Color(0xFFFFFAF2),
    primarySoft = Color(0x17844710),
    action = Color(0xFF914B14),
    onAction = Color(0xFFFFFBF5),
    destructive = Color(0xFFA13026),
    warning = Color(0xFF775000),
    success = Color(0xFF416729),
    sleeves = listOf(
        Color(0xFFD9B7A1), Color(0xFFD5C5A0), Color(0xFFBBC5B3),
        Color(0xFFE0C994), Color(0xFFDFB496), Color(0xFFCBB5BA),
    ),
    dark = false,
)

private val GraphiteDark = Palette(
    background = Color(0xFF000000),
    card = Color(0xFF171717),
    popover = Color(0xFF202020),
    raised = Color(0xFF292929),
    accent = Color(0xFF373737),
    foreground = Color(0xFFF4F4F4),
    muted = Color(0xFFBBBBBB),
    faint = Color(0xFFA9A9A9),
    primary = Color(0xFFE0E0E0),
    onPrimary = Color(0xFF161616),
    primarySoft = Color(0x24E0E0E0),
    action = Color(0xFFF4F4F4),
    onAction = Color(0xFF161616),
    destructive = Color(0xFFFF8A9D),
    warning = Color(0xFFEEC264),
    success = Color(0xFF83CE9D),
    sleeves = listOf(
        Color(0xFF3D302C), Color(0xFF33372E), Color(0xFF28343D),
        Color(0xFF393428), Color(0xFF372D35), Color(0xFF2C2D3B),
    ),
    dark = true,
)

private val GraphiteLight = Palette(
    background = Color(0xFFEEEEEE),
    card = Color(0xFFFAFAFA),
    popover = Color(0xFFFFFFFF),
    raised = Color(0xFFFCFCFC),
    accent = Color(0xFFDEDEDE),
    foreground = Color(0xFF202020),
    muted = Color(0xFF505050),
    faint = Color(0xFF5C5C5C),
    primary = Color(0xFF383838),
    onPrimary = Color(0xFFFFFFFF),
    primarySoft = Color(0x1A383838),
    action = Color(0xFF202020),
    onAction = Color(0xFFFFFFFF),
    destructive = Color(0xFFA32640),
    warning = Color(0xFF755100),
    success = Color(0xFF24653F),
    sleeves = listOf(
        Color(0xFFE0D0C9), Color(0xFFD7DCCF), Color(0xFFCBD7DF),
        Color(0xFFE1D9C5), Color(0xFFDDCED7), Color(0xFFD1D3DF),
    ),
    dark = false,
)

private val MidnightDark = Palette(
    background = Color(0xFF0F1726),
    card = Color(0xFF18263B),
    popover = Color(0xFF23334A),
    raised = Color(0xFF293E59),
    accent = Color(0xFF334763),
    foreground = Color(0xFFEFF5FD),
    muted = Color(0xFFBDCBDB),
    faint = Color(0xFFB2C2D5),
    primary = Color(0xFF9CCAFF),
    onPrimary = Color(0xFF17263C),
    primarySoft = Color(0x1F9CCAFF),
    action = Color(0xFFBFDCFF),
    onAction = Color(0xFF17263C),
    destructive = Color(0xFFFFA5A5),
    warning = Color(0xFFF5CB78),
    success = Color(0xFF91D5B7),
    sleeves = listOf(
        Color(0xFF3D3049), Color(0xFF303C4D), Color(0xFF24445B),
        Color(0xFF494339), Color(0xFF334743), Color(0xFF343B5E),
    ),
    dark = true,
)

private val MidnightLight = Palette(
    background = Color(0xFFE7EEF9),
    card = Color(0xFFF3F7FD),
    popover = Color(0xFFFDFEFF),
    raised = Color(0xFFF9FCFF),
    accent = Color(0xFFD4E4F7),
    foreground = Color(0xFF192940),
    muted = Color(0xFF425772),
    faint = Color(0xFF4A5E79),
    primary = Color(0xFF284F87),
    onPrimary = Color(0xFFFFFFFF),
    primarySoft = Color(0x17284F87),
    action = Color(0xFF213F70),
    onAction = Color(0xFFF4F8FF),
    destructive = Color(0xFFA12935),
    warning = Color(0xFF714E0B),
    success = Color(0xFF24664A),
    sleeves = listOf(
        Color(0xFFDED0E3), Color(0xFFD1D9E7), Color(0xFFB9D4EA),
        Color(0xFFE1D8C5), Color(0xFFC7DFDD), Color(0xFFC9D2EE),
    ),
    dark = false,
)

private val PlumDark = Palette(
    background = Color(0xFF241A2F),
    card = Color(0xFF30233C),
    popover = Color(0xFF392B48),
    raised = Color(0xFF423351),
    accent = Color(0xFF4E3C5F),
    foreground = Color(0xFFF4EBF8),
    muted = Color(0xFFCDBBD8),
    faint = Color(0xFFC1AFCA),
    primary = Color(0xFFCCB7E5),
    onPrimary = Color(0xFF2B1E3E),
    primarySoft = Color(0x1FCCB7E5),
    action = Color(0xFFFFBD9D),
    onAction = Color(0xFF361C20),
    destructive = Color(0xFFFF9AB0),
    warning = Color(0xFFF4C779),
    success = Color(0xFF9BD3AD),
    sleeves = listOf(
        Color(0xFF5D2E46), Color(0xFF423B50), Color(0xFF37365A),
        Color(0xFF4E3B2F), Color(0xFF5C3C35), Color(0xFF493660),
    ),
    dark = true,
)

private val PlumLight = Palette(
    background = Color(0xFFF2E9F3),
    card = Color(0xFFFBF5FC),
    popover = Color(0xFFFFFBFF),
    raised = Color(0xFFFDF8FE),
    accent = Color(0xFFEADBEA),
    foreground = Color(0xFF30203A),
    muted = Color(0xFF5C4866),
    faint = Color(0xFF66516F),
    primary = Color(0xFF664485),
    onPrimary = Color(0xFFFFFFFF),
    primarySoft = Color(0x1A664485),
    action = Color(0xFF993F2E),
    onAction = Color(0xFFFFF9F5),
    destructive = Color(0xFFA22648),
    warning = Color(0xFF744E0E),
    success = Color(0xFF2D6540),
    sleeves = listOf(
        Color(0xFFEAC7D7), Color(0xFFDCD4E9), Color(0xFFD0CDEB),
        Color(0xFFEBD8BD), Color(0xFFEFCBBD), Color(0xFFDECBED),
    ),
    dark = false,
)

private val StudioDark = Palette(
    background = Color(0xFF121B17),
    card = Color(0xFF1C2821),
    popover = Color(0xFF26332B),
    raised = Color(0xFF2E3B32),
    accent = Color(0xFF39483D),
    foreground = Color(0xFFF2F4E8),
    muted = Color(0xFFBDC9B7),
    faint = Color(0xFFB0BEA9),
    primary = Color(0xFFC9DF86),
    onPrimary = Color(0xFF242D19),
    primarySoft = Color(0x1FC9DF86),
    action = Color(0xFFD5EAA2),
    onAction = Color(0xFF222B18),
    destructive = Color(0xFFFF9C8A),
    warning = Color(0xFFF0C76D),
    success = Color(0xFF9BD2AE),
    sleeves = listOf(
        Color(0xFF473630), Color(0xFF3A492C), Color(0xFF284237),
        Color(0xFF4A4328), Color(0xFF4C3829), Color(0xFF363C47),
    ),
    dark = true,
)

private val StudioLight = Palette(
    background = Color(0xFFEFF2EA),
    card = Color(0xFFF9FBF5),
    popover = Color(0xFFFAFBF4),
    raised = Color(0xFFF9FAF1),
    accent = Color(0xFFE1E9D9),
    foreground = Color(0xFF253126),
    muted = Color(0xFF4B5A48),
    faint = Color(0xFF52614F),
    primary = Color(0xFF486026),
    onPrimary = Color(0xFFFFFFF7),
    primarySoft = Color(0x17486026),
    action = Color(0xFF2D4A2B),
    onAction = Color(0xFFF8FAEF),
    destructive = Color(0xFF992E25),
    warning = Color(0xFF704E00),
    success = Color(0xFF235D49),
    sleeves = listOf(
        Color(0xFFE4CFC5), Color(0xFFD4E0BD), Color(0xFFBFD8C8),
        Color(0xFFE2DCB9), Color(0xFFE4CDB9), Color(0xFFCFD7E0),
    ),
    dark = false,
)

private val DodoDark = Palette(
    background = Color(0xFF191817),
    card = Color(0xFF262422),
    popover = Color(0xFF302E2B),
    raised = Color(0xFF393633),
    accent = Color(0xFF433D39),
    foreground = Color(0xFFFFF2E7),
    muted = Color(0xFFD2C8C0),
    faint = Color(0xFFBEB1A7),
    primary = Color(0xFFF4A261),
    onPrimary = Color(0xFF331B0C),
    primarySoft = Color(0x1AF4A261),
    action = Color(0xFFFF6900),
    onAction = Color(0xFF291508),
    destructive = Color(0xFFFF9B90),
    warning = Color(0xFFFAD079),
    success = Color(0xFF9AD2A8),
    sleeves = listOf(
        Color(0xFF633820), Color(0xFF574229), Color(0xFF464626),
        Color(0xFF59362F), Color(0xFF34443E), Color(0xFF49333B),
    ),
    dark = true,
)

private val DodoLight = Palette(
    background = Color(0xFFF8F5F2),
    card = Color(0xFFFFFCF8),
    popover = Color(0xFFFFFDF9),
    raised = Color(0xFFFFFAF4),
    accent = Color(0xFFF2E4D9),
    foreground = Color(0xFF341F15),
    muted = Color(0xFF654B3A),
    faint = Color(0xFF735643),
    primary = Color(0xFF923B07),
    onPrimary = Color(0xFFFFFAF6),
    primarySoft = Color(0x17923B07),
    action = Color(0xFFAA460C),
    onAction = Color(0xFFFFF7EB),
    destructive = Color(0xFFA32A26),
    warning = Color(0xFF754B00),
    success = Color(0xFF24674D),
    sleeves = listOf(
        Color(0xFFFFD2AC), Color(0xFFF3DCA4), Color(0xFFDFD9AD),
        Color(0xFFF5C4B9), Color(0xFFC9DDD2), Color(0xFFE8CCD6),
    ),
    dark = false,
)

private val LagoonDark = Palette(
    background = Color(0xFF101C20),
    card = Color(0xFF192B30),
    popover = Color(0xFF203439),
    raised = Color(0xFF243D42),
    accent = Color(0xFF2B4349),
    foreground = Color(0xFFF0FAF9),
    muted = Color(0xFFB6CCCE),
    faint = Color(0xFFA6BDC2),
    primary = Color(0xFF84DDCA),
    onPrimary = Color(0xFF0D2B2C),
    primarySoft = Color(0x1F84DDCA),
    action = Color(0xFFFFB891),
    onAction = Color(0xFF321B13),
    destructive = Color(0xFFFFA5A5),
    warning = Color(0xFFF5CB78),
    success = Color(0xFF91D5B7),
    sleeves = listOf(
        Color(0xFF513930), Color(0xFF2B4146), Color(0xFF1D4746),
        Color(0xFF444233), Color(0xFF304358), Color(0xFF453741),
    ),
    dark = true,
)

private val LagoonLight = Palette(
    background = Color(0xFFEEF5F4),
    card = Color(0xFFF8FCFC),
    popover = Color(0xFFFFFFFF),
    raised = Color(0xFFF4FAF9),
    accent = Color(0xFFD9E8E7),
    foreground = Color(0xFF122C32),
    muted = Color(0xFF425C61),
    faint = Color(0xFF4F6467),
    primary = Color(0xFF00685F),
    onPrimary = Color(0xFFF5FFFD),
    primarySoft = Color(0x1700685F),
    action = Color(0xFFA34025),
    onAction = Color(0xFFFFFFFF),
    destructive = Color(0xFFA12935),
    warning = Color(0xFF714E0B),
    success = Color(0xFF24664A),
    sleeves = listOf(
        Color(0xFFF6D5BD), Color(0xFFD4DFE3), Color(0xFFBDE2DB),
        Color(0xFFE6DFC6), Color(0xFFC1D7E6), Color(0xFFE6CED4),
    ),
    dark = false,
)

private val IrisDark = Palette(
    background = Color(0xFF141521),
    card = Color(0xFF222339),
    popover = Color(0xFF292B42),
    raised = Color(0xFF323451),
    accent = Color(0xFF3C3E59),
    foreground = Color(0xFFF5F4FF),
    muted = Color(0xFFC2C3DA),
    faint = Color(0xFFB1B3CD),
    primary = Color(0xFFB5BBFF),
    onPrimary = Color(0xFF1C1E39),
    primarySoft = Color(0x1FB5BBFF),
    action = Color(0xFFC8B5FF),
    onAction = Color(0xFF231B3C),
    destructive = Color(0xFFFFA5A5),
    warning = Color(0xFFF5CB78),
    success = Color(0xFF91D5B7),
    sleeves = listOf(
        Color(0xFF463454), Color(0xFF303755), Color(0xFF423863),
        Color(0xFF513947), Color(0xFF2E4550), Color(0xFF383759),
    ),
    dark = true,
)

private val IrisLight = Palette(
    background = Color(0xFFF3F3FB),
    card = Color(0xFFFCFCFF),
    popover = Color(0xFFFFFFFF),
    raised = Color(0xFFF7F7FF),
    accent = Color(0xFFE3E4F3),
    foreground = Color(0xFF22223B),
    muted = Color(0xFF555771),
    faint = Color(0xFF606282),
    primary = Color(0xFF49469E),
    onPrimary = Color(0xFFFFFFFF),
    primarySoft = Color(0x1749469E),
    action = Color(0xFF6046A9),
    onAction = Color(0xFFFFFFFF),
    destructive = Color(0xFFA12935),
    warning = Color(0xFF714E0B),
    success = Color(0xFF24664A),
    sleeves = listOf(
        Color(0xFFE0CFE9), Color(0xFFCBD7F0), Color(0xFFD5CCF0),
        Color(0xFFEBD0D9), Color(0xFFC2DBE1), Color(0xFFD1D0E8),
    ),
    dark = false,
)

private val NewYearDark = Palette(
    background = Color(0xFF10251F),
    card = Color(0xFF19332A),
    popover = Color(0xFF20392F),
    raised = Color(0xFF234034),
    accent = Color(0xFF284137),
    foreground = Color(0xFFF3F5EF),
    muted = Color(0xFFB6CCC2),
    faint = Color(0xFFA7BEB3),
    primary = Color(0xFFF3CA7A),
    onPrimary = Color(0xFF261B0F),
    primarySoft = Color(0x1FF3CA7A),
    action = Color(0xFFE9C382),
    onAction = Color(0xFF261B0F),
    destructive = Color(0xFFFFA39A),
    warning = Color(0xFFF5CC7E),
    success = Color(0xFFADD9A8),
    sleeves = listOf(
        Color(0xFF624247), Color(0xFF57513A), Color(0xFF244738),
        Color(0xFF3A5550), Color(0xFF644D34), Color(0xFF394B55),
    ),
    dark = true,
)

private val NewYearLight = Palette(
    background = Color(0xFFEAF2ED),
    card = Color(0xFFF6FAF7),
    popover = Color(0xFFFDFFFD),
    raised = Color(0xFFF3F8F4),
    accent = Color(0xFFD6E4DB),
    foreground = Color(0xFF19372B),
    muted = Color(0xFF3F594E),
    faint = Color(0xFF476254),
    primary = Color(0xFF6C4415),
    onPrimary = Color(0xFFF7FBF6),
    primarySoft = Color(0x176C4415),
    action = Color(0xFF264F3D),
    onAction = Color(0xFFF7FBF6),
    destructive = Color(0xFF8D222B),
    warning = Color(0xFF69470F),
    success = Color(0xFF285C39),
    sleeves = listOf(
        Color(0xFFE6CCC9), Color(0xFFE3DABE), Color(0xFFD0E3D8),
        Color(0xFFCDDFDC), Color(0xFFE8D5B9), Color(0xFFD4DFE8),
    ),
    dark = false,
)

fun paletteOf(colorway: Colorway, dark: Boolean): Palette = when (colorway) {
    Colorway.Coffee, Colorway.Cover -> if (dark) CoffeeDark else CoffeeLight
    Colorway.Graphite -> if (dark) GraphiteDark else GraphiteLight
    Colorway.Midnight -> if (dark) MidnightDark else MidnightLight
    Colorway.Plum -> if (dark) PlumDark else PlumLight
    Colorway.Studio -> if (dark) StudioDark else StudioLight
    Colorway.Dodo -> if (dark) DodoDark else DodoLight
    Colorway.Lagoon -> if (dark) LagoonDark else LagoonLight
    Colorway.Iris -> if (dark) IrisDark else IrisLight
    Colorway.NewYear -> if (dark) NewYearDark else NewYearLight
}

/** The cover supplies the stage colour; library palette and light mode never tint its controls. */
val PlayerPalette = Palette(
    background = Color(0xFF171819), card = Color(0xFF232527), popover = Color(0xFF2D3032),
    raised = Color(0xFF343739), accent = Color(0xFF414547),
    foreground = Color(0xFFF5F5F5), muted = Color(0xFFD6D6D6), faint = Color(0xFFBCBCBC),
    primary = Color(0xFFF5F5F5), onPrimary = Color(0xFF171819),
    primarySoft = Color(0x24F5F5F5),
    action = Color(0xFFF5F5F5), onAction = Color(0xFF171819),
    destructive = Color(0xFFFF859B), warning = Color(0xFFF2C14E), success = Color(0xFF6FCF97),
    sleeves = listOf(Color(0xFF282828), Color(0xFF343434), Color(0xFF404040)),
    dark = true,
)

object Radius {
    val cover = RoundedCornerShape(5.dp)
    val tile = RoundedCornerShape(8.dp)
    val row = RoundedCornerShape(10.dp)
    val panel = RoundedCornerShape(14.dp)
    val hero = RoundedCornerShape(18.dp)
}

private fun onest(weight: Int) = Font(
    R.font.onest_variable,
    FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

val Onest = FontFamily(onest(400), onest(500), onest(600), onest(700))

val Unbounded = FontFamily(Font(R.font.unbounded_medium, FontWeight.Medium))

object Type {
    val display = TextStyle(
        fontFamily = Unbounded, fontWeight = FontWeight.Medium,
        fontSize = 30.sp, lineHeight = 32.sp, letterSpacing = (-0.02).em,
    )
    val title = TextStyle(
        fontFamily = Unbounded, fontWeight = FontWeight.Medium,
        fontSize = 24.sp, lineHeight = 32.sp, letterSpacing = (-0.015).em,
    )
    val section = TextStyle(
        fontFamily = Onest, fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp, lineHeight = 25.sp, letterSpacing = (-0.025).em,
    )
    val heading = TextStyle(
        fontFamily = Onest, fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp, lineHeight = 24.sp, letterSpacing = (-0.025).em,
    )
    val track = TextStyle(
        fontFamily = Onest, fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp, lineHeight = 21.sp, letterSpacing = (-0.012).em,
    )
    val body = TextStyle(fontFamily = Onest, fontSize = 15.sp, lineHeight = 22.sp)
    val small = TextStyle(fontFamily = Onest, fontSize = 14.sp, lineHeight = 20.sp)
    val tiny = TextStyle(fontFamily = Onest, fontSize = 13.sp, lineHeight = 17.sp)
    val micro = TextStyle(fontFamily = Onest, fontSize = 12.sp, lineHeight = 16.sp)
}

val LocalPalette = compositionLocalOf { CoffeeDark }

private val LocalLibraryPalette = compositionLocalOf<Palette?> { null }

@Composable
internal fun PlayerTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLibraryPalette provides LocalPalette.current) {
        CaimackTheme(dark = true, colorway = LocalColorway.current, palette = PlayerPalette, content = content)
    }
}

/** Restore the active app theme for the entire overlay, including any dialogs it opens. */
@Composable
internal fun PlayerOverlay(content: @Composable () -> Unit) {
    val palette = LocalLibraryPalette.current
    if (palette == null) {
        content()
    } else {
        CompositionLocalProvider(LocalContentColor provides palette.foreground) {
            CaimackTheme(dark = palette.dark, colorway = LocalColorway.current, palette = palette, content = content)
        }
    }
}

@Composable
fun CaimackTheme(
    dark: Boolean = isSystemInDarkTheme(),
    colorway: Colorway = Colorway.Coffee,
    palette: Palette = paletteOf(colorway, dark),
    content: @Composable () -> Unit,
) {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val colors = base.copy(
        primary = palette.action,
        onPrimary = palette.onAction,
        secondary = palette.primary,
        onSecondary = palette.onPrimary,
        background = palette.background,
        onBackground = palette.foreground,
        surface = palette.background,
        onSurface = palette.foreground,
        surfaceVariant = palette.raised,
        onSurfaceVariant = palette.muted,
        surfaceContainer = palette.card,
        surfaceContainerHigh = palette.popover,
        surfaceContainerHighest = palette.raised,
        outline = palette.controlBorder,
        outlineVariant = palette.border,
        error = palette.destructive,
    )

    val typography = Typography(
        displaySmall = Type.display,
        headlineSmall = Type.title,
        titleMedium = Type.section,
        bodyLarge = Type.body,
        bodyMedium = Type.small,
        bodySmall = Type.tiny,
        labelLarge = Type.small.copy(fontWeight = FontWeight.Medium),
        labelMedium = Type.tiny.copy(fontWeight = FontWeight.Medium),
        labelSmall = Type.micro.copy(fontWeight = FontWeight.Medium),
    )

    CompositionLocalProvider(LocalPalette provides palette, LocalColorway provides colorway) {
        MaterialTheme(
            colorScheme = colors,
            typography = typography,
            shapes = Shapes(
                extraSmall = Radius.cover,
                small = Radius.row,
                medium = Radius.row,
                large = Radius.panel,
                extraLarge = Radius.panel,
            ),
            content = content,
        )
    }
}
