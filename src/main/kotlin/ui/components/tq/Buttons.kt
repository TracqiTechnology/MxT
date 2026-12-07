package ui.components.tq

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

private val Normal = 48.dp
private val Small = 38.dp

/**
 * Primary button (design-system.md, "Buttons"): amber pill, tq-on-accent text in label-large
 * (mono 12.5 px 700, 1.4 px tracking, uppercase), height 48 (small 38), horizontal padding 22
 * (small 16), and in the dark theme a glow `0 0 46px rgba(249,185,37,.32)`.
 * Built on Material `Button`, so the node is a `Role.Button` that carries [text] as its label
 * and honours [enabled].
 */
@Composable
fun TqPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    small: Boolean = false,
    leadingIcon: ImageVector? = null,
) {
    val colors = TqTheme.colors
    val glow = if (colors.isDark && enabled) Modifier.pillGlow(colors.amber.copy(alpha = 0.32f), 46.dp) else Modifier
    Button(
        onClick = onClick,
        modifier = modifier.then(glow).height(if (small) Small else Normal),
        enabled = enabled,
        shape = TqShapes.Pill,
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.amber,
            contentColor = colors.onAccent,
            disabledContainerColor = colors.amber.copy(alpha = 0.28f),
            disabledContentColor = colors.onAccent.copy(alpha = 0.55f),
        ),
        contentPadding = PaddingValues(horizontal = if (small) 16.dp else 22.dp),
    ) {
        ButtonContent(text, leadingIcon, if (enabled) colors.onAccent else colors.onAccent.copy(alpha = 0.55f))
    }
}

/**
 * Outline button (design-system.md, "Buttons"): transparent pill with a 1 px
 * rgba(255,255,255,.16) border (light: ink at 22 %), tq-text label; sizes as [TqPrimaryButton].
 */
@Composable
fun TqOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    small: Boolean = false,
    leadingIcon: ImageVector? = null,
) {
    val colors = TqTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(if (small) Small else Normal),
        enabled = enabled,
        shape = TqShapes.Pill,
        border = BorderStroke(1.dp, if (enabled) colors.outlineBorder else colors.outlineBorder.copy(alpha = 0.08f)),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = colors.text,
            disabledContentColor = colors.text3.copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = if (small) 16.dp else 22.dp),
    ) {
        ButtonContent(text, leadingIcon, if (enabled) colors.text else colors.text3.copy(alpha = 0.6f))
    }
}

@Composable
private fun ButtonContent(text: String, icon: ImageVector?, color: androidx.compose.ui.graphics.Color) {
    if (icon != null) {
        Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = color)
        Spacer(Modifier.width(8.dp))
    }
    UppercaseLabel(label = text, style = TqTheme.typography.labelLarge, color = color)
}

