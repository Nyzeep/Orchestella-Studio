package io.github.nyzeep.orchestella.ui.oe3.glass

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog

/** The gallery's host may not expose a HW window. Compile the actual lens and bind both uniform sets. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Oe3LiquidGlassProgramTest {
    @Test fun bothPalettesBindTheProductionProgramAndReuseTheSameSizedEffect() {
        for (dark in listOf(false, true)) {
            val lens = requireNotNull(Oe3LiquidGlass.create(CircleShape, LayoutDirection.Ltr, dark)) {
                ShadowLog.getLogsForTag("Oe3Glass").joinToString { it.msg + ": " + it.throwable?.message }
            }
            val density = Density(1f)
            assertNull(lens.effectFor(Size.Zero, density))
            val size = Size(82f, 40f)
            val effect = requireNotNull(lens.effectFor(size, density))
            assertSame(effect, lens.effectFor(size, density))
            assertNotNull(lens.effectFor(Size(88f, 40f), density))
        }
    }
}
