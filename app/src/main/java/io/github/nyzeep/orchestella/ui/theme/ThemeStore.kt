package io.github.nyzeep.orchestella.ui.theme

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import io.github.nyzeep.orchestella.ui.theme.OeTextScale
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode

/** One persistent appearance source, also usable with in-memory preferences in JVM tests. */
class ThemeStore(private val prefs: SharedPreferences, private val context: Context? = null) {
    /**
     * [FIXED] means "the theme decides, not the system". It is not a manual override:
     * a palette that only exists in one brightness owns the decision, and
     * [applyNightMode] honours it so resources inflate in that brightness too.
     * Since UI-14 the mascot ships as a paired family and no shipped preset is
     * fixed; the value remains only as a stored-preference compatibility path —
     * a stale `fixed` pin on a non-fixed theme locks to that theme's own
     * brightness, and on a migrated legacy id (see [themeId]) it decays to SYSTEM.
     */
    enum class Mode(val value: String, val displayName: String) {
        SYSTEM("system", "跟随系统"), LIGHT("light", "浅色"), DARK("dark", "深色"),
        FIXED("fixed", "固定（主题自带明暗）");

        /** Modes the user may choose directly; FIXED is selected by picking a fixed theme. */
        val isUserSelectable: Boolean get() = this != FIXED
    }

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        context.applicationContext
    ) {
        ThemeApplier.install(context)
    }

    /**
     * Missing/obsolete ids resolve through the catalog, without overwriting saved
     * preferences. Ids renamed between releases (UI-14: `mascot-lavender` →
     * `mascot-light`) map forward on this read path, so an upgrading user keeps
     * their theme instead of losing it to the unknown-id fallback.
     */
    fun themeId(): String {
        val stored = prefs.getString(KEY_THEME_ID, null) ?: return ThemeCatalog.resolve(null).id
        if (stored.startsWith(CustomThemeSlot.ID_PREFIX)) return stored
        return ThemeCatalog.migratedId(stored) ?: ThemeCatalog.resolve(stored).id
    }

    /** Choosing a preset updates theme_id while preserving Mode.SYSTEM for paired families. */
    fun setThemeId(id: String) {
        // A legacy id is stored under its current name, never re-persisted as obsolete.
        val theme = ThemeCatalog.byId(ThemeCatalog.migratedId(id) ?: id)
        if (theme == null) {
            if (!id.startsWith(CustomThemeSlot.ID_PREFIX)) return
            val slot = resolveCustomSlot(id) ?: return
            prefs.edit().putString(KEY_THEME_ID, id)
                .putString(KEY_THEME_MODE, if (slot.isDark) Mode.DARK.value else Mode.LIGHT.value)
                .remove(KEY_CUSTOM_ACCENT).remove(KEY_CUSTOM_TEXT)
                .remove(KEY_TERMINAL_CUSTOM_FG).remove(KEY_TERMINAL_PROMPT_ACCENT).apply()
            return
        }
        prefs.edit().apply {
            putString(KEY_THEME_ID, theme.id)
            val storedMode = prefs.getString(KEY_THEME_MODE, null)
            when {
                theme.isFixed -> putString(KEY_THEME_MODE, Mode.FIXED.value)
                storedMode == Mode.FIXED.value -> remove(KEY_THEME_MODE)
                mode() != Mode.SYSTEM && mode() != Mode.FIXED ->
                    putString(KEY_THEME_MODE, modeForTheme(theme).value)
            }
            remove(KEY_CUSTOM_ACCENT)
            remove(KEY_CUSTOM_TEXT)
            remove(KEY_TERMINAL_CUSTOM_FG)
            remove(KEY_TERMINAL_PROMPT_ACCENT)
        }.apply()
    }

    /** A fixed palette pins its own brightness; every other preset pins the mode that matches its look. */
    private fun modeForTheme(theme: AppTheme): Mode = when {
        theme.isFixed -> Mode.FIXED
        theme.isDark -> Mode.DARK
        else -> Mode.LIGHT
    }

    /**
     * Existing preferences retain their follow-system behavior until the user makes a
     * selection. A fresh install boots into the mascot light palette, which pairs with
     * the mode like every other family, so it defaults to [Mode.SYSTEM].
     *
     * UI-14 migration: the pre-UI-14 mascot stored [Mode.FIXED] because the old
     * single-form palette owned its brightness. `FIXED` was never user-selectable,
     * so that pin reflects the old theme's shape, not a user choice — when it
     * surfaces on a migrated legacy id it decays to [Mode.SYSTEM] on the read
     * path (no preference rewrite), letting the paired family follow the mode.
     */
    fun mode(): Mode {
        val stored = Mode.entries.firstOrNull { it.value == prefs.getString(KEY_THEME_MODE, null) }
        if (stored == Mode.FIXED && ThemeCatalog.migratedId(prefs.getString(KEY_THEME_ID, null)) != null) {
            return Mode.SYSTEM
        }
        return stored ?: if (ThemeCatalog.resolve(themeId()).isFixed) Mode.FIXED else Mode.SYSTEM
    }

    fun setMode(mode: Mode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.value).apply()
    }

    /** Creation-time only (ThemeApplier.prepare); live changes repaint without recreating Activities. */
    fun applyNightMode(activity: AppCompatActivity) {
        activity.delegate.localNightMode = when (mode()) {
            Mode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            Mode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            Mode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            // FIXED: inflate resources in the theme's own brightness so the first
            // frame already matches, instead of flashing the system's choice.
            Mode.FIXED ->
                if (ThemeCatalog.resolve(themeId()).isDark) AppCompatDelegate.MODE_NIGHT_YES
                else AppCompatDelegate.MODE_NIGHT_NO
        }
    }

    // --- Custom theme slots: three editable palettes in flat JVM-testable keys ---

    fun customSlots(): List<CustomThemeSlot?> = (0 until CustomThemeSlot.SLOT_COUNT).map { customSlot(it) }

    /** A slot is null when unset or when its palette keys are incomplete (corrupt data falls back). */
    fun customSlot(index: Int): CustomThemeSlot? {
        require(index in 0 until CustomThemeSlot.SLOT_COUNT) { "Custom slot index out of range: $index" }
        val n = index + 1
        val name = prefs.getString(slotKey(n, "name"), null) ?: return null
        val dark = if (prefs.contains(slotKey(n, "dark"))) prefs.getBoolean(slotKey(n, "dark"), true) else return null
        fun color(field: String): Int? =
            if (prefs.contains(slotKey(n, field))) prefs.getInt(slotKey(n, field), 0) else null
        return CustomThemeSlot(
            name = name,
            isDark = dark,
            background = color("bg") ?: return null,
            surface = color("surface") ?: return null,
            primary = color("primary") ?: return null,
            accent = color("accent") ?: return null,
            text = color("text") ?: return null,
            textDim = color("text_dim") ?: return null,
            terminalBackground = color("term_bg") ?: return null,
            terminalForeground = color("term_fg") ?: return null,
        )
    }

    /** null resets the slot; writing one never touches the active theme id or other slots. */
    fun setCustomSlot(index: Int, slot: CustomThemeSlot?) {
        require(index in 0 until CustomThemeSlot.SLOT_COUNT) { "Custom slot index out of range: $index" }
        val n = index + 1
        prefs.edit().apply {
            SLOT_FIELDS.forEach { remove(slotKey(n, it)) }
            if (slot != null) {
                putString(slotKey(n, "name"), slot.name)
                putBoolean(slotKey(n, "dark"), slot.isDark)
                putInt(slotKey(n, "bg"), slot.background or 0xFF000000.toInt())
                putInt(slotKey(n, "surface"), slot.surface or 0xFF000000.toInt())
                putInt(slotKey(n, "primary"), slot.primary or 0xFF000000.toInt())
                putInt(slotKey(n, "accent"), slot.accent or 0xFF000000.toInt())
                putInt(slotKey(n, "text"), slot.text or 0xFF000000.toInt())
                putInt(slotKey(n, "text_dim"), slot.textDim or 0xFF000000.toInt())
                putInt(slotKey(n, "term_bg"), slot.terminalBackground or 0xFF000000.toInt())
                putInt(slotKey(n, "term_fg"), slot.terminalForeground or 0xFF000000.toInt())
            }
        }.apply()
    }

    /** "custom:1".."custom:3" resolve to their saved slot; anything else is null. */
    fun resolveCustomSlot(id: String): CustomThemeSlot? {
        if (!id.startsWith(CustomThemeSlot.ID_PREFIX)) return null
        val index = id.substringAfter(CustomThemeSlot.ID_PREFIX).toIntOrNull() ?: return null
        if (index !in 1..CustomThemeSlot.SLOT_COUNT) return null
        return customSlot(index - 1)
    }

    fun customAccent(): Int? =
        if (prefs.contains(KEY_CUSTOM_ACCENT)) prefs.getInt(KEY_CUSTOM_ACCENT, 0) else null

    fun setCustomAccent(argb: Int?) {
        prefs.edit().apply {
            if (argb == null) remove(KEY_CUSTOM_ACCENT) else putInt(KEY_CUSTOM_ACCENT, argb or 0xFF000000.toInt())
        }.apply()
    }

    /** Null follows the active theme accent. An override survives preset changes. */
    fun telemetryGlow(): Int? =
        if (prefs.contains(KEY_TELEMETRY_GLOW)) prefs.getInt(KEY_TELEMETRY_GLOW, 0) else null

    fun setTelemetryGlow(argb: Int?) {
        prefs.edit().apply {
            if (argb == null) remove(KEY_TELEMETRY_GLOW) else putInt(KEY_TELEMETRY_GLOW, argb or 0xFF000000.toInt())
        }.apply()
    }

    fun customText(): Int? =
        if (prefs.contains(KEY_CUSTOM_TEXT)) prefs.getInt(KEY_CUSTOM_TEXT, 0) else null

    fun setCustomText(argb: Int?) {
        prefs.edit().apply {
            if (argb == null) remove(KEY_CUSTOM_TEXT) else putInt(KEY_CUSTOM_TEXT, argb or 0xFF000000.toInt())
        }.apply()
    }

    /** Terminal-only default foreground/command text override. Never alters app UI text. */
    fun terminalCustomForeground(): Int? =
        if (prefs.contains(KEY_TERMINAL_CUSTOM_FG)) prefs.getInt(KEY_TERMINAL_CUSTOM_FG, 0) else null

    fun setTerminalCustomForeground(argb: Int?) {
        prefs.edit().apply {
            if (argb == null) remove(KEY_TERMINAL_CUSTOM_FG)
            else putInt(KEY_TERMINAL_CUSTOM_FG, argb or 0xFF000000.toInt())
        }.apply()
    }

    /** Terminal-only prompt symbol (# / $) & command-rail highlight override. Never alters app UI. */
    fun terminalPromptAccent(): Int? =
        if (prefs.contains(KEY_TERMINAL_PROMPT_ACCENT)) prefs.getInt(KEY_TERMINAL_PROMPT_ACCENT, 0) else null

    fun setTerminalPromptAccent(argb: Int?) {
        prefs.edit().apply {
            if (argb == null) remove(KEY_TERMINAL_PROMPT_ACCENT)
            else putInt(KEY_TERMINAL_PROMPT_ACCENT, argb or 0xFF000000.toInt())
        }.apply()
    }

    /** Only a user-picked local content URI is accepted; no path or remote URL is opened. */
    fun backgroundUri(): String? = prefs.getString(KEY_BACKGROUND_URI, null)

    fun setBackgroundUri(uri: String?) {
        require(uri == null || uri.startsWith("content://")) { "Background must be a picked content URI" }
        prefs.edit().apply {
            if (uri == null) remove(KEY_BACKGROUND_URI) else putString(KEY_BACKGROUND_URI, uri)
        }.apply()
    }

    // --- Terminal-only background image (independent from the global wallpaper) ---

    fun terminalBackgroundUri(): String? = prefs.getString(KEY_TERMINAL_BACKGROUND_URI, null)

    /** Keep explicit terminal wallpaper precedence, even when access was revoked. */
    fun resolvedTerminalWallpaperUri(): String? =
        (terminalBackgroundUri() ?: backgroundUri())?.takeIf { it.startsWith("content://") }

    fun setTerminalBackgroundUri(uri: String?) {
        require(uri == null || uri.startsWith("content://")) { "Terminal background must be a picked content URI" }
        prefs.edit().apply {
            if (uri == null) remove(KEY_TERMINAL_BACKGROUND_URI) else putString(KEY_TERMINAL_BACKGROUND_URI, uri)
        }.apply()
    }

    /** 0 = image fully visible, 255 = fully covered by the theme's terminal background. */
    fun terminalScrimAlpha(): Int =
        prefs.getInt(KEY_TERMINAL_SCRIM_ALPHA, DEFAULT_TERMINAL_SCRIM_ALPHA).coerceIn(0, 255)

    fun setTerminalScrimAlpha(alpha: Int) {
        prefs.edit().putInt(KEY_TERMINAL_SCRIM_ALPHA, alpha.coerceIn(0, 255)).apply()
    }

    /** Scrim color for the terminal background image: theme terminal background at the chosen alpha. */
    fun terminalScrimArgb(theme: AppTheme): Int =
        ThemeColors.terminalScrimArgb(theme.terminalBackground, terminalScrimAlpha())

    // --- UI surface opacity token (cards and terminal chrome, 70..100 percent) ---

    fun uiSurfaceOpacityPercent(): Int =
        prefs.getInt(KEY_UI_SURFACE_OPACITY, SurfaceOpacity.DEFAULT_PERCENT)
            .coerceIn(SurfaceOpacity.MIN_PERCENT, SurfaceOpacity.MAX_PERCENT)

    fun setUiSurfaceOpacityPercent(percent: Int) {
        prefs.edit().putInt(KEY_UI_SURFACE_OPACITY, SurfaceOpacity.clampPercent(percent)).apply()
    }

    /** Alias for consumers that only read the percent (composition happens at the call site). */
    fun surfaceOpacityPercent(): Int = uiSurfaceOpacityPercent()

    // --- Global button corner radius token ---

    /** Legacy XML button fallback only. Never serialize this fallback as an explicit choice. */
    fun cornerRadiusDp(): Int = prefs.getInt(KEY_CORNER_RADIUS_DP, DEFAULT_CORNER_RADIUS_DP)
        .coerceIn(0, MAX_CORNER_RADIUS_DP)

    /** Null only on the shipped default; a deliberately selected 16dp is still a preference. */
    fun explicitCornerRadiusDp(): Int? =
        if (prefs.contains(KEY_CORNER_RADIUS_DP)) cornerRadiusDp() else null

    fun setCornerRadiusDp(dp: Int) {
        prefs.edit().putInt(KEY_CORNER_RADIUS_DP, dp.coerceIn(0, MAX_CORNER_RADIUS_DP)).apply()
    }

    /** Don't turn a user's 16dp choice into an unset preference on native pages. */
    fun cornerRadiusDpOrNull(): Int? = explicitCornerRadiusDp()

    fun surfaceCornerRadiusDp(): Int = explicitCornerRadiusDp() ?: DEFAULT_SURFACE_RADIUS_DP

    fun clearCornerRadius() {
        prefs.edit().remove(KEY_CORNER_RADIUS_DP).apply()
    }

    // --- Theme Studio presentation options (ticket 13: pure black / glass / bottom bar / app font) ---

    /**
     * Dark-only OLED override; [uiPureBlack] reports what the user picked and
     * the reader (ThemeStudioController.read) still gates it on palette
     * brightness, so a light theme never renders pure black.
     */
    fun uiPureBlack(): Boolean = prefs.getBoolean(KEY_UI_PURE_BLACK, false)

    fun setUiPureBlack(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_UI_PURE_BLACK, enabled).apply()
    }

    /** "none"|"standard"|"ultra"; a corrupt or unknown value falls back to "none". */
    fun uiGlassLevel(): String {
        val stored = prefs.getString(KEY_UI_GLASS_LEVEL, null) ?: return DEFAULT_UI_GLASS_LEVEL
        return if (stored in UI_GLASS_LEVELS) stored else DEFAULT_UI_GLASS_LEVEL
    }

    fun setUiGlassLevel(level: String) {
        prefs.edit()
            .putString(KEY_UI_GLASS_LEVEL, if (level in UI_GLASS_LEVELS) level else DEFAULT_UI_GLASS_LEVEL)
            .apply()
    }

    /**
     * UI-06：旧档位键的显式选择探测——返回归一化值，用户从未写过该键（或值
     * 损坏）时返回 `null`。与 [uiGlassLevel] 的区别在于：`null` =「从未表达过
     * 意见」（玻璃模式按 auto 解析为默认玻璃），而旧键显式 `"none"` =「用户
     * 明确关闭」（自动模式也必须尊重）。
     */
    fun uiGlassLevelKeyOrNull(): String? =
        prefs.getString(KEY_UI_GLASS_LEVEL, null)?.takeIf { it in UI_GLASS_LEVELS }

    /**
     * UI-06：「关闭(off)/自动(auto)/始终(always)」三档玻璃模式，默认 auto。
     * auto = 按设备能力解析渲染档位（31+ 真模糊，<31 假玻璃配方）并尊重旧键
     * 的显式关闭；always = 上最强玻璃并绕过性能门的设备降档缓存。
     */
    fun uiGlassMode(): String {
        val stored = prefs.getString(KEY_UI_GLASS_MODE, null) ?: return DEFAULT_UI_GLASS_MODE
        return if (stored in UI_GLASS_MODES) stored else DEFAULT_UI_GLASS_MODE
    }

    fun setUiGlassMode(mode: String) {
        prefs.edit()
            .putString(KEY_UI_GLASS_MODE, if (mode in UI_GLASS_MODES) mode else DEFAULT_UI_GLASS_MODE)
            .apply()
    }

    /**
     * UI-06：性能门的设备级降档缓存（unlimited/l0）。首 60 帧采样超预算时由
     * Activity 持久化为 l0，之后每次启动直接从降档起步，不再反复踩模糊。
     * 这是设备本地缓存，不是用户设置；损坏值回落 unlimited。
     */
    fun uiGlassDeviceCap(): String {
        val stored = prefs.getString(KEY_UI_GLASS_DEVICE_CAP, null) ?: return DEFAULT_UI_GLASS_DEVICE_CAP
        return if (stored in UI_GLASS_DEVICE_CAPS) stored else DEFAULT_UI_GLASS_DEVICE_CAP
    }

    fun setUiGlassDeviceCap(cap: String) {
        prefs.edit()
            .putString(
                KEY_UI_GLASS_DEVICE_CAP,
                if (cap in UI_GLASS_DEVICE_CAPS) cap else DEFAULT_UI_GLASS_DEVICE_CAP,
            )
            .apply()
    }

    /** "floating"|"fixed"; a corrupt or unknown value falls back to "floating". */
    fun uiNavStyle(): String {
        val stored = prefs.getString(KEY_UI_NAV_STYLE, null) ?: return DEFAULT_UI_NAV_STYLE
        return if (stored in UI_NAV_STYLES) stored else DEFAULT_UI_NAV_STYLE
    }

    fun setUiNavStyle(style: String) {
        prefs.edit()
            .putString(KEY_UI_NAV_STYLE, if (style in UI_NAV_STYLES) style else DEFAULT_UI_NAV_STYLE)
            .apply()
    }

    /**
     * "system"|"mono" only, and "imported" is deliberately not accepted: font
     * import does not exist yet, so persisting a chosen font file (or any
     * unloadable URI) would restore a font the app cannot load. Corrupt or
     * unknown values fall back to "system" — 暂不支持导入字体.
     */
    fun uiFontChoice(): String {
        val stored = prefs.getString(KEY_UI_FONT_CHOICE, null) ?: return DEFAULT_UI_FONT_CHOICE
        return if (stored in UI_FONT_CHOICES) stored else DEFAULT_UI_FONT_CHOICE
    }

    fun setUiFontChoice(choice: String) {
        prefs.edit()
            .putString(KEY_UI_FONT_CHOICE, if (choice in UI_FONT_CHOICES) choice else DEFAULT_UI_FONT_CHOICE)
            .apply()
    }

    // --- In-app text scale (ticket 05: 85–130% on top of the system font scale) ---

    /**
     * Follow-system is the default and deliberately stores nothing on a fresh
     * install: the platform's own font scale is authoritative until the user
     * opts into an app-level override.
     */
    fun textScaleMode(): OeTextScaleMode = when (prefs.getString(KEY_TEXT_SCALE_MODE, null)) {
        TEXT_SCALE_MODE_CUSTOM -> OeTextScaleMode.Custom
        else -> OeTextScaleMode.FollowSystem
    }

    fun setTextScaleMode(mode: OeTextScaleMode) {
        prefs.edit().putString(KEY_TEXT_SCALE_MODE, modeValue(mode)).apply()
    }

    fun textScalePercent(): Int =
        OeTextScale.clampPercent(prefs.getInt(KEY_TEXT_SCALE_PERCENT, OeTextScale.DEFAULT_PERCENT))

    fun setTextScalePercent(percent: Int) {
        prefs.edit().putInt(KEY_TEXT_SCALE_PERCENT, OeTextScale.clampPercent(percent)).apply()
    }

    /**
     * One editor for the picker's two-field change: a crash or a concurrent
     * reader can never observe "Custom" paired with the previous percent.
     */
    fun setTextScale(mode: OeTextScaleMode, percent: Int) {
        prefs.edit()
            .putString(KEY_TEXT_SCALE_MODE, modeValue(mode))
            .putInt(KEY_TEXT_SCALE_PERCENT, OeTextScale.clampPercent(percent))
            .apply()
    }

    private fun modeValue(mode: OeTextScaleMode): String = when (mode) {
        OeTextScaleMode.FollowSystem -> TEXT_SCALE_MODE_FOLLOW_SYSTEM
        OeTextScaleMode.Custom -> TEXT_SCALE_MODE_CUSTOM
    }

    /** Multiplier for the Oe Compose layer; 1.0 while following the system. */
    fun textScaleFactor(): Float = OeTextScale.effectiveFactor(textScaleMode(), textScalePercent())

    fun terminalFontSizeSp(): Int =
        prefs.getInt(KEY_TERMINAL_FONT_SP, 14).coerceIn(MIN_TERMINAL_FONT_SP, MAX_TERMINAL_FONT_SP)

    fun setTerminalFontSizeSp(sp: Int) {
        prefs.edit().putInt(KEY_TERMINAL_FONT_SP, sp.coerceIn(MIN_TERMINAL_FONT_SP, MAX_TERMINAL_FONT_SP)).apply()
    }

    fun terminalLetterSpacingEm(): Float =
        ThemeColors.boundedSpacing(prefs.getFloat(KEY_TERMINAL_LETTER_SPACING, 0f), 0.20f)

    fun setTerminalLetterSpacingEm(em: Float) {
        prefs.edit().putFloat(KEY_TERMINAL_LETTER_SPACING, ThemeColors.boundedSpacing(em, 0.20f)).apply()
    }

    fun terminalLineSpacingPx(): Float =
        ThemeColors.boundedSpacing(prefs.getFloat(KEY_TERMINAL_LINE_SPACING, 0f), 8f)

    fun setTerminalLineSpacingPx(px: Float) {
        prefs.edit().putFloat(KEY_TERMINAL_LINE_SPACING, ThemeColors.boundedSpacing(px, 8f)).apply()
    }

    /** Keep a strong reference to the listener; register in onStart, remove in onStop. */
    fun addOnThemeChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun removeOnThemeChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @JvmOverloads
    fun resolve(callerContext: Context? = this.context): AppTheme {
        val systemDark = if (callerContext == null) {
            ThemeCatalog.resolve(themeId()).isDark
        } else {
            // Activity/dialog resources may retain a creation-time localNightMode override.
            val uiMode = callerContext.applicationContext.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
            uiMode == android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        return resolveForMode(systemDark)
    }

    /** Android-free mode seam shared by chrome, terminal rendering and preferences tests. */
    fun resolveForMode(systemDark: Boolean): AppTheme {
        val id = themeId()
        val base = if (id.startsWith(CustomThemeSlot.ID_PREFIX)) {
            resolveCustomSlot(id)?.toAppTheme(id) ?: catalogTheme(null, systemDark)
        } else {
            catalogTheme(id, systemDark)
        }
        return withOverrides(base)
    }

    private fun catalogTheme(id: String?, systemDark: Boolean): AppTheme {
        val stored = ThemeCatalog.resolve(id)
        // A single-form palette has nothing to switch to: honour it before the
        // mode is consulted, so a system dark change can never reach it.
        if (stored.isFixed) return stored
        val isDark = when (mode()) {
            Mode.SYSTEM -> systemDark
            Mode.LIGHT -> false
            Mode.DARK -> true
            // FIXED on a non-fixed theme (shell restored our prefs after the theme
            // changed elsewhere): lock to that theme's own brightness.
            Mode.FIXED -> stored.isDark
        }
        return ThemeCatalog.resolveForMode(id, isDark)
    }

    private fun withOverrides(base: AppTheme): AppTheme {
        val accent = customAccent()
        val text = customText()
        val terminalFg = terminalCustomForeground()
        val promptAccent = terminalPromptAccent()
        if (accent == null && text == null && terminalFg == null && promptAccent == null) return base
        val resolvedAnsi = if (promptAccent == null) {
            base.ansi
        } else {
            base.ansi.mapIndexed { idx, color ->
                when (idx) {
                    2, 5, 10, 13 -> promptAccent
                    else -> color
                }
            }
        }
        return base.copy(
            primary = accent ?: base.primary,
            accent = accent ?: base.accent,
            glow = accent ?: base.glow,
            text = text ?: base.text,
            terminalForeground = terminalFg ?: text ?: base.terminalForeground,
            ansi = resolvedAnsi,
        )
    }

    /** Returns false if the provider cannot retain access; do not report a saved wallpaper then. */
    fun persistBackgroundPermission(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (_: SecurityException) {
        false
    }

    companion object {
        const val PREFS_NAME = "orchestella_theme"
        const val KEY_THEME_ID = "theme_id"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_CUSTOM_ACCENT = "custom_accent"
        const val KEY_TELEMETRY_GLOW = "telemetry_glow"
        const val KEY_CUSTOM_TEXT = "custom_text"
        const val KEY_TERMINAL_CUSTOM_FG = "terminal_custom_fg"
        const val KEY_TERMINAL_PROMPT_ACCENT = "terminal_prompt_accent"
        const val KEY_BACKGROUND_URI = "background_uri"
        const val KEY_TERMINAL_FONT_SP = "terminal_font_sp"
        const val KEY_TERMINAL_LETTER_SPACING = "terminal_letter_spacing"
        const val KEY_TERMINAL_LINE_SPACING = "terminal_line_spacing"
        const val KEY_CUSTOM_SLOT_PREFIX = "custom_slot_"
        const val KEY_CORNER_RADIUS_DP = "corner_radius_dp"
        const val KEY_TERMINAL_BACKGROUND_URI = "terminal_background_uri"
        const val KEY_TERMINAL_SCRIM_ALPHA = "terminal_scrim_alpha"
        const val DEFAULT_TERMINAL_SCRIM_ALPHA = 0xB0
        const val KEY_UI_SURFACE_OPACITY = "ui_surface_opacity_pct"
        const val KEY_TEXT_SCALE_MODE = "text_scale_mode"
        const val KEY_TEXT_SCALE_PERCENT = "text_scale_percent"
        /** Theme Studio presentation options (ticket 13). */
        const val KEY_UI_PURE_BLACK = "ui_pure_black"
        const val KEY_UI_GLASS_LEVEL = "ui_glass_level"
        const val KEY_UI_NAV_STYLE = "ui_nav_style"
        const val KEY_UI_FONT_CHOICE = "ui_font_choice"
        const val MAX_CORNER_RADIUS_DP = 24
        /** Native Oe3Shapes.xl and the Flutter fallback share this surface default. */
        const val DEFAULT_SURFACE_RADIUS_DP = 24
        /** Session 25: the product ships with rounded buttons, so the token is no longer opt-in. */
        const val DEFAULT_CORNER_RADIUS_DP = 16
        const val MIN_TERMINAL_FONT_SP = 10
        const val MAX_TERMINAL_FONT_SP = 22

        private const val TEXT_SCALE_MODE_FOLLOW_SYSTEM = "follow_system"
        private const val TEXT_SCALE_MODE_CUSTOM = "custom"

        /** Accepted values for the ticket-13 presentation keys; everything else coerces to the default. */
        const val KEY_UI_GLASS_MODE = "ui_glass_mode"
        const val KEY_UI_GLASS_DEVICE_CAP = "ui_glass_device_cap"
        private const val DEFAULT_UI_GLASS_LEVEL = "none"
        private val UI_GLASS_LEVELS = setOf("none", "standard", "ultra")
        private const val DEFAULT_UI_GLASS_MODE = "auto"
        private val UI_GLASS_MODES = setOf("off", "auto", "always")
        private const val DEFAULT_UI_GLASS_DEVICE_CAP = "unlimited"
        private val UI_GLASS_DEVICE_CAPS = setOf("unlimited", "l0")
        private const val DEFAULT_UI_NAV_STYLE = "floating"
        private val UI_NAV_STYLES = setOf("floating", "fixed")
        private const val DEFAULT_UI_FONT_CHOICE = "system"
        private val UI_FONT_CHOICES = setOf("system", "mono")

        private val SLOT_FIELDS = listOf(
            "name", "dark", "bg", "surface", "primary", "accent", "text", "text_dim", "term_bg", "term_fg",
        )
        private fun slotKey(slotNumber: Int, field: String) = "${KEY_CUSTOM_SLOT_PREFIX}${slotNumber}_$field"
    }
}
