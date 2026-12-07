package ui.components.tq

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import org.jetbrains.skia.Bitmap
import ui.theme.MxTTheme

/** A rendered frame whose pixels can be read back as 0xAARRGGBB. */
internal class Frame(private val bitmap: Bitmap) {
    fun argb(x: Int, y: Int): Int = bitmap.getColor(x, y)
    fun red(x: Int, y: Int) = (argb(x, y) shr 16) and 0xFF
    fun green(x: Int, y: Int) = (argb(x, y) shr 8) and 0xFF
    fun blue(x: Int, y: Int) = argb(x, y) and 0xFF
}

/** Renders [content] in [MxTTheme] (or bare when [themed] is false) at density 1 and returns the last frame. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun renderFrame(
    width: Int,
    height: Int,
    darkTheme: Boolean = true,
    themed: Boolean = true,
    content: @Composable () -> Unit,
): Frame {
    val scene = ImageComposeScene(width, height, density = Density(1f)) {
        if (themed) MxTTheme(darkTheme = darkTheme) { content() } else content()
    }
    try {
        repeat(5) { scene.render(it * 16_000_000L) }
        val image = scene.render(120_000_000L)
        return Frame(Bitmap.makeFromImage(image))
    } finally {
        scene.close()
    }
}
