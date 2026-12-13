import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/overlays/optical_overlays.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../../core/theme/theme_catalog.dart';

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
  late final TextEditingController _nameController;
  late bool _isDark;
  late int _bg;
  late int _surface;
  late int _primary;
  late int _accent;
  late int _text;
  late int _textDim;
  late int _termBg;
  late int _termFg;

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
  }

  @override
  void dispose() {
    _nameController.dispose();
    super.dispose();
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
                selectedArgb: _bg,
                onSelect: (c) => setState(() => _bg = c),
              ),
              const SizedBox(height: 10),
              _ColorPickerRow(
                label: '卡片表面',
                selectedArgb: _surface,
                onSelect: (c) => setState(() => _surface = c),
              ),
              const SizedBox(height: 10),
              _ColorPickerRow(
                label: '主色',
                selectedArgb: _primary,
                onSelect: (c) => setState(() => _primary = c),
              ),
              const SizedBox(height: 10),
              _ColorPickerRow(
                label: '强调色',
                selectedArgb: _accent,
                onSelect: (c) => setState(() => _accent = c),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _ColorPickerRow extends StatelessWidget {
  const _ColorPickerRow({
    required this.label,
    required this.selectedArgb,
    required this.onSelect,
  });

  final String label;
  final int selectedArgb;
  final ValueChanged<int> onSelect;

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
            for (final swatch in ThemeStudioConstants.customSlotSwatches)
              _SlotColorSwatchButton(
                groupLabel: label,
                swatch: swatch,
                selected: (swatch & 0x00FFFFFF) == (selectedArgb & 0x00FFFFFF),
                onPressed: () => onSelect(swatch),
              ),
          ],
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
