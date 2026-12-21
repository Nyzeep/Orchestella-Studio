package io.github.nyzeep.orchestella.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Wave 5（UI-15）的机械验收：把六项「扫描零命中」固化成测试，防止后续波次
 * 把平台弹窗、直角、原生滑块悄悄带回来。
 *
 * 为什么用源码扫描而不是 UI 测试：这些约束是「全仓不存在」的否定命题，
 * 没有页面可以渲染出「不存在」。源码扫描是唯一能覆盖全仓的形态。
 */
class ConsistencySweepTest {

    private fun sourceRoot(): File {
        val direct = File("src/main")
        return if (direct.exists()) direct else File("app/src/main")
    }

    private fun files(relative: String, suffix: String): List<File> {
        val root = File(sourceRoot(), relative)
        assertTrue("missing source dir: ${root.absolutePath}", root.isDirectory)
        return root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(suffix) }
            .toList()
    }

    private fun offenders(files: List<File>, predicate: (String) -> Boolean): List<String> =
        files.flatMap { file ->
            file.readLines().withIndex()
                .filter { (_, line) -> predicate(line) }
                .map { (index, line) -> "${file.name}:${index + 1}: ${line.trim()}" }
        }

    @Test
    fun noBareMaterial3Buttons() {
        val material3Button = Regex(
            """\bandroidx\.compose\.material3\.(?:Button|OutlinedButton|TextButton|FilledTonalButton)\b""",
        )
        val wildcardImport = Regex("""^\s*import\s+androidx\.compose\.material3\.\*""")
        val kotlinSources = files("java", ".kt")
        val hits = offenders(kotlinSources) { material3Button.containsMatchIn(it) } +
            offenders(files("java/io/github/nyzeep/orchestella/ui/screens", ".kt")) {
                wildcardImport.containsMatchIn(it)
            }
        assertTrue("Use Oe3Button or OeDialogAction for page actions: $hits", hits.isEmpty())
    }

    @Test
    fun xmlButtonsUseOeGeometry() {
        val res = File(sourceRoot(), "res")
        val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        val widgets = setOf("Button", "AppCompatButton", "MaterialButton", "ToggleButton", "ImageButton")
        val android = "http://schemas.android.com/apk/res/android"
        val geometryOverrides = setOf("cornerRadius", "shapeAppearance", "shapeAppearanceOverlay")
        val layouts = res.listFiles().orEmpty().filter { it.name == "layout" || it.name.startsWith("layout-") }
        val hits = layouts.flatMap { directory ->
            directory.listFiles().orEmpty().filter { it.isFile && it.extension == "xml" }.flatMap { file ->
                val nodes = parser.parse(file).getElementsByTagName("*")
                buildList {
                    for (index in 0 until nodes.length) {
                        val element = nodes.item(index) as Element
                        val widget = if (element.tagName == "view") element.getAttribute("class") else element.tagName
                        if (widget == "com.google.android.material.button.MaterialButtonToggleGroup") {
                            add("${file.relativeTo(res)}: MaterialButtonToggleGroup flattens the inner corners")
                        }
                        if (widget.substringAfterLast('.') !in widgets) continue

                        val id = element.getAttributeNS(android, "id").ifEmpty { widget }
                        val location = "${file.relativeTo(res)} $id"
                        val height = element.getAttributeNS(android, "layout_height")
                        val style = element.getAttribute("style")
                        if (height != "@dimen/oe_btn_h_secondary") add("$location: layout_height=$height")
                        if (!style.startsWith("@style/Widget.Orchestella.Button.")) add("$location: style=$style")
                        val attrs = element.attributes
                        for (attr in 0 until attrs.length) {
                            val name = attrs.item(attr).localName
                            if (name in geometryOverrides) add("$location: button shape override $name")
                        }
                    }
                }
            }
        }
        assertTrue("XML buttons must use the shared 48dp target and OE button shape: $hits", hits.isEmpty())
    }

    @Test
    fun noPlatformSmallButtonStyle() {
        val hits = offenders(files("java", ".java") + files("java", ".kt")) { "buttonStyleSmall" in it }
        assertTrue("Use OeLegacyViewStyle for programmatic buttons: $hits", hits.isEmpty())
    }

    @Test
    fun noZeroCornerRadiusInLayouts() {
        val layouts = files("res", ".xml").filter {
            it.parentFile.name == "layout" || it.parentFile.name.startsWith("layout-")
        }
        val hits = offenders(layouts) {
            it.contains("cornerRadius=\"0dp\"") || it.contains("cardCornerRadius=\"0dp\"")
        }
        assertTrue("0dp corners must be gone (hairline dividers excepted): $hits", hits.isEmpty())
    }

    @Test
    fun noPlatformDialogApisOutsideExemptActivities() {
        val exempt = setOf("DesktopActivity.java")
        val hits = (files("java", ".kt") + files("java", ".java"))
            .filter { it.name !in exempt }
            .flatMap { file ->
                file.readLines().withIndex()
                    .filter { (_, line) ->
                        line.contains("AlertDialog.Builder") ||
                            line.contains("MaterialAlertDialogBuilder") ||
                            line.contains("BottomSheetDialog")
                    }
                    .map { (index, line) -> "${file.name}:${index + 1}: ${line.trim()}" }
            }
        assertTrue("platform dialog APIs must be gone outside the desktop surface: $hits", hits.isEmpty())
    }

    @Test
    fun noPlatformSliderWidgets() {
        val hits = offenders(files("java", ".kt") + files("java", ".java")) { line ->
            line.trimStart().startsWith("import android.widget.SeekBar") ||
                line.trimStart().startsWith("import com.google.android.material.slider.Slider")
        }
        assertTrue("SeekBar / Material Slider must not be used: $hits", hits.isEmpty())
    }

    @Test
    fun noShadowOrBorderInsideUiPackage() {
        val hits = offenders(files("java/io/github/nyzeep/orchestella/ui", ".kt")) {
            it.contains(".shadow(") || it.contains(".border(") || it.contains("BorderStroke")
        }
        assertTrue("shadow/border are only allowed on dock, overlays and error states: $hits", hits.isEmpty())
    }

    @Test
    fun retiredWorkstationPagesAndLayoutsCannotBeReactivated() {
        val main = sourceRoot()
        listOf(
            File(main, "java/io/github/nyzeep/orchestella/SettingsActivity.kt"),
            File(main, "res/layout/activity_settings.xml"),
        ).forEach { file ->
            assertFalse("UI-15 deleted ${file.relativeTo(main)}", file.exists())
        }
        val manifest = File(main, "AndroidManifest.xml").readText()
        for (name in listOf("Settings", "SettingsSub", "CompatExplanation", "GuestFeatures",
                "LogViewer", "InstanceDetail", "About", "ConnectionPages")) {
            val activity = name + "Activity"
            assertFalse("retired route $activity", manifest.contains(".$activity"))
            for (suffix in listOf(".kt", ".java")) {
                assertFalse(File(main, "java/io/github/nyzeep/orchestella/$activity$suffix").exists())
            }
        }
        assertTrue(manifest.contains(".flutterbridge.OrchestellaFlutterActivity"))
        assertTrue(manifest.contains(".flutterbridge.NativeInstallActivity"))
        assertFalse(File(main, "res/layout/activity_main.xml").exists())
    }

    @Test
    fun noGlasmioResidueInSources() {
        // W2-05 净室红线：Glasmio（Apache-2.0）只允许「公式/模式净室重写」——
        // app 源码不得出现其包引用（io.github.neoruaa.glasmio），也不得出现
        // glasmio_ 前缀标识（照搬其命名同样违规）；借鉴声明只允许以
        // 「Glasmio」字样出现在 KDoc 与 assets/third-party-notices.txt（本扫描
        // 只盯包引用与前缀标识，不盯文档提及）。
        val codeHits = offenders(files("java", ".kt") + files("java", ".java")) { line ->
            line.contains("io.github.neoruaa.glasmio") || line.contains("glasmio_")
        }
        assertTrue(
            "Glasmio 包引用与 glasmio_ 前缀标识必须为零（净室重写）: $codeHits",
            codeHits.isEmpty(),
        )
        // res/assets 目录树：不得出现 glasmio_ 前缀文件名（资源/资产同样不得回流）。
        val main = sourceRoot()
        val assetHits = listOf("res", "assets").flatMap { relative ->
            val root = File(main, relative)
            assertTrue("missing resource dir: ${root.absolutePath}", root.isDirectory)
            root.walkTopDown()
                .filter { it.isFile && it.name.startsWith("glasmio_") }
                .map { "$relative/${it.relativeTo(root)}" }
                .toList()
        }
        assertTrue(
            "res/assets 不得出现 glasmio_ 前缀文件名: $assetHits",
            assetHits.isEmpty(),
        )
    }

    @Test
    fun legacyLayoutTokensAreTrimmed() {
        val tokens = File(sourceRoot(), "res/values/oe_design_tokens.xml").readText()
        assertFalse("oe_space_xxxl had zero consumers", tokens.contains("<dimen name=\"oe_space_xxxl\""))
        assertTrue("card radius token must exist for View layouts", tokens.contains("<dimen name=\"oe_corner_card\""))
    }
}
