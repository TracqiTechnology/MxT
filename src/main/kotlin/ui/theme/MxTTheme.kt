package ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ui.components.tq.ChamferShape

/**
 * The active TracQi colour tokens. Defaults to the dark set, so a composable used without
 * [MxTTheme] (most existing tests) still renders in the app's dark look.
 */
val LocalTqColors: ProvidableCompositionLocal<TqColors> = staticCompositionLocalOf { TqDarkColors }

/** The active TracQi type styles (see [TqTypography]). */
val LocalTqTypography: ProvidableCompositionLocal<TqTypography> = staticCompositionLocalOf { tqTypography() }

/** Accessor for the TracQi tokens: `TqTheme.colors.plate1`, `TqTheme.typography.labelLarge`. */
object TqTheme {
    val colors: TqColors
        @Composable @ReadOnlyComposable get() = LocalTqColors.current
    val typography: TqTypography
        @Composable @ReadOnlyComposable get() = LocalTqTypography.current
}

/**
 * MxT's theme: the TracQi design system (dark by default).
 *
 * The app always runs dark (`darkTheme = true`, every call site uses the default); light is
 * reachable only through this parameter (screenshot harness, tests). The Material 3 roles are
 * mapped from the tokens so existing Material call sites keep their meaning:
 *
 * | Material role | Token |
 * | --- | --- |
 * | primary | amber in dark (on-colour on-accent); in light the readable amber text colour warn #7A5000 (on-colour white): Material draws text actions, links, checks and switches in `primary`, and amber #E8A80E is only 2.1:1 on a light surface. [TqColors.amber] fills (the Tq buttons) are unaffected |
 * | primaryContainer | amber (on-colour: on-accent): badges, the rail logo tint |
 * | secondary / secondaryContainer | violet / violet 15 % |
 * | tertiary | ok (lime in dark): success text and icons |
 * | error | coral: failures; the BETA/ALPHA chips use warn/bad directly |
 * | background, surface | bg |
 * | surfaceContainerLowest/Low/Container | plate-2 / plate-1 / plate-1 |
 * | onSurface / onSurfaceVariant | text / text-2 |
 * | outline / outlineVariant | text-3 / line |
 *
 * `surfaceContainerHigh/Highest` and `surfaceBright` are not tokens; they step from the plate
 * colour toward the text colour by 5 % / 9 % / 3 %. `surfaceTint` is violet so tonal elevation
 * lifts a surface toward violet instead of tinting it amber.
 */
@Composable
fun MxTTheme(darkTheme: Boolean = true, content: @Composable () -> Unit) {
    val tq = if (darkTheme) TqDarkColors else TqLightColors
    val typography = remember { tqTypography() }
    val scheme = remember(darkTheme) { tq.toMaterialColorScheme() }
    val materialTypography = remember { typography.toMaterialTypography() }
    CompositionLocalProvider(
        LocalTqColors provides tq,
        LocalTqTypography provides typography,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = materialTypography,
            shapes = TqMaterialShapes,
        ) {
            // design-system.md: 44 dp minimum touch target (Material's default is 48). Existing
            // screens stack many buttons between fixed cards; the 4 dp each is what keeps the
            // KFZW table's data rows on screen at 1100 x 800.
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 44.dp, content = content)
        }
    }
}

/**
 * Material `Shapes`: cards, dialogs and banners (`medium`/`large`/`extraLarge`) take the plate
 * chamfer, chips and `small` surfaces a smaller one, fields and menus (`extraSmall`) a pill-like
 * radius. Material's buttons use its own full-radius shape, so they stay pills.
 */
internal val TqMaterialShapes = Shapes(
    extraSmall = RoundedCornerShape(24.dp),
    small = ChamferShape(8.dp),
    medium = ChamferShape(14.dp),
    large = ChamferShape(14.dp),
    extraLarge = ChamferShape(14.dp),
)

internal fun TqColors.toMaterialColorScheme(): ColorScheme {
    val onFilled = if (isDark) onAccent else Color.White
    val plateHigh = lerp(if (isDark) plate1 else plate2, text, if (isDark) 0.05f else 0.04f)
    val plateHighest = lerp(if (isDark) plate1 else plate2, text, if (isDark) 0.09f else 0.07f)
    val bright = lerp(plate1, text, 0.03f)
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = if (isDark) amber else warn,
        onPrimary = if (isDark) onAccent else Color.White,
        primaryContainer = amber,
        onPrimaryContainer = onAccent,
        secondary = violet,
        onSecondary = onAccent,
        secondaryContainer = violetFill,
        onSecondaryContainer = text,
        tertiary = ok,
        onTertiary = onFilled,
        tertiaryContainer = okFill,
        onTertiaryContainer = ok,
        error = coral,
        onError = onFilled,
        errorContainer = badFill,
        onErrorContainer = bad,
        background = bg,
        onBackground = text,
        surface = bg,
        onSurface = text,
        surfaceVariant = plate2,
        onSurfaceVariant = text2,
        surfaceDim = bg,
        surfaceBright = bright,
        surfaceContainerLowest = plate2,
        surfaceContainerLow = plate1,
        surfaceContainer = plate1,
        surfaceContainerHigh = plateHigh,
        surfaceContainerHighest = plateHighest,
        surfaceTint = violet,
        outline = text3,
        outlineVariant = line,
        inverseSurface = text,
        inverseOnSurface = bg,
        inversePrimary = amber,
        scrim = Color.Black,
    )
}

internal fun TqTypography.toMaterialTypography(): Typography = Typography(
    displayLarge = displaySmall.copy(fontSize = 48.sp, lineHeight = 52.sp),
    displayMedium = displaySmall.copy(fontSize = 40.sp, lineHeight = 44.sp),
    displaySmall = displaySmall,
    headlineLarge = headlineLarge,
    headlineMedium = headlineLarge.copy(fontSize = 24.sp, lineHeight = 27.sp),
    headlineSmall = headlineLarge.copy(fontSize = 20.sp, lineHeight = 24.sp),
    titleLarge = titleLarge,
    titleMedium = titleMedium,
    titleSmall = bodyMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
    bodyLarge = bodyLarge,
    bodyMedium = bodyMedium,
    bodySmall = bodySmall,
    labelLarge = labelLarge,
    labelMedium = labelMedium,
    labelSmall = labelSmall,
)
