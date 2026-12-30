package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.ui.theme.CustomThemeSlot
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore

/**
 * Versioned JSON export/import codec backed strictly by Android [ThemeStore]
 * (all 51 flattened keys: 21 top-level settings + 3 custom slots x 10 fields).
 *
 * Uses a self-contained pure-Kotlin RFC 8259 JSON serializer/parser so it runs
 * identically in Android runtime and pure-JVM unit tests without depending on
 * Android's stubbed `org.json` runtime.
 *
 * Validation runs completely before mutating [ThemeStore], so malformed or
 * incompatible payloads never partially corrupt stored user preferences.
 */
object ThemeJsonCodec {
    const val SCHEMA_VERSION = 1

    fun exportJson(store: ThemeStore): String {
        val map = linkedMapOf<String, Any?>(
            "schemaVersion" to SCHEMA_VERSION,
            ThemeStore.KEY_THEME_ID to store.themeId(),
            ThemeStore.KEY_THEME_MODE to store.mode().value,
            ThemeStore.KEY_TERMINAL_SCRIM_ALPHA to store.terminalScrimAlpha(),
            ThemeStore.KEY_UI_SURFACE_OPACITY to store.uiSurfaceOpacityPercent(),
            ThemeStore.KEY_CORNER_RADIUS_DP to store.explicitCornerRadiusDp(),
            ThemeStore.KEY_UI_PURE_BLACK to store.uiPureBlack(),
            ThemeStore.KEY_UI_GLASS_LEVEL to store.uiGlassLevelKeyOrNull(),
            ThemeStore.KEY_UI_GLASS_MODE to store.uiGlassMode(),
            ThemeStore.KEY_UI_GLASS_DEVICE_CAP to store.uiGlassDeviceCap(),
            ThemeStore.KEY_UI_NAV_STYLE to store.uiNavStyle(),
            ThemeStore.KEY_UI_FONT_CHOICE to store.uiFontChoice(),
            ThemeStore.KEY_TEXT_SCALE_MODE to
                if (store.textScaleMode() == OeTextScaleMode.Custom) "custom" else "follow_system",
            ThemeStore.KEY_TEXT_SCALE_PERCENT to store.textScalePercent(),
            ThemeStore.KEY_TERMINAL_FONT_SP to store.terminalFontSizeSp(),
            ThemeStore.KEY_TERMINAL_LETTER_SPACING to store.terminalLetterSpacingEm().toDouble(),
            ThemeStore.KEY_TERMINAL_LINE_SPACING to store.terminalLineSpacingPx().toDouble(),
            ThemeStore.KEY_CUSTOM_ACCENT to store.customAccent(),
            ThemeStore.KEY_TELEMETRY_GLOW to store.telemetryGlow(),
            ThemeStore.KEY_CUSTOM_TEXT to store.customText(),
            ThemeStore.KEY_TERMINAL_CUSTOM_FG to store.terminalCustomForeground(),
            ThemeStore.KEY_TERMINAL_PROMPT_ACCENT to store.terminalPromptAccent(),
            ThemeStore.KEY_BACKGROUND_URI to store.backgroundUri(),
            ThemeStore.KEY_TERMINAL_BACKGROUND_URI to store.terminalBackgroundUri(),
        )

        val slots = mutableListOf<Map<String, Any?>>()
        for (i in 0 until CustomThemeSlot.SLOT_COUNT) {
            val slot = store.customSlot(i) ?: continue
            slots += linkedMapOf(
                "slotIndex" to i,
                "name" to slot.name,
                "dark" to slot.isDark,
                "bg" to slot.background,
                "surface" to slot.surface,
                "primary" to slot.primary,
                "accent" to slot.accent,
                "text" to slot.text,
                "text_dim" to slot.textDim,
                "term_bg" to slot.terminalBackground,
                "term_fg" to slot.terminalForeground,
            )
        }
        map["custom_slots"] = slots
        return encodeValue(map)
    }

    @Suppress("UNCHECKED_CAST")
    fun importJson(store: ThemeStore, rawJson: String): ThemeImportResult {
        if (rawJson.isBlank()) {
            return ThemeImportResult(
                applied = false,
                restoredKeyCount = 0L,
                errorCode = "EMPTY_PAYLOAD",
                message = "主题 JSON 内容为空",
            )
        }
        val parsed = try {
            MiniJsonParser(rawJson).parseRoot()
        } catch (_: IllegalArgumentException) {
            return ThemeImportResult(
                applied = false,
                restoredKeyCount = 0L,
                errorCode = "INVALID_JSON",
                message = "主题 JSON 格式无效，请检查文件内容后重试（错误码：INVALID_JSON）",
            )
        }
        val root = parsed as? Map<String, Any?>
            ?: return ThemeImportResult(
                applied = false,
                restoredKeyCount = 0L,
                errorCode = "INVALID_JSON",
                message = "主题 JSON 根节点必须为对象",
            )

        val version = (root["schemaVersion"] as? Number)?.toInt() ?: -1
        if (version != SCHEMA_VERSION) {
            return ThemeImportResult(
                applied = false,
                restoredKeyCount = 0L,
                errorCode = "UNSUPPORTED_SCHEMA",
                message = "不支持的主题配置版本：$version（需要 $SCHEMA_VERSION）",
            )
        }

        val bgUri = (root[ThemeStore.KEY_BACKGROUND_URI] as? String)?.takeIf { it.isNotEmpty() }
        val termBgUri = (root[ThemeStore.KEY_TERMINAL_BACKGROUND_URI] as? String)?.takeIf { it.isNotEmpty() }
        if (bgUri != null && !bgUri.startsWith("content://")) {
            return ThemeImportResult(
                applied = false,
                restoredKeyCount = 0L,
                errorCode = "INVALID_URI",
                message = "壁纸路径必须为受保护的 content:// URI",
            )
        }
        if (termBgUri != null && !termBgUri.startsWith("content://")) {
            return ThemeImportResult(
                applied = false,
                restoredKeyCount = 0L,
                errorCode = "INVALID_URI",
                message = "终端背景路径必须为受保护的 content:// URI",
            )
        }

        val parsedSlots = linkedMapOf<Int, CustomThemeSlot>()
        val rawSlots = root["custom_slots"] as? List<*>
        if (rawSlots != null) {
            for (entry in rawSlots) {
                val obj = entry as? Map<String, Any?> ?: continue
                val idx = (obj["slotIndex"] as? Number)?.toInt() ?: -1
                if (idx !in 0 until CustomThemeSlot.SLOT_COUNT) {
                    return ThemeImportResult(
                        applied = false,
                        restoredKeyCount = 0L,
                        errorCode = "INVALID_SLOT_INDEX",
                        message = "自定义主题槽位越界：$idx",
                    )
                }
                val name = (obj["name"] as? String)?.trim().orEmpty()
                if (name.isEmpty()) continue
                parsedSlots[idx] = CustomThemeSlot(
                    name = name,
                    isDark = (obj["dark"] as? Boolean) ?: true,
                    background = (obj["bg"] as? Number)?.toInt() ?: 0xFF0B0F15.toInt(),
                    surface = (obj["surface"] as? Number)?.toInt() ?: 0xFF131A24.toInt(),
                    primary = (obj["primary"] as? Number)?.toInt() ?: 0xFF38BDF8.toInt(),
                    accent = (obj["accent"] as? Number)?.toInt() ?: 0xFF22D3EE.toInt(),
                    text = (obj["text"] as? Number)?.toInt() ?: 0xFFF1F5F9.toInt(),
                    textDim = (obj["text_dim"] as? Number)?.toInt() ?: 0xFF94A3B8.toInt(),
                    terminalBackground = (obj["term_bg"] as? Number)?.toInt() ?: 0xFF0A0D12.toInt(),
                    terminalForeground = (obj["term_fg"] as? Number)?.toInt() ?: 0xFFE2E8F0.toInt(),
                )
            }
        }

        // Apply custom slots first so custom:1..3 theme_id resolves cleanly.
        // When custom_slots is explicitly present, clear omitted slots so stale
        // palettes never leak across imports.
        var restoredKeys = 0L
        if (rawSlots != null) {
            for (idx in 0 until CustomThemeSlot.SLOT_COUNT) {
                val slot = parsedSlots[idx]
                store.setCustomSlot(idx, slot)
                if (slot != null) {
                    restoredKeys += 10L
                }
            }
        }

        (root[ThemeStore.KEY_THEME_ID] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { id ->
            if (id.startsWith(CustomThemeSlot.ID_PREFIX) ||
                ThemeCatalog.byId(ThemeCatalog.migratedId(id) ?: id) != null
            ) {
                store.setThemeId(id)
                restoredKeys++
            }
        }
        (root[ThemeStore.KEY_THEME_MODE] as? String)?.let { modeRaw ->
            ThemeStore.Mode.entries.firstOrNull { it.value == modeRaw }?.let { parsedMode ->
                store.setMode(parsedMode)
                restoredKeys++
            }
        }
        if (root.containsKey(ThemeStore.KEY_CUSTOM_ACCENT)) {
            val accent = (root[ThemeStore.KEY_CUSTOM_ACCENT] as? Number)?.toInt()
            store.setCustomAccent(accent)
            if (accent != null) restoredKeys++
        }
        // Absent in older/partial imports: keep the local override. Explicit
        // null represents follow-accent, not a transparent color.
        if (root.containsKey(ThemeStore.KEY_TELEMETRY_GLOW)) {
            when (val glow = root[ThemeStore.KEY_TELEMETRY_GLOW]) {
                null -> { store.setTelemetryGlow(null); restoredKeys++ }
                is Long -> if (glow in Int.MIN_VALUE.toLong()..0xFFFFFFFFL) {
                    store.setTelemetryGlow(glow.toInt())
                    restoredKeys++
                }
            }
        }
        if (root.containsKey(ThemeStore.KEY_CUSTOM_TEXT)) {
            val text = (root[ThemeStore.KEY_CUSTOM_TEXT] as? Number)?.toInt()
            store.setCustomText(text)
            if (text != null) restoredKeys++
        }
        if (root.containsKey(ThemeStore.KEY_TERMINAL_CUSTOM_FG)) {
            when (val fg = root[ThemeStore.KEY_TERMINAL_CUSTOM_FG]) {
                null -> { store.setTerminalCustomForeground(null); restoredKeys++ }
                is Number -> { store.setTerminalCustomForeground(fg.toInt()); restoredKeys++ }
            }
        }
        if (root.containsKey(ThemeStore.KEY_TERMINAL_PROMPT_ACCENT)) {
            when (val sym = root[ThemeStore.KEY_TERMINAL_PROMPT_ACCENT]) {
                null -> { store.setTerminalPromptAccent(null); restoredKeys++ }
                is Number -> { store.setTerminalPromptAccent(sym.toInt()); restoredKeys++ }
            }
        }
        if (root.containsKey(ThemeStore.KEY_BACKGROUND_URI)) {
            store.setBackgroundUri(bgUri)
            if (bgUri != null) restoredKeys++
        }
        if (root.containsKey(ThemeStore.KEY_TERMINAL_BACKGROUND_URI)) {
            store.setTerminalBackgroundUri(termBgUri)
            if (termBgUri != null) restoredKeys++
        }
        (root[ThemeStore.KEY_TERMINAL_SCRIM_ALPHA] as? Number)?.toInt()?.let {
            store.setTerminalScrimAlpha(it)
            restoredKeys++
        }
        (root[ThemeStore.KEY_UI_SURFACE_OPACITY] as? Number)?.toInt()?.let {
            store.setUiSurfaceOpacityPercent(it)
            restoredKeys++
        }
        // Absent = partial import, null = follow the app default. Old numeric
        // exports cannot distinguish a chosen 16 from the old XML fallback;
        // preserve every such value rather than silently rewriting a choice.
        if (root.containsKey(ThemeStore.KEY_CORNER_RADIUS_DP)) {
            when (val radius = root[ThemeStore.KEY_CORNER_RADIUS_DP]) {
                null -> { store.clearCornerRadius(); restoredKeys++ }
                is Number -> { store.setCornerRadiusDp(radius.toInt()); restoredKeys++ }
            }
        }
        (root[ThemeStore.KEY_UI_PURE_BLACK] as? Boolean)?.let {
            store.setUiPureBlack(it)
            restoredKeys++
        }
        // Schema 1 exports null when the source has no explicit choice. Like an
        // omitted key, it preserves the local level. Only "none" means opt-out.
        val rawGlassLevel = root[ThemeStore.KEY_UI_GLASS_LEVEL]
        val glassLevel = ThemeStore.validUiGlassLevel(rawGlassLevel as? String)
        if (glassLevel != null) {
            store.setUiGlassLevel(glassLevel)
            restoredKeys++
        }
        (root[ThemeStore.KEY_UI_GLASS_MODE] as? String)?.let {
            store.setUiGlassMode(it)
            restoredKeys++
        }
        (root[ThemeStore.KEY_UI_GLASS_DEVICE_CAP] as? String)?.let {
            store.setUiGlassDeviceCap(it)
            restoredKeys++
        }
        (root[ThemeStore.KEY_UI_NAV_STYLE] as? String)?.let {
            store.setUiNavStyle(it)
            restoredKeys++
        }
        (root[ThemeStore.KEY_UI_FONT_CHOICE] as? String)?.let {
            store.setUiFontChoice(it)
            restoredKeys++
        }
        if (root.containsKey(ThemeStore.KEY_TEXT_SCALE_MODE) ||
            root.containsKey(ThemeStore.KEY_TEXT_SCALE_PERCENT)
        ) {
            val scaleMode = if (root[ThemeStore.KEY_TEXT_SCALE_MODE] == "custom") {
                OeTextScaleMode.Custom
            } else {
                OeTextScaleMode.FollowSystem
            }
            val pct = (root[ThemeStore.KEY_TEXT_SCALE_PERCENT] as? Number)?.toInt()
                ?: store.textScalePercent()
            store.setTextScale(scaleMode, pct)
            if (root.containsKey(ThemeStore.KEY_TEXT_SCALE_MODE)) restoredKeys++
            if (root.containsKey(ThemeStore.KEY_TEXT_SCALE_PERCENT)) restoredKeys++
        }
        (root[ThemeStore.KEY_TERMINAL_FONT_SP] as? Number)?.toInt()?.let {
            store.setTerminalFontSizeSp(it)
            restoredKeys++
        }
        (root[ThemeStore.KEY_TERMINAL_LETTER_SPACING] as? Number)?.toFloat()?.let {
            store.setTerminalLetterSpacingEm(it)
            restoredKeys++
        }
        (root[ThemeStore.KEY_TERMINAL_LINE_SPACING] as? Number)?.toFloat()?.let {
            store.setTerminalLineSpacingPx(it)
            restoredKeys++
        }

        return ThemeImportResult(
            applied = true,
            restoredKeyCount = restoredKeys,
            errorCode = null,
            message = when {
                glassLevel != null || !root.containsKey(ThemeStore.KEY_UI_GLASS_LEVEL) ->
                    "已导入并同步主题配置（共 $restoredKeys 项）"
                rawGlassLevel == null -> "已导入 $restoredKeys 项主题配置，保留本机玻璃档位"
                else -> "已导入 $restoredKeys 项主题配置，已跳过无效的玻璃档位"
            },
        )
    }

    private fun encodeValue(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> value.toString()
        is Double -> if (value.isFinite()) value.toString() else "0.0"
        is Float -> if (value.isFinite()) value.toString() else "0.0"
        is Number -> value.toString()
        is String -> buildString {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u%04x".format(ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }
        is Map<*, *> -> value.entries.joinToString(
            prefix = "{",
            postfix = "}",
            separator = ",",
        ) { (k, v) -> "${encodeValue(k.toString())}:${encodeValue(v)}" }
        is List<*> -> value.joinToString(
            prefix = "[",
            postfix = "]",
            separator = ",",
        ) { encodeValue(it) }
        else -> encodeValue(value.toString())
    }

    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseRoot(): Any? {
            skipWhitespace()
            val value = parseValue()
            skipWhitespace()
            if (pos != src.length) {
                throw IllegalArgumentException("Unexpected trailing character at $pos")
            }
            return value
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${src[pos]}' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            skipWhitespace()
            val map = linkedMapOf<String, Any?>()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (pos >= src.length || src[pos] != '"') {
                    throw IllegalArgumentException("Expected string key at $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (pos >= src.length || src[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at $pos")
                }
                pos++
                map[key] = parseValue()
                skipWhitespace()
                if (pos >= src.length) throw IllegalArgumentException("Unterminated object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            skipWhitespace()
            val list = mutableListOf<Any?>()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWhitespace()
                if (pos >= src.length) throw IllegalArgumentException("Unterminated array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > src.length) throw IllegalArgumentException("Bad unicode escape")
                            val hex = src.substring(pos, pos + 4)
                            sb.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("Unknown escape \\$esc")
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun <T> expectLiteral(lit: String, result: T): T {
            if (!src.startsWith(lit, pos)) {
                throw IllegalArgumentException("Expected '$lit' at $pos")
            }
            pos += lit.length
            return result
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }
    }
}
