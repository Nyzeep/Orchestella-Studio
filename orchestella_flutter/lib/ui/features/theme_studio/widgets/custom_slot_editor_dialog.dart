import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/overlays/optical_overlays.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../../core/theme/theme_catalog.dart';
import 'accent_wheel.dart';

/// Modal editor for Orchestella's 3 custom theme slots (`custom:1`..`custom:3`).
class CustomSlotEditorDialog extends StatefulWidget {
  const CustomSlotEditorDialog({
    super.key,
    required this.slotIndex,
    required this.initialSlot,
    required this.fallbackTheme,
  });

  final int slotIndex;
  final CustomThemeSlotData? initialSlot;
  final OpticalThemeData fallbackTheme;

  @override
  State<CustomSlotEditorDialog> createState() => _CustomSlotEditorDialogState();
}

class _CustomSlotEditorDialogState extends State<CustomSlotEditorDialog> {
  static const List<int> _terminalBgSwatches = <int>[
    0xFF0B0910,
    0xFF1C1A20,
    0xFF11131A,
    0xFF1E1E2E,
    0xFF282A36,
    0xFF000000,
    0xFFF7F5FB,
    0xFFFFFFFF,
  ];

  static const List<int> _terminalFgSwatches = <int>[
    0xFFF8F8F2,
    0xFFEFEAF5,
    0xFFFFFFFF,
    0xFF50FA7B,
    0xFF8BE9FD,
    0xFFF1FA8C,
    0xFFFFB86C,
    0xFFFF79C6,
    0xFF1A1720,
    0xFF0F172A,
    0xFF1F2937,
    0xFF292524,
  ];

  late final TextEditingController _nameController;
  late final TextEditingController _termBgHexController;
  late final TextEditingController _termFgHexController;
  late bool _isDark;
  late int _bg;
  late int _surface;
  late int _primary;
  late int _accent;
  late int _text;
  late int _textDim;
  late int _termBg;
  late int _termFg;
  bool _termBgEdited = false;
  bool _termFgEdited = false;
  String? _hexError;

  static String _hexOf(int argb) =>
      '#${(argb & 0x00FFFFFF).toRadixString(16).toUpperCase().padLeft(6, '0')}';

  static int? _parseHex(String raw) {
    final clean = raw.trim().replaceFirst('#', '');
    if (clean.length != 6) return null;
    final parsed = int.tryParse(clean, radix: 16);
    return parsed == null ? null : (0xFF000000 | parsed);
  }

  @override
  void initState() {
    super.initState();
    final src = widget.initialSlot;
    final fb = widget.fallbackTheme;
    _nameController = TextEditingController(
      text: src?.name ?? '自定义槽位 ${widget.slotIndex + 1}',
    );
    _isDark = src?.isDark ?? fb.isDark;
    _bg = src?.backgroundArgb ?? fb.background.toARGB32();
    _surface = src?.surfaceArgb ?? fb.surface.toARGB32();
    _primary = src?.primaryArgb ?? fb.primary.toARGB32();
    _accent = src?.accentArgb ?? fb.accent.toARGB32();
    _text = src?.textArgb ?? fb.text.toARGB32();
    _textDim = src?.textDimArgb ?? fb.textDim.toARGB32();
    _termBg = src?.terminalBgArgb ?? fb.terminalBg.toARGB32();
    _termFg = src?.terminalFgArgb ?? fb.terminalFg.toARGB32();
    _termBgHexController = TextEditingController(text: _hexOf(_termBg));
    _termFgHexController = TextEditingController(text: _hexOf(_termFg));
  }

  @override
  void dispose() {
    _nameController.dispose();
    _termBgHexController.dispose();
    _termFgHexController.dispose();
    super.dispose();
  }

  void _setTermBg(int argb, {bool userEdited = true}) {
    setState(() {
      _termBg = argb | 0xFF000000;
      if (userEdited) _termBgEdited = true;
      _termBgHexController.text = _hexOf(_termBg);
      _hexError = null;
    });
  }

  void _setTermFg(int argb, {bool userEdited = true}) {
    setState(() {
      _termFg = argb | 0xFF000000;
      if (userEdited) _termFgEdited = true;
      _termFgHexController.text = _hexOf(_termFg);
      _hexError = null;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);

    return OpticalDialogShell(
      child: prism.AlertDialog(
        title: '编辑自定义槽位 ${widget.slotIndex + 1}',
        hasFields: true,
        actions: [
          ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 48),
            child: prism.TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: Text('取消', style: TextStyle(color: theme.textDim)),
            ),
          ),
          ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 48),
            child: prism.FilledButton(
              key: const ValueKey('custom_slot_save_btn'),
              onPressed: () {
                Navigator.of(context).pop(
                  CustomThemeSlotData(
                    slotIndex: widget.slotIndex,
                    name: _nameController.text.trim().isEmpty
                        ? '自定义 ${widget.slotIndex + 1}'
                        : _nameController.text.trim(),
                    isDark: _isDark,
                    backgroundArgb: _bg,
                    surfaceArgb: _surface,
                    primaryArgb: _primary,
                    accentArgb: _accent,
                    textArgb: _text,
                    textDimArgb: _textDim,
                    terminalBgArgb: _termBg,
                    terminalFgArgb: _termFg,
                  ),
                );
              },
              style: prism.ButtonStyle.from(
                backgroundColor: theme.primary,
                foregroundColor: theme.onPrimary,
              ),
              child: const Text('保存并应用'),
            ),
          ),
        ],
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 360),
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('槽位名称', style: TextStyle(color: theme.textDim)),
                prism.TextField(
                  key: const ValueKey('custom_slot_name_field'),
                  controller: _nameController,
                  style: TextStyle(color: theme.text),
                  decoration: const prism.InputDecoration(hintText: '槽位名称'),
                ),
                const SizedBox(height: 10),
                MergeSemantics(
                  child: Row(
                    children: [
                      Expanded(
                        child: Text('暗色调色板', style: TextStyle(color: theme.text)),
                      ),
                      SizedBox(
                        height: 48,
                        child: prism.Switch(
                          value: _isDark,
                          onChanged: (v) {
                            setState(() {
                              _isDark = v;
                              _text = v ? 0xFFEFEAF5 : 0xFF1A1720;
                              _textDim = v ? 0xFFA79FB5 : 0xFF5A5266;
                              if (!_termBgEdited) {
                                _termBg = v ? 0xFF0B0910 : 0xFFF7F5FB;
                                _termBgHexController.text = _hexOf(_termBg);
                              }
                              if (!_termFgEdited) {
                                _termFg = v ? 0xFFEFEAF5 : 0xFF1A1720;
                                _termFgHexController.text = _hexOf(_termFg);
                              }
                            });
                          },
                        ),
                      ),
                    ],
                  ),
                ),
                const SizedBox(height: 8),
                _ColorPickerRow(
                  label: '页面背景',
                  keyPrefix: 'slot_bg',
                  minLightness: 0.12,
                  maxLightness: 0.88,
                  selectedArgb: _bg,
                  onSelect: (c) => setState(() => _bg = c),
                ),
                const SizedBox(height: 10),
                _ColorPickerRow(
                  label: '卡片表面',
                  keyPrefix: 'slot_surface',
                  minLightness: 0.14,
                  maxLightness: 0.90,
                  selectedArgb: _surface,
                  onSelect: (c) => setState(() => _surface = c),
                ),
                const SizedBox(height: 10),
                _ColorPickerRow(
                  label: '主色',
                  keyPrefix: 'slot_primary',
                  selectedArgb: _primary,
                  onSelect: (c) => setState(() => _primary = c),
                ),
                const SizedBox(height: 10),
                _ColorPickerRow(
                  label: '强调色',
                  keyPrefix: 'slot_accent',
                  selectedArgb: _accent,
                  onSelect: (c) => setState(() => _accent = c),
                ),
                const SizedBox(height: 12),
                const prism.Divider(height: 1),
                const SizedBox(height: 10),
                Text(
                  '终端样式预览（字体 ${_hexOf(_termFg)} / 背景 ${_hexOf(_termBg)}）',
                  style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: theme.textDim,
                  ),
                ),
                const SizedBox(height: 6),
                Container(
                  key: const ValueKey('custom_slot_terminal_preview'),
                  width: double.infinity,
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
                  decoration: BoxDecoration(
                    color: Color(_termBg),
                    borderRadius: BorderRadius.circular(10),
                    border: Border.all(color: theme.controlBorder),
                  ),
                  child: Text(
                    'root@orchestella:~# echo "终端字体颜色生效"',
                    style: TextStyle(
                      fontFamily: 'JetBrains Mono NL',
                      fontFamilyFallback: const ['monospace'],
                      fontSize: 12,
                      color: Color(_termFg),
                    ),
                  ),
                ),
                const SizedBox(height: 10),
                _ColorPickerRow(
                  label: '终端背景',
                  keyPrefix: 'slot_term_bg',
                  minLightness: 0.12,
                  maxLightness: 0.90,
                  selectedArgb: _termBg,
                  swatches: _terminalBgSwatches,
                  onSelect: _setTermBg,
                ),
                const SizedBox(height: 6),
                Row(
                  children: [
                    Expanded(
                      child: Semantics(
                        label: '终端背景十六进制颜色',
                        child: prism.TextField(
                          key: const ValueKey('custom_slot_term_bg_hex_input'),
                          controller: _termBgHexController,
                          style: TextStyle(
                            color: theme.text,
                            fontFamily: 'monospace',
                          ),
                          decoration: prism.InputDecoration(
                            constraints: const BoxConstraints(minHeight: 48),
                            hintText: '#0B0910',
                            hintStyle: TextStyle(color: theme.textDim),
                            filled: true,
                            fillColor: theme.surfaceRaised,
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(width: 8),
                    ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 48),
                      child: prism.TextButton(
                        key: const ValueKey('custom_slot_term_bg_hex_apply'),
                        onPressed: () {
                          final parsed = _parseHex(_termBgHexController.text);
                          if (parsed != null) {
                            _setTermBg(parsed);
                          } else {
                            setState(() => _hexError = '请输入 6 位十六进制颜色，例如 #0B0910');
                          }
                        },
                        child: Text(
                          '应用',
                          semanticsLabel: '应用终端背景色',
                          style: TextStyle(color: theme.primaryOnSurface),
                        ),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                _ColorPickerRow(
                  label: '终端字体颜色',
                  keyPrefix: 'slot_term_fg',
                  selectedArgb: _termFg,
                  swatches: _terminalFgSwatches,
                  onSelect: _setTermFg,
                ),
                const SizedBox(height: 6),
                Row(
                  children: [
                    Expanded(
                      child: Semantics(
                        label: '终端字体十六进制颜色',
                        child: prism.TextField(
                          key: const ValueKey('custom_slot_term_fg_hex_input'),
                          controller: _termFgHexController,
                          style: TextStyle(
                            color: theme.text,
                            fontFamily: 'monospace',
                          ),
                          decoration: prism.InputDecoration(
                            constraints: const BoxConstraints(minHeight: 48),
                            hintText: '#50FA7B',
                            hintStyle: TextStyle(color: theme.textDim),
                            filled: true,
                            fillColor: theme.surfaceRaised,
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(width: 8),
                    ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 48),
                      child: prism.TextButton(
                        key: const ValueKey('custom_slot_term_fg_hex_apply'),
                        onPressed: () {
                          final parsed = _parseHex(_termFgHexController.text);
                          if (parsed != null) {
                            _setTermFg(parsed);
                          } else {
                            setState(() => _hexError = '请输入 6 位十六进制颜色，例如 #50FA7B');
                          }
                        },
                        child: Text(
                          '应用',
                          semanticsLabel: '应用终端字体颜色',
                          style: TextStyle(color: theme.primaryOnSurface),
                        ),
                      ),
                    ),
                  ],
                ),
                if (_hexError != null) ...[
                  const SizedBox(height: 6),
                  Text(
                    _hexError!,
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                      color: theme.statusError,
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _ColorPickerRow extends StatelessWidget {
  const _ColorPickerRow({
    required this.label,
    required this.keyPrefix,
    required this.selectedArgb,
    required this.onSelect,
    this.swatches = ThemeStudioConstants.customSlotSwatches,
    this.minLightness = .30,
    this.maxLightness = .78,
  });

  final String label;
  final String keyPrefix;
  final int selectedArgb;
  final ValueChanged<int> onSelect;
  final List<int> swatches;
  final double minLightness;
  final double maxLightness;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          label,
          style: Theme.of(context).textTheme.labelSmall
              ?.copyWith(color: theme.textDim),
        ),
        const SizedBox(height: 6),
        Wrap(
          spacing: 4,
          runSpacing: 4,
          children: [
            for (final swatch in swatches)
              _SlotColorSwatchButton(
                groupLabel: label,
                swatch: swatch,
                selected: (swatch & 0x00FFFFFF) == (selectedArgb & 0x00FFFFFF),
                onPressed: () => onSelect(swatch),
              ),
          ],
        ),
        const SizedBox(height: 6),
        AccentWheel(
          color: Color(selectedArgb),
          keyPrefix: keyPrefix,
          semanticsLabel: '$label色相',
          minLightness: minLightness,
          maxLightness: maxLightness,
          onCommit: (color) => onSelect(color.toARGB32()),
        ),
      ],
    );
  }
}

class _SlotColorSwatchButton extends StatelessWidget {
  const _SlotColorSwatchButton({
    required this.groupLabel,
    required this.swatch,
    required this.selected,
    required this.onPressed,
  });

  final String groupLabel;
  final int swatch;
  final bool selected;
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final hex = (swatch & 0x00FFFFFF)
        .toRadixString(16)
        .toUpperCase()
        .padLeft(6, '0');
    final color = Color(swatch);
    return prism.IconButton(
      isSelected: selected,
      onPressed: onPressed,
      iconSize: 34,
      style: prism.ButtonStyle.from(
        padding: EdgeInsets.zero,
        fixedSize: const Size.square(48),
        minimumSize: const Size.square(48),
      ),
      icon: Semantics(
        label: '$groupLabel，颜色 #$hex',
        selected: selected ? null : false,
        excludeSemantics: true,
        child: Container(
          width: 34,
          height: 34,
          decoration: BoxDecoration(
            color: color,
            shape: BoxShape.circle,
            border: Border.all(
              color: selected ? theme.text : theme.controlBorder,
              width: selected ? 2.5 : 1.0,
            ),
          ),
          child: selected
              ? Icon(
                  Icons.check_rounded,
                  size: 18,
                  color: color.computeLuminance() > 0.179
                      ? Colors.black
                      : Colors.white,
                )
              : null,
        ),
      ),
    );
  }
}
