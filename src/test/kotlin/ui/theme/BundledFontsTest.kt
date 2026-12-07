package ui.theme

import java.awt.Font
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** design-system.md, "Fonts": Chakra Petch 600/700, Schibsted Grotesk 400-700, JetBrains Mono 500-700, all OFL. */
class BundledFontsTest {

    private fun resource(name: String) = javaClass.classLoader.getResourceAsStream(name)

    private val expected = mapOf(
        "fonts/ChakraPetch-SemiBold.ttf" to "Chakra Petch",
        "fonts/ChakraPetch-Bold.ttf" to "Chakra Petch",
        "fonts/SchibstedGrotesk-Regular.ttf" to "Schibsted Grotesk",
        "fonts/SchibstedGrotesk-Medium.ttf" to "Schibsted Grotesk",
        "fonts/SchibstedGrotesk-SemiBold.ttf" to "Schibsted Grotesk",
        "fonts/SchibstedGrotesk-Bold.ttf" to "Schibsted Grotesk",
        "fonts/JetBrainsMono-Medium.ttf" to "JetBrains Mono",
        "fonts/JetBrainsMono-SemiBold.ttf" to "JetBrains Mono",
        "fonts/JetBrainsMono-Bold.ttf" to "JetBrains Mono",
    )

    @Test
    fun `every bundled font file is a real TrueType font of its family`() {
        for ((path, family) in expected) {
            val stream = assertNotNull(resource(path), "$path is on the classpath")
            val font = stream.use { Font.createFont(Font.TRUETYPE_FONT, it) }
            assertTrue(
                font.family.startsWith(family) || font.fontName.startsWith(family),
                "$path should be $family, AWT reports family='${font.family}' name='${font.fontName}'",
            )
        }
    }

    @Test
    fun `each family ships its OFL text`() {
        for (file in listOf("OFL-ChakraPetch.txt", "OFL-SchibstedGrotesk.txt", "OFL-JetBrainsMono.txt")) {
            val text = assertNotNull(resource("fonts/$file"), "fonts/$file is bundled").use { String(it.readBytes()) }
            assertTrue("SIL OPEN FONT LICENSE" in text.uppercase(), "$file is the SIL Open Font License")
        }
    }

    @Test
    fun `Orbitron and the old regular mono are gone`() {
        assertNull(resource("fonts/Orbitron-Regular.ttf"))
        assertNull(resource("fonts/Orbitron-Bold.ttf"))
        assertNull(resource("fonts/JetBrainsMono-Regular.ttf"))
    }
}
