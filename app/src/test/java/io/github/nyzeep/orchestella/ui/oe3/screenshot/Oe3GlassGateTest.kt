package io.github.nyzeep.orchestella.ui.oe3.screenshot

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Haze sampling stays inside the Android glass implementation. Cards and pages
 * cannot blur their own content or allocate a sampling surface per list item.
 */
class Oe3GlassGateTest {

    private val uiRoot = File("src/main/java/io/github/nyzeep/orchestella/ui")

    private fun sourceFiles(root: File): List<File> =
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun allUiFiles(): List<File> {
        assertTrue("missing Oe3 source root: ${uiRoot.absolutePath}", uiRoot.isDirectory)
        return sourceFiles(uiRoot)
    }

    @Test
    fun screensTreeDoesNotImportHaze() {
        val screens = File(uiRoot, "screens")
        assertTrue("missing screens root: ${screens.absolutePath}", screens.isDirectory)
        sourceFiles(screens).forEach { file ->
            assertFalse(
                "${file.path} is page content and must not import Haze",
                file.readText().contains("dev.chrisbanes.haze"),
            )
        }
    }

    @Test
    fun hazeImportsLiveOnlyInTheGlassImplementation() {
        val files = allUiFiles()
        assertTrue("expected Oe3 sources under ${uiRoot.absolutePath}", files.isNotEmpty())
        files.forEach { file ->
            val path = file.invariantSeparatorsPath
            val inGlassZone = "/ui/oe3/glass/" in path
            if (file.readText().contains("dev.chrisbanes.haze")) {
                assertTrue(
                    "$path imports Haze outside ui/oe3/glass/**",
                    inGlassZone,
                )
            }
        }
    }

    @Test
    fun cardsAndPagesNeverUseModifierBlur() {
        allUiFiles().forEach { file ->
            val text = file.readText()
            val isPage = "/ui/screens/" in file.invariantSeparatorsPath
            val isCard = file.name.contains("Card") || text.contains("fun Oe3Card(")
            if (isPage || isCard) {
                assertFalse(
                    "${file.path} must not self-blur; glass belongs to the floating chrome",
                    text.contains("Modifier.blur(") || text.contains(".blur("),
                )
            }
        }
    }

    @Test
    fun backdropBlurStaysASingleLayerOnTheOnePointOhApi() {
        val text = allUiFiles().joinToString("\n") { it.readText() }
        assertEquals(
            "exactly one Haze source marker may exist (the glass source helper)",
            1,
            COUNT.compile(text, ".haze("),
        )
        assertEquals(
            "exactly one hazeChild consumer may exist (Oe3GlassSurface)",
            1,
            COUNT.compile(text, "hazeChild("),
        )
        // This round standardizes on the 1.x `haze`/`hazeChild` pair (ticket
        // wording). `hazeSource`/`hazeEffect` are the renamed 2.x-style entry
        // points (already present as deprecated aliases late in 1.6.x); they
        // stay forbidden until the Haze upgrade ticket lands and rewires the
        // gate. Any nested source marker is a structural defect, not style.
        assertEquals(0, COUNT.compile(text, "hazeSource("))
        assertEquals(0, COUNT.compile(text, "hazeEffect("))
        assertEquals(0, COUNT.compile(text, "Modifier.blur("))
    }

    @Test
    fun onlyBoundedControlChromeCanComposeTheGlassSurface() {
        // Keep pages and scrolling content out of the sampling path.
        val allowed = setOf(
            "oe3/glass/Oe3GlassSurface.kt",
            "oe3/components/Oe3GlassTabs.kt",
        )
        allUiFiles()
            .filter { it.readText().contains("Oe3GlassSurface(") }
            .forEach { file ->
                val path = file.invariantSeparatorsPath
                val suffix = path.substringAfterLast("/ui/")
                assertTrue(
                    "$path composes Oe3GlassSurface; only $allowed may",
                    suffix in allowed,
                )
            }
    }

    @Test
    fun pageContentCannotOptIntoGlassActionMaterial() {
        val pages = sourceFiles(File(uiRoot, "screens"))
        assertTrue("expected Android screen sources", pages.isNotEmpty())
        for (page in pages) {
            val text = page.readText()
            assertFalse(
                "${page.name} must leave glass sampling to bounded controls",
                text.contains("Oe3MaterialRole.ControlChrome") || text.contains("Oe3MaterialRole.EmphasizedOverlay"),
            )
        }
    }

    private object COUNT {
        fun compile(text: String, needle: String): Int = text.split(needle).size - 1
    }
}
