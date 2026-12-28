package ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.sp

/**
 * TracQi design-system tokens (design-system.md, "Colour tokens"), dark and light.
 *
 * Every value is the design system's own; nothing here is derived from MxT's old palette.
 * Read them through [TqTheme.colors], which follows [MxTTheme]'s `darkTheme` and defaults
 * to the dark set when no theme wraps the content.
 */
@Immutable
class TqColors(
    /** tq-bg: screen ground under the grid and glow. */
    val bg: Color,
    /** tq-plate-1: plate (card) gradient top. */
    val plate1: Color,
    /** tq-plate-2: plate gradient bottom; chart plot background. */
    val plate2: Color,
    /** tq-nav: navigation rail background (drawn at 92 % alpha by the rail). */
    val nav: Color,
    /** tq-text: primary text, hero numbers. */
    val text: Color,
    /** tq-text-2: secondary text. */
    val text2: Color,
    /** tq-text-3: meta text, kickers, outlines. */
    val text3: Color,
    /** tq-line: hairlines and dividers. */
    val line: Color,
    /** tq-amber: brand and primary action fill (text on it: [onAccent]). */
    val amber: Color,
    /** Amber link hover (dark theme; the light theme has none, so it equals [amber]). */
    val amberHover: Color,
    /** tq-lime: good, validated, connected. */
    val lime: Color,
    /** tq-mint: efficiency accent. */
    val mint: Color,
    /** tq-blue: info, devices. */
    val blue: Color,
    /** tq-coral: bad, errors, failed. */
    val coral: Color,
    /** tq-on-accent: text and icons on amber and accent fills. */
    val onAccent: Color,
    /** tq-grid: 32 px engineering grid lines on the screen ground. */
    val grid: Color,
    /** tq-glow: violet glow at the top-right of the screen ground. */
    val glow: Color,
    /** tq-ok / tq-ok-fill: success chip text and fill. */
    val ok: Color,
    val okFill: Color,
    /** tq-warn / tq-warn-fill: warning chip, draft banner. */
    val warn: Color,
    val warnFill: Color,
    /** tq-bad / tq-bad-fill: error chip. */
    val bad: Color,
    val badFill: Color,
    /** tq-info / tq-info-fill: info chip. */
    val info: Color,
    val infoFill: Color,
    /** Accent violet #A98BFF: active nav text-bg, selected tab underline, selected-cell outline, highlighted plate border. */
    val violet: Color,
    /** Violet at 15 % (nav indicator pill; segmented active is 16 %). */
    val violetFill: Color,
    /** Violet at 35 % (nested nav left line). */
    val violetLine: Color,
    /** chart-grid: chart gridlines. */
    val chartGrid: Color,
    /** chart-axis: chart axis labels (mono). */
    val chartAxis: Color,
    /** chart-1 … chart-10, in series order. */
    val chart: List<Color>,
    val isDark: Boolean,
    /** Base of the neutral translucent strokes: white in dark, the ink colour in light. */
    val ink: Color,
    /** Outline button border: 1 px rgba(255,255,255,.16) in dark. */
    val outlineBorder: Color,
    /** Input / search border: 1 px rgba(255,255,255,.14) in dark. */
    val fieldBorder: Color,
    /** Table row hairline: rgba(255,255,255,.07) in dark. */
    val rowLine: Color,
    /** Primary button label/icon and [ui.components.tq.TqLink] default text (readable >= 4.5:1 in both themes). */
    val primaryText: Color,
    /** Primary button and [ui.components.tq.TqLink] hover text. */
    val primaryTextHover: Color,
    /** mxt-primary-edge: primary button default 1 dp outline. */
    val primaryEdge: Color,
    /** mxt-primary-hover: primary button hover interior fill. */
    val primaryHover: Color,
    /** Primary button pressed interior fill. */
    val primaryPressed: Color,
    /** mxt-control-edge-hover: outline button and picker hover/open border. */
    val controlEdgeHover: Color,
    /** mxt-control-hover: outline button and picker hover interior fill. */
    val controlHover: Color,
    /** Outline button and picker pressed interior fill. */
    val controlPressed: Color,
    /** mxt-quiet-fill: picker default interior fill. */
    val quietFill: Color,
    /** mxt-band-1: WriteBand vertical gradient top stop. */
    val band1: Color,
    /** mxt-band-2: WriteBand vertical gradient bottom stop. */
    val band2: Color,
    /** mxt-band-edge: WriteBand 1 dp border and dropdown menu border. */
    val bandEdge: Color,
    /** shadow-band: upward fade above a pinned PageWithWriteBand. */
    val bandShadow: Color,
    /** mxt-cell-changed: MapTable inset ring on cells a write would change. */
    val cellChanged: Color,
    val textFaint: Color,
    val hover: Color,
    val chipFill: Color,
    val badEdge: Color,
    val signalTint: Color,
    val signalEdge: Color,
    val hitFill: Color,
    val draftFill: Color,
    val scrim: Color,
    val dropEdge: Color,
    val dropFill: Color,
    val mapLo: Color,
    val mapHi: Color,
    val deltaUpMin: Color,
    val deltaUp: Color,
    val deltaDownMin: Color,
    val deltaDown: Color,
    val chartCurrent: Color,
)

private fun argb(hex: Long) = Color(hex)
private fun rgba(hex: Long, alpha: Float) = Color(hex).copy(alpha = alpha)

val TqDarkColors = TqColors(
    bg = argb(0xFF09090B),
    plate1 = argb(0xFF0E0B18),
    plate2 = argb(0xFF08060E),
    nav = argb(0xFF0C0A14),
    text = argb(0xFFF7F3FF),
    text2 = argb(0xFFB4ADC6),
    text3 = argb(0xFF8C85A0),
    line = rgba(0xFFFFFFFF, 0.08f),
    amber = argb(0xFFF9B925),
    amberHover = argb(0xFFFFE08A),
    lime = argb(0xFFB8F516),
    mint = argb(0xFF4FF0C1),
    blue = argb(0xFF52A8FF),
    coral = argb(0xFFEF6157),
    onAccent = argb(0xFF0B0816),
    grid = rgba(0xFFFFFFFF, 0.018f),
    glow = rgba(0xFF5B12C9, 0.2f),
    ok = argb(0xFFB8F516),
    okFill = rgba(0xFFB8F516, 0.12f),
    warn = argb(0xFFF9B925),
    warnFill = rgba(0xFFF9B925, 0.13f),
    bad = argb(0xFFEF6157),
    badFill = rgba(0xFFEF6157, 0.13f),
    info = argb(0xFF52A8FF),
    infoFill = rgba(0xFF52A8FF, 0.13f),
    violet = argb(0xFFA98BFF),
    violetFill = rgba(0xFFA98BFF, 0.15f),
    violetLine = rgba(0xFFA98BFF, 0.35f),
    chartGrid = rgba(0xFFFFFFFF, 0.08f),
    chartAxis = argb(0xFF8C85A0),
    chart = listOf(
        argb(0xFFF9B925), argb(0xFFB8F516), argb(0xFF52A8FF), argb(0xFF4FF0C1), argb(0xFFEF6157),
        argb(0xFFC46BFF), argb(0xFFFF7AB6), argb(0xFF22D3EE), argb(0xFFFFE14D), argb(0xFF6C8CFF),
    ),
    isDark = true,
    ink = argb(0xFFFFFFFF),
    outlineBorder = rgba(0xFFFFFFFF, 0.16f),
    fieldBorder = rgba(0xFFFFFFFF, 0.14f),
    rowLine = rgba(0xFFFFFFFF, 0.07f),
    primaryText = argb(0xFFF9B925),
    primaryTextHover = argb(0xFFFFE08A),
    primaryEdge = rgba(0xFFF9B925, 0.72f),
    primaryHover = rgba(0xFFF9B925, 0.10f),
    primaryPressed = rgba(0xFFF9B925, 0.18f),
    controlEdgeHover = rgba(0xFFFFFFFF, 0.28f),
    controlHover = rgba(0xFFFFFFFF, 0.05f),
    controlPressed = rgba(0xFFFFFFFF, 0.09f),
    quietFill = rgba(0xFFFFFFFF, 0.025f),
    band1 = argb(0xFF110E1C),
    band2 = argb(0xFF0A0811),
    bandEdge = rgba(0xFFFFFFFF, 0.13f),
    bandShadow = rgba(0xFF09090B, 0.78f),
    cellChanged = argb(0xFFF9B925),
    textFaint = argb(0xFF6B6580),
    hover = argb(0x08FFFFFF),
    chipFill = argb(0x12FFFFFF),
    badEdge = argb(0x66EF6157),
    signalTint = argb(0x1AA98BFF),
    signalEdge = argb(0x99A98BFF),
    hitFill = argb(0x47A98BFF),
    draftFill = argb(0x0DF9B925),
    scrim = argb(0xB805040A),
    dropEdge = argb(0x73A98BFF),
    dropFill = argb(0x0DA98BFF),
    mapLo = argb(0x0DA98BFF),
    mapHi = argb(0x8CA98BFF),
    deltaUpMin = argb(0x24F9B925),
    deltaUp = argb(0x80F9B925),
    deltaDownMin = argb(0x2452A8FF),
    deltaDown = argb(0x8052A8FF),
    chartCurrent = argb(0x99F7F3FF),
)

val TqLightColors = TqColors(
    bg = argb(0xFFF3F2F7),
    plate1 = argb(0xFFFFFFFF),
    plate2 = argb(0xFFFAF9FC),
    nav = argb(0xFFFFFFFF),
    text = argb(0xFF15121D),
    text2 = argb(0xFF4A4558),
    text3 = argb(0xFF6B6580),
    line = rgba(0xFF15121D, 0.10f),
    amber = argb(0xFFE8A80E),
    amberHover = argb(0xFFE8A80E),
    lime = argb(0xFF3DAA00),
    mint = argb(0xFF0E8C6B),
    blue = argb(0xFF1565C8),
    coral = argb(0xFFC9372C),
    onAccent = argb(0xFF0B0816),
    grid = rgba(0xFF15121D, 0.035f),
    glow = rgba(0xFF5B12C9, 0.07f),
    ok = argb(0xFF237A00),
    okFill = rgba(0xFF3DAA00, 0.13f),
    warn = argb(0xFF7A5000),
    warnFill = rgba(0xFFE8A80E, 0.20f),
    bad = argb(0xFFA92A1F),
    badFill = rgba(0xFFC9372C, 0.11f),
    info = argb(0xFF0F4E9C),
    infoFill = rgba(0xFF1565C8, 0.10f),
    violet = argb(0xFFA98BFF),
    violetFill = rgba(0xFFA98BFF, 0.15f),
    violetLine = rgba(0xFFA98BFF, 0.35f),
    chartGrid = rgba(0xFF15121D, 0.08f),
    chartAxis = argb(0xFF6B6580),
    chart = listOf(
        argb(0xFFC98A00), argb(0xFF3DAA00), argb(0xFF1565C8), argb(0xFF0E8C6B), argb(0xFFC9372C),
        argb(0xFF8A3FD1), argb(0xFFC2306F), argb(0xFF0E8FA8), argb(0xFFA07800), argb(0xFF3F5FD6),
    ),
    isDark = false,
    ink = argb(0xFF15121D),
    outlineBorder = rgba(0xFF15121D, 0.22f),
    fieldBorder = rgba(0xFF15121D, 0.20f),
    rowLine = rgba(0xFF15121D, 0.08f),
    primaryText = argb(0xFF7A5000),
    primaryTextHover = argb(0xFF5C3C00),
    primaryEdge = rgba(0xFF9E6800, 0.75f),
    primaryHover = rgba(0xFFE8A80E, 0.12f),
    primaryPressed = rgba(0xFFE8A80E, 0.20f),
    controlEdgeHover = rgba(0xFF15121D, 0.36f),
    controlHover = rgba(0xFF15121D, 0.05f),
    controlPressed = rgba(0xFF15121D, 0.09f),
    quietFill = rgba(0xFF15121D, 0.03f),
    band1 = argb(0xFFFFFFFF),
    band2 = argb(0xFFF7F5FB),
    bandEdge = rgba(0xFF15121D, 0.16f),
    bandShadow = rgba(0xFF15121D, 0.12f),
    cellChanged = argb(0xFFC98A00),
    textFaint = argb(0xFF6B6580),
    hover = rgba(0xFF15121D, 0.05f),
    chipFill = rgba(0xFF15121D, 0.08f),
    badEdge = rgba(0xFFA92A1F, 0.75f),
    signalTint = rgba(0xFF5B30B5, 0.10f),
    signalEdge = rgba(0xFF5B30B5, 0.72f),
    hitFill = rgba(0xFF5B30B5, 0.20f),
    draftFill = rgba(0xFFE8A80E, 0.12f),
    scrim = rgba(0xFF15121D, 0.55f),
    dropEdge = rgba(0xFF5B30B5, 0.68f),
    dropFill = rgba(0xFF5B30B5, 0.07f),
    mapLo = rgba(0xFFA98BFF, 0.05f),
    mapHi = rgba(0xFFA98BFF, 0.39f),
    deltaUpMin = rgba(0xFFC98A00, 0.14f),
    deltaUp = rgba(0xFFC98A00, 0.50f),
    deltaDownMin = rgba(0xFF1565C8, 0.14f),
    deltaDown = rgba(0xFF1565C8, 0.40f),
    chartCurrent = rgba(0xFF15121D, 0.62f),
)

/**
 * The three bundled families (design-system.md, "Fonts"). All SIL OFL; the licence texts sit
 * beside the files under `fonts/`. Nothing is loaded from the network.
 */
object TqFonts {
    /** Chakra Petch 600 / 700: headings and big numbers. */
    val Display: FontFamily = FontFamily(
        Font(resource = "fonts/ChakraPetch-SemiBold.ttf", weight = FontWeight.SemiBold),
        Font(resource = "fonts/ChakraPetch-Bold.ttf", weight = FontWeight.Bold),
    )

    /** Schibsted Grotesk 400 / 500 / 600 / 700: body text. */
    val Body: FontFamily = FontFamily(
        Font(resource = "fonts/SchibstedGrotesk-Regular.ttf", weight = FontWeight.Normal),
        Font(resource = "fonts/SchibstedGrotesk-Medium.ttf", weight = FontWeight.Medium),
        Font(resource = "fonts/SchibstedGrotesk-SemiBold.ttf", weight = FontWeight.SemiBold),
        Font(resource = "fonts/SchibstedGrotesk-Bold.ttf", weight = FontWeight.Bold),
    )

    /** JetBrains Mono 500 / 600 / 700: labels, buttons, table numbers, kickers, chips. */
    val Mono: FontFamily = FontFamily(
        Font(resource = "fonts/JetBrainsMono-Medium.ttf", weight = FontWeight.Medium),
        Font(resource = "fonts/JetBrainsMono-SemiBold.ttf", weight = FontWeight.SemiBold),
        Font(resource = "fonts/JetBrainsMono-Bold.ttf", weight = FontWeight.Bold),
    )
}

/**
 * The ten TracQi type styles (design-system.md, "Type styles"), plus [monoNumbers]
 * (mono with tabular figures) for tables and tiles. Where the design gives a range the
 * middle is used: body-medium 14. MxT's map, readout and row styles use the same bundled families.
 */
@Immutable
class TqTypography(
    val displaySmall: TextStyle,
    val headlineLarge: TextStyle,
    val titleLarge: TextStyle,
    val titleMedium: TextStyle,
    val bodyLarge: TextStyle,
    val bodyMedium: TextStyle,
    val bodySmall: TextStyle,
    val labelLarge: TextStyle,
    val labelMedium: TextStyle,
    val labelSmall: TextStyle,
    val monoNumbers: TextStyle,
    val value: TextStyle,
    val titleCard: TextStyle,
    val rowTitle: TextStyle,
    val chip: TextStyle,
    val dataSmall: TextStyle,
    val dataLarge: TextStyle,
    val readout: TextStyle,
    val file: TextStyle,
)

internal fun tqTypography(): TqTypography = TqTypography(
    displaySmall = TextStyle(
        fontFamily = TqFonts.Display, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 35.7.sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = TqFonts.Display, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 30.8.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = TqFonts.Display, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 26.4.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = TqFonts.Display, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 22.5.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = TqFonts.Body, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 22.5.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = TqFonts.Body, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.3.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = TqFonts.Body, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.2.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, lineHeight = 12.5.sp,
        letterSpacing = 1.4.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = TqFonts.Mono, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 18.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, fontSize = 10.5.sp, lineHeight = 12.6.sp,
        letterSpacing = 2.sp,
    ),
    monoNumbers = TextStyle(
        fontFamily = TqFonts.Mono, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp,
        fontFeatureSettings = "tnum",
    ),
    value = TextStyle(fontFamily = TqFonts.Display, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 28.sp, fontFeatureSettings = "tnum"),
    titleCard = TextStyle(fontFamily = TqFonts.Display, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 24.sp),
    rowTitle = TextStyle(fontFamily = TqFonts.Body, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.2.sp),
    chip = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, fontSize = 10.5.sp, lineHeight = 10.5.sp, letterSpacing = 1.2.sp),
    dataSmall = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.Medium, fontSize = 11.5.sp, lineHeight = 15.sp, fontFeatureSettings = "tnum"),
    dataLarge = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 19.8.sp, fontFeatureSettings = "tnum"),
    readout = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.SemiBold, fontSize = 26.sp, lineHeight = 28.6.sp, fontFeatureSettings = "tnum"),
    file = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 28.8.sp),
)
