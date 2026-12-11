package io.github.nyzeep.orchestella.ui.oe3.screenshot

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassMaterialGallery
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassTier
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// The preview gallery belongs to the debug source set.
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w520dp-h560dp-mdpi")
class Oe3GlassMaterialMatrixScreenshotTest {
    @get:Rule val compose = createComposeRule()
    @Test fun matte() = capture(GlassTier.L0)
    @Test fun blurred() = capture(GlassTier.L1)
    @Test fun refracted() = capture(GlassTier.L2)

    private fun capture(tier: GlassTier) {
        compose.setContent { Oe3GlassMaterialGallery(tier) }
        compose.onAllNodes(isSelected()).assertCountEquals(6)
        compose.onNodeWithTag("optics:board").captureRoboImage(
            "src/test/screenshots/oe3/materials/w05-02-matrix-${tier.name}.png")
    }
}
