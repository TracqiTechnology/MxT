// MxT's own design tokens for Compose Desktop, on top of the app's TracQi tokens (reference, not drop-in).
//
// The TracQi tokens are already in the app: ui/theme/TqTokens.kt (TqTheme.colors, TqTheme.typography, TqFonts),
// applied by MxTTheme, with the components in ui/components/tq/. This file holds only what those lack.
// Put it beside TqTokens.kt and read both. Dark only: the app runs dark, and these have no light values.
//
// Tokens of the design system that are TqColors fields, not repeated here:
//   tq-bg bg · tq-plate-1 plate1 · tq-plate-2 plate2 · tq-nav nav · tq-text text · tq-text-2 text2 · tq-text-3 text3
//   tq-line line · mxt-row-line rowLine · mxt-control-edge outlineBorder · tq-amber amber · tq-on-accent onAccent
//   tq-lime lime · tq-coral coral · tq-blue blue · tq-ok ok · tq-warn warn · tq-bad bad · tq-info info (and their fills)
//   mxt-signal violet · mxt-signal-fill violetFill · mxt-tree violetLine · mxt-link amber · mxt-link-hover amberHover
//   mxt-link-quiet text3 · mxt-focus text · mxt-cell-changed amber · chart-grid chartGrid · chart-axis chartAxis
//   chart-1 … chart-10 chart[0] … chart[9]
//   mxt-chart-target amber · mxt-chart-actual violet · mxt-chart-logged blue · mxt-chart-knock coral
// Type styles that are TqTypography fields:
//   type-page-title displaySmall · type-screen-title headlineLarge · type-title-large titleLarge
//   type-plate-title titleMedium · type-body-large bodyLarge · type-body bodyMedium · type-body-small bodySmall
//   type-button labelLarge · type-nav labelMedium · type-kicker labelSmall · type-data monoNumbers
// Shapes are TqShapes and ChamferShape (ui/components/tq/Shapes.kt).
package ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object MxtColors {
    val textFaint = Color(0xFF6B6580)  // mxt-text-faint: placeholder glyphs only
    val controlEdgeHover = Color(0x47FFFFFF)  // mxt-control-edge-hover
    val controlHover = Color(0x0DFFFFFF)  // mxt-control-hover
    val hover = Color(0x08FFFFFF)  // mxt-hover
    val quietFill = Color(0x06FFFFFF)  // mxt-quiet-fill
    val chipFill = Color(0x12FFFFFF)  // mxt-chip-fill
    val primaryEdge = Color(0xB8F9B925)  // mxt-primary-edge: outline of the primary button
    val primaryHover = Color(0x1AF9B925)  // mxt-primary-hover
    val badEdge = Color(0x66EF6157)  // mxt-bad-edge
    val signalTint = Color(0x1AA98BFF)  // mxt-signal-tint
    val signalEdge = Color(0x99A98BFF)  // mxt-signal-edge
    val hitFill = Color(0x47A98BFF)  // mxt-hit-fill: matched letters in the Plotter's channel list
    val draftFill = Color(0x0DF9B925)  // mxt-draft-fill: the draft's row in the revisions list
    val band1 = Color(0xFF110E1C)  // mxt-band-1: write band gradient, top
    val band2 = Color(0xFF0A0811)  // mxt-band-2: write band gradient, bottom
    val bandEdge = Color(0x21FFFFFF)  // mxt-band-edge
    val scrim = Color(0xB805040A)  // mxt-scrim: the veil behind a dialog
    val dropEdge = Color(0x73A98BFF)  // mxt-drop-edge
    val dropFill = Color(0x0DA98BFF)  // mxt-drop-fill
    val mapLo = Color(0x0DA98BFF)  // mxt-map-lo
    val mapHi = Color(0x8CA98BFF)  // mxt-map-hi
    val deltaUpMin = Color(0x24F9B925)  // mxt-delta-up-min
    val deltaUp = Color(0x80F9B925)  // mxt-delta-up
    val deltaDownMin = Color(0x2452A8FF)  // mxt-delta-down-min
    val deltaDown = Color(0x8052A8FF)  // mxt-delta-down
    val chartCurrent = Color(0x99F7F3FF)  // mxt-chart-current: what the revision holds now, under a proposed line
}

/** Map table fills. Values: violet alpha from mapLo to mapHi by value. Change view: blue down, amber up,
 *  alpha from 0.14 to 0.5 by |change| / largest |change|; no change = no fill. */
object MxtMapRamp {
    fun value(tq: TqColors, t: Float): Color = tq.violet.copy(alpha = 0.05f + t.coerceIn(0f, 1f) * 0.50f)
    fun change(tq: TqColors, pct: Float, maxAbs: Float): Color =
        if (pct == 0f || maxAbs == 0f) Color.Transparent
        else (if (pct > 0f) tq.amber else tq.blue).copy(alpha = 0.14f + (kotlin.math.abs(pct) / maxAbs).coerceIn(0f, 1f) * 0.36f)
}

/** The type styles TqTypography lacks. type-chip is set uppercase; figures use tabular numbers ("tnum"). */
object MxtType {
    val value = TextStyle(fontFamily = TqFonts.Display, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 28.sp, fontFeatureSettings = "tnum")  // type-value: the new figure in a write band
    val titleCard = TextStyle(fontFamily = TqFonts.Display, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 24.sp)  // type-title-medium: car and customer names on cards
    val rowTitle = TextStyle(fontFamily = TqFonts.Body, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.2.sp)  // type-row-title
    val chip = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, fontSize = 10.5.sp, lineHeight = 10.5.sp, letterSpacing = 1.2.sp)  // type-chip; also the revision's state word
    val dataSmall = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.Medium, fontSize = 11.5.sp, lineHeight = 15.sp, fontFeatureSettings = "tnum")  // type-data-small: map cells, channel keys
    val dataLarge = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 19.8.sp, fontFeatureSettings = "tnum")  // type-data-large: the old figure in a write band
    val readout = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.SemiBold, fontSize = 26.sp, lineHeight = 28.6.sp, fontFeatureSettings = "tnum")  // type-readout
    val file = TextStyle(fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 28.8.sp)  // type-file
}

object MxtDimens {
    val space1 = 4.dp
    val space2 = 8.dp
    val space3 = 12.dp
    val space4 = 16.dp
    val space5 = 20.dp
    val space6 = 24.dp
    val space7 = 28.dp
    val space8 = 40.dp
    val space9 = 48.dp
    val chamferPlate = 14.dp
    val chamferDrop = 12.dp
    val chamferChip = 5.dp
    val chamferTag = 4.dp
    val sizeRail = 248.dp  // TqNavDefaults.Width is 232 today
    val sizeNavRow = 40.dp
    val sizeBar = 32.dp  // the revision bar (DraftBanner)
    val sizeTab = 44.dp
    val sizeRow = 52.dp  // a field row
    val sizeRowMd = 44.dp  // a dialog row
    val sizeRowSm = 38.dp  // a row-list row
    val sizeRowTall = 72.dp
    val sizeButton = 48.dp
    val sizeButtonSm = 38.dp
    val sizeButtonXs = 28.dp  // BAR_ACTION_HEIGHT in DraftBannerStyle.kt
    val sizeInputSm = 40.dp
    val sizeChip = 24.dp
    val sizeTag = 18.dp
    val sizeCellH = 26.dp  // MapTable's CELL_HEIGHT is 24 today
    val sizeCellW = 44.dp
    val sizeCellNarrow = 25.dp
    val sizeAvatar = 34.dp
    val sizeDot = 8.dp
    val sizeStateDot = 6.dp
    val sizeCheck = 18.dp
    val sizeContentTool = 1100.dp
    val sizeContentList = 960.dp
    val sizeContentForm = 600.dp
    val sizeDialog = 560.dp
    val sizePaneAxis = 56.dp
    val sizePaneHead = 30.dp
}

// The logo. The wordmark and mark are files, never drawn or tinted in code.
// Copy them from the design system's Logos group into src/main/resources/brand/.
object MxtBrand {
    const val wordmark = "brand/mxt-wordmark.svg"  // M, crossed pistons, T; dark grounds
    const val mark = "brand/mxt-mark.svg"  // the pistons alone
    val wordmarkHeight = 30.dp  // in the app's header
    val wordmarkMinHeight = 20.dp  // below this, use the app icon
    const val wordmarkAspect = 3.06f  // width / height
}
