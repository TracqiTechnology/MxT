package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import ui.theme.TqTheme

private const val GlowWidthPx = 900f
private const val GlowHeightPx = 520f
private const val GlowFalloff = 0.62f
private const val GridPx = 32f

/**
 * Screen ground (design-system.md, "Shapes, spacing, effects"): tq-bg, a violet radial glow
 * (900 x 520 px ellipse at the top-right, tq-glow fading to transparent at 62 %), and a 32 px
 * engineering grid of 1 px tq-grid lines.
 */
@Composable
fun ScreenGround(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val colors = TqTheme.colors
    Box(
        modifier = modifier
            .background(colors.bg)
            .clipToBounds()
            .drawBehind {
                val corner = Offset(size.width, 0f)
                val reach = GlowWidthPx * GlowFalloff
                scale(scaleX = 1f, scaleY = GlowHeightPx / GlowWidthPx, pivot = corner) {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(colors.glow, Color.Transparent),
                            center = corner,
                            radius = reach,
                        ),
                        topLeft = Offset(size.width - reach, -reach),
                        size = Size(reach * 2, reach * 2),
                    )
                }
                val line = density
                var x = 0f
                while (x < size.width) {
                    drawRect(colors.grid, topLeft = Offset(x, 0f), size = Size(line, size.height))
                    x += GridPx * density
                }
                var y = 0f
                while (y < size.height) {
                    drawRect(colors.grid, topLeft = Offset(0f, y), size = Size(size.width, line))
                    y += GridPx * density
                }
            },
        content = {
            CompositionLocalProvider(LocalContentColor provides colors.text) { content() }
        },
    )
}

