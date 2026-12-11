import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../../core/theme/theme_catalog.dart';
import '../workstation/workstation_view_model.dart';
import 'widgets/custom_slot_editor_dialog.dart';
import 'widgets/studio_live_preview.dart';

enum ThemeStudioTab { presets, accent, background, material }

/// Complete Orchestella Theme & Material Studio combining existing Android
/// `ThemeStudioScreen.kt` (42 presets, 3 custom slots, accent, opacity,
/// wallpaper, cursor blink) with `Ref-05` Material studio elegance (3-tier
/// glass selector, JSON import/export, GPU refraction/motion toggles, and
/// live inline preview sharing the exact same OpticalThemeData tokens).
class ThemeStudioScreen extends StatefulWidget {
  const ThemeStudioScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
    this.initialTab = ThemeStudioTab.presets,
    this.previewWallpaperAsset,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final ThemeStudioTab initialTab;
  final String? previewWallpaperAsset;

  @override
  State<ThemeStudioScreen> createState() => _ThemeStudioScreenState();
}

class _ThemeStudioScreenState extends State<ThemeStudioScreen> {
  late ThemeStudioTab _activeTab;
  final TextEditingController _hexController = TextEditingController();
  String? _statusMessage;
  bool _statusIsError = false;

  @override
  void initState() {
    super.initState();
    _activeTab = widget.initialTab;
  }

  @override
  void dispose() {
    _hexController.dispose();
    super.dispose();
  }

  void _setFeedback(String message, {bool isError = false}) {
    setState(() {
      _statusMessage = message;
      _statusIsError = isError;
    });
  }

  Future<void> _handleExportJson() async {
    final result = await widget.viewModel.exportThemeJson();
    if (!mounted) return;
    _setFeedback('已导出主题配置 JSON（Schema v${result.schemaVersion}）');
    await showOpticalDialog<void>(
      context: context,
      builder: (ctx) {
        final theme = widget.viewModel.opticalTheme;
        return AlertDialog(
          backgroundColor: theme.surface,
          insetPadding: const EdgeInsets.symmetric(
            horizontal: 16,
            vertical: 24,
          ),
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(22),
            side: BorderSide(color: theme.rimBorder),
          ),
          title: Semantics(
            header: true,
            child: Text(
              '导出主题参数（v${result.schemaVersion}）',
              style: TextStyle(color: theme.text, fontWeight: FontWeight.w700),
            ),
          ),
          content: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 360),
            child: SingleChildScrollView(
              child: SelectableText(
                result.jsonPayload,
                key: const ValueKey('theme_export_json_text'),
                style: TextStyle(
                  fontFamily: 'monospace',
                  fontSize: 11.5,
                  color: theme.text,
                ),
              ),
            ),
          ),
          actions: [
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48),
              child: TextButton(
                onPressed: () {
                  Clipboard.setData(ClipboardData(text: result.jsonPayload));
                  Navigator.of(ctx).pop();
                  _setFeedback('已复制主题 JSON 到剪贴板');
                },
                child: Text(
                  '复制',
                  style: TextStyle(color: theme.primaryOnSurface),
                ),
              ),
            ),
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48),
              child: FilledButton(
                onPressed: () => Navigator.of(ctx).pop(),
                style: FilledButton.styleFrom(
                  backgroundColor: theme.primary,
                  foregroundColor: theme.onPrimary,
                ),
                child: const Text('完成'),
              ),
            ),
          ],
        );
      },
    );
  }

  Future<void> _handleImportJson() async {
    final submitted = await showOpticalDialog<String>(
      context: context,
      builder: (_) => const _ImportThemeJsonDialog(),
    );
    if (submitted == null || !mounted) return;
    final res = await widget.viewModel.importThemeJson(submitted);
    if (!mounted) return;
    if (res.applied) {
      _setFeedback(res.message ?? '已导入并同步主题配置（共 ${res.restoredKeyCount} 项）');
    } else {
      _setFeedback(
        res.message ?? '导入失败：${res.errorCode ?? '未知错误'}',
        isError: true,
      );
    }
  }

  Future<void> _openSlotEditor(
    int slotIndex,
    CustomThemeSlotData? current,
  ) async {
    final saved = await showOpticalDialog<CustomThemeSlotData>(
      context: context,
      builder: (_) => CustomSlotEditorDialog(
        slotIndex: slotIndex,
        initialSlot: current,
        fallbackTheme: widget.viewModel.opticalTheme,
      ),
    );
    if (saved != null && mounted) {
      await widget.viewModel.saveCustomSlot(saved, applyImmediately: true);
      if (mounted) {
        _setFeedback('已保存并启用「${saved.name}」');
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.viewModel,
      builder: (context, _) {
        final vm = widget.viewModel;
        final theme = vm.opticalTheme;
        final tokens = vm.themeTokens;

        return OpticalTheme(
          data: theme,
          preferPlainSurfaces: vm.highContrast || vm.reduceTransparency,
          artworkVisible: vm.backdropMode == OpticalBackdropMode.wallpaper,
          child: ColoredBox(
            color: theme.background,
            child: Stack(
              fit: StackFit.expand,
              children: [
                OpticalWorkbenchBackdrop(
                  mode: vm.backdropMode,
                  wallpaperBlurSigma: vm.wallpaperBlurSigma,
                  previewWallpaperAsset: widget.previewWallpaperAsset,
                ),
                SafeArea(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      _buildTopHeader(context, theme, vm),
                      _buildSegmentedTabBar(context, theme),
                      if (_statusMessage != null)
                        Padding(
                          padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
                          child: Semantics(
                            container: true,
                            liveRegion: true,
                            child: Container(
                              key: const ValueKey('theme_studio_feedback_banner'),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 12,
                                vertical: 8,
                              ),
                              decoration: BoxDecoration(
                                color: _statusIsError
                                    ? theme.statusError.withValues(alpha: 0.14)
                                    : theme.primaryContainer,
                                borderRadius: BorderRadius.circular(12),
                                border: Border.all(
                                  color: _statusIsError
                                      ? theme.statusError.withValues(
                                          alpha: 0.45,
                                        )
                                      : theme.primary.withValues(alpha: 0.35),
                                ),
                              ),
                              child: Text(
                                _statusMessage!,
                                style: Theme.of(context).textTheme.bodySmall
                                    ?.copyWith(
                                      color: _statusIsError
                                          ? theme.statusError
                                          : theme.primaryOnContainer,
                                      fontWeight: FontWeight.w600,
                                    ),
                              ),
                            ),
                          ),
                        ),
                      Expanded(
                        child: ListView(
                          key: const ValueKey('theme_studio_scroll_view'),
                          padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
                          children: [
                            Center(
                              child: ConstrainedBox(
                                constraints: const BoxConstraints(
                                  maxWidth: 720,
                                ),
                                child: switch (_activeTab) {
                                  ThemeStudioTab.presets => _buildPresetsTab(
                                    context,
                                    theme,
                                    tokens,
                                    vm,
                                  ),
                                  ThemeStudioTab.accent => _buildAccentTab(
                                    context,
                                    theme,
                                    tokens,
                                    vm,
                                  ),
                                  ThemeStudioTab.background =>
                                    _buildBackgroundTab(
                                      context,
                                      theme,
                                      tokens,
                                      vm,
                                    ),
                                  ThemeStudioTab.material => _buildMaterialTab(
                                    context,
                                    theme,
                                    tokens,
                                    vm,
                                  ),
                                },
                              ),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  Widget _buildTopHeader(
    BuildContext context,
    OpticalThemeData theme,
    WorkstationViewModel vm,
  ) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(12, 8, 12, 6),
      child: Row(
        children: [
          SizedBox(
            width: 48,
            height: 48,
            child: IconButton(
              key: const ValueKey('theme_studio_back_btn'),
              tooltip: '返回工作站',
              onPressed: widget.onClose,
              icon: Icon(Icons.arrow_back_rounded, color: theme.text),
            ),
          ),
          const SizedBox(width: 4),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Semantics(
                  header: true,
                  child: Text(
                    '主题与材质工作室',
                    style: Theme.of(context).textTheme.titleMedium?.copyWith(
                      color: theme.text,
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                ),
                Text(
                  'Android ThemeStore 50 键同步 · 42 套原厂主题',
                  style: Theme.of(context).textTheme.labelSmall
                      ?.copyWith(color: theme.textDim),
                ),
              ],
            ),
          ),
          SizedBox(
            width: 48,
            height: 48,
            child: IconButton(
              key: const ValueKey('theme_studio_legacy_settings_btn'),
              tooltip: '打开完整系统设置（旧版退路）',
              onPressed: () => vm.openLegacyRoute('config'),
              icon: OrchestellaIcon(
                OrchestellaIconAssets.icSymSettings,
                size: 20,
                color: theme.text,
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildSegmentedTabBar(BuildContext context, OpticalThemeData theme) {
    final tabs = <(ThemeStudioTab tab, String label, String key)>[
      (ThemeStudioTab.presets, '预设主题', 'studio_tab_presets'),
      (ThemeStudioTab.accent, '强调色', 'studio_tab_accent'),
      (ThemeStudioTab.background, '背景壁纸', 'studio_tab_background'),
      (ThemeStudioTab.material, '材质动效', 'studio_tab_material'),
    ];
    final textScale = MediaQuery.textScalerOf(context).scale(1.0);
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
      child: LayoutBuilder(
        builder: (context, constraints) {
          final scrollable = constraints.maxWidth < 340 || textScale >= 1.45;
          return Container(
            padding: const EdgeInsets.all(4),
            decoration: BoxDecoration(
              color: theme.surface.withValues(
                alpha: theme.isDark ? 0.90 : 0.94,
              ),
              borderRadius: BorderRadius.circular(18),
              border: Border.all(color: theme.rimBorder, width: 1),
            ),
            child: scrollable
                ? SingleChildScrollView(
                    scrollDirection: Axis.horizontal,
                    child: Row(
                      children: [
                        for (var i = 0; i < tabs.length; i++) ...[
                          if (i > 0) const SizedBox(width: 4),
                          _StudioSegmentChip(
                            key: ValueKey(tabs[i].$3),
                            label: tabs[i].$2,
                            selected: _activeTab == tabs[i].$1,
                            onTap: () =>
                                setState(() => _activeTab = tabs[i].$1),
                          ),
                        ],
                      ],
                    ),
                  )
                : Row(
                    children: [
                      for (var i = 0; i < tabs.length; i++) ...[
                        if (i > 0) const SizedBox(width: 4),
                        Expanded(
                          child: _StudioSegmentChip(
                            key: ValueKey(tabs[i].$3),
                            label: tabs[i].$2,
                            selected: _activeTab == tabs[i].$1,
                            onTap: () =>
                                setState(() => _activeTab = tabs[i].$1),
                          ),
                        ),
                      ],
                    ],
                  ),
          );
        },
      ),
    );
  }

  Widget _buildPresetsTab(
    BuildContext context,
    OpticalThemeData theme,
    ThemeTokens? tokens,
    WorkstationViewModel vm,
  ) {
    final currentMode = tokens?.mode ?? ThemeModeValue.dark;
    final groups = OrchestellaThemeCatalog.groups(isDark: theme.isDark);
    final mascotGroup = groups.firstWhere((g) => g.isMascot);
    final otherGroups = groups.where((g) => !g.isMascot).toList();
    final activeId = tokens?.themeId ?? theme.themeId;
    final customSlots =
        tokens?.customSlots ?? const <CustomThemeSlotData?>[null, null, null];

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        // Mode & Pure Black Controls
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '明暗模式',
                style: Theme.of(context).textTheme.labelLarge
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  _ModeOptionChip(
                    key: const ValueKey('studio_mode_system'),
                    label: '跟随系统',
                    selected: currentMode == ThemeModeValue.system,
                    onTap: () => vm.setThemeMode(ThemeModeValue.system),
                  ),
                  _ModeOptionChip(
                    key: const ValueKey('studio_mode_light'),
                    label: '浅色',
                    selected: currentMode == ThemeModeValue.light,
                    onTap: () => vm.setThemeMode(ThemeModeValue.light),
                  ),
                  _ModeOptionChip(
                    key: const ValueKey('studio_mode_dark'),
                    label: '深色',
                    selected: currentMode == ThemeModeValue.dark,
                    onTap: () => vm.setThemeMode(ThemeModeValue.dark),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              Divider(height: 1, color: theme.divider),
              const SizedBox(height: 8),
              MergeSemantics(
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            'OLED 纯黑模式',
                            style: Theme.of(context).textTheme.bodyMedium
                                ?.copyWith(
                                  color: theme.isDark
                                      ? theme.text
                                      : theme.textDim,
                                  fontWeight: FontWeight.w600,
                                ),
                          ),
                          Text(
                            theme.isDark
                                ? '将页面背景压至纯黑 #000000，仅保留光学高光边'
                                : '仅在深色模式下生效',
                            style: Theme.of(context).textTheme.labelSmall
                                ?.copyWith(color: theme.textDim),
                          ),
                        ],
                      ),
                    ),
                    Switch(
                      key: const ValueKey('studio_pure_black_switch'),
                      value: theme.pureBlack,
                      onChanged: theme.isDark ? vm.setPureBlack : null,
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 14),

        // Flagship Mascot Card (pinned first with authentic mascot_original.png)
        _SectionHeading(title: '招牌主题 · 看板娘', trailing: '亮暗双生'),
        const SizedBox(height: 8),
        _MascotFeaturedCard(
          group: mascotGroup,
          selected:
              activeId == mascotGroup.theme.id ||
              activeId == 'mascot-light' ||
              activeId == 'mascot-dark',
          onTap: () => vm.setThemeId(mascotGroup.theme.id),
        ),
        const SizedBox(height: 16),

        // All 20 Remaining Catalog Families (42 presets total)
        _SectionHeading(
          title: '全部预设族',
          trailing:
              '${groups.length} 组 · ${OrchestellaThemeCatalog.presets.length} 套配色',
        ),
        const SizedBox(height: 8),
        LayoutBuilder(
          builder: (context, constraints) {
            final textScale = MediaQuery.textScalerOf(context).scale(1.0);
            final twoCols = constraints.maxWidth >= 380 && textScale < 1.5;
            final cardWidth = twoCols
                ? (constraints.maxWidth - 10) / 2
                : constraints.maxWidth;
            return Wrap(
              spacing: 10,
              runSpacing: 10,
              children: [
                for (final group in otherGroups)
                  SizedBox(
                    width: cardWidth,
                    child: _PresetFamilyCard(
                      key: ValueKey('preset_family_${group.familyId}'),
                      group: group,
                      selected: activeId == group.theme.id,
                      onTap: () => vm.setThemeId(group.theme.id),
                    ),
                  ),
              ],
            );
          },
        ),
        const SizedBox(height: 16),

        // 3 Custom Theme Slots
        const _SectionHeading(title: '自定义主题槽位', trailing: '3 个独立槽位'),
        const SizedBox(height: 8),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(12),
          child: Column(
            children: [
              for (var i = 0; i < 3; i++) ...[
                if (i > 0) Divider(height: 14, color: theme.divider),
                _CustomSlotRow(
                  slotIndex: i,
                  slot: i < customSlots.length ? customSlots[i] : null,
                  selected: activeId == 'custom:${i + 1}',
                  onApply: () => vm.setThemeId('custom:${i + 1}'),
                  onEdit: () => _openSlotEditor(
                    i,
                    i < customSlots.length ? customSlots[i] : null,
                  ),
                  onClear: () => vm.clearCustomSlot(i),
                ),
              ],
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildAccentTab(
    BuildContext context,
    OpticalThemeData theme,
    ThemeTokens? tokens,
    WorkstationViewModel vm,
  ) {
    final customAccent = tokens?.customAccentArgb;
    final opacityPct =
        tokens?.surfaceOpacityPercent ?? theme.surfaceOpacityPercent;
    final cornerDp = tokens?.cornerRadiusDp ?? theme.cornerRadius.round();
    final fontChoice = tokens?.fontChoice ?? 'system';
    final cursorBlink = tokens?.cursorBlink ?? true;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      '强调色覆盖',
                      style: Theme.of(context).textTheme.titleSmall?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                  Text(
                    customAccent == null
                        ? '跟随主题'
                        : '#${(customAccent & 0x00FFFFFF).toRadixString(16).toUpperCase().padLeft(6, '0')}',
                    style: Theme.of(context).textTheme.labelMedium?.copyWith(
                      color: theme.primaryOnSurface,
                      fontFamily: 'monospace',
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 12),
              Wrap(
                spacing: 10,
                runSpacing: 10,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  _ModeOptionChip(
                    key: const ValueKey('accent_follow_theme_chip'),
                    label: '跟随主题',
                    selected: customAccent == null,
                    onTap: () => vm.setCustomAccent(null),
                  ),
                  for (final argb in ThemeStudioConstants.accentSwatches)
                    _AccentSwatchButton(
                      key: ValueKey('accent_swatch_${argb.toRadixString(16)}'),
                      argb: argb,
                      selected: customAccent != null &&
                          (customAccent & 0x00ffffff) == (argb & 0x00ffffff),
                      onPressed: () => vm.setCustomAccent(argb),
                    ),
                ],
              ),
              const SizedBox(height: 12),
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      key: const ValueKey('accent_hex_input'),
                      controller: _hexController,
                      style: TextStyle(
                        color: theme.text,
                        fontFamily: 'monospace',
                      ),
                      decoration: InputDecoration(
                        isDense: true,
                        hintText: '自定义十六进制，例如 #9B87C4',
                        hintStyle: TextStyle(color: theme.textDim),
                        filled: true,
                        fillColor: theme.surfaceRaised,
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: FilledButton(
                      key: const ValueKey('accent_hex_apply_btn'),
                      onPressed: () {
                        final raw = _hexController.text.trim().replaceAll(
                          '#',
                          '',
                        );
                        final parsed = int.tryParse(raw, radix: 16);
                        if (raw.length == 6 && parsed != null) {
                          vm.setCustomAccent(0xFF000000 | parsed);
                          _setFeedback('已应用自定义强调色 #${raw.toUpperCase()}');
                        } else {
                          _setFeedback(
                            '请输入 6 位十六进制颜色，例如 #9B87C4',
                            isError: true,
                          );
                        }
                      },
                      style: FilledButton.styleFrom(
                        backgroundColor: theme.primary,
                        foregroundColor: theme.onPrimary,
                      ),
                      child: const Text('应用'),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),

        // Surface Opacity + Corner Radius + Font + Cursor Blink
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      '卡片表面不透明度',
                      style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                  Text(
                    '$opacityPct%',
                    style: Theme.of(context).textTheme.labelLarge?.copyWith(
                      color: theme.primaryOnSurface,
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ],
              ),
              Row(
                children: [
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      tooltip: '降低表面不透明度',
                      onPressed: opacityPct > 55
                          ? () => vm.setSurfaceOpacityPercent(
                              (opacityPct - 5).clamp(55, 100),
                            )
                          : null,
                      icon: Icon(Icons.remove_rounded, color: theme.text),
                    ),
                  ),
                  Expanded(
                    child: Semantics(
                      label: '卡片表面不透明度',
                      child: Slider(
                        key: const ValueKey('studio_surface_opacity_slider'),
                        value: opacityPct.toDouble().clamp(55, 100),
                        min: 55,
                        max: 100,
                        divisions: 45,
                        semanticFormatterCallback: (v) => '${v.round()}%',
                        onChanged: (v) =>
                            vm.setSurfaceOpacityPercent(v.round()),
                      ),
                    ),
                  ),
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      tooltip: '提高表面不透明度',
                      onPressed: opacityPct < 100
                          ? () => vm.setSurfaceOpacityPercent(
                              (opacityPct + 5).clamp(55, 100),
                            )
                          : null,
                      icon: Icon(Icons.add_rounded, color: theme.text),
                    ),
                  ),
                ],
              ),
              Divider(height: 18, color: theme.divider),
              Text(
                '卡片与按钮圆角',
                style: Theme.of(context).textTheme.bodyMedium
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w600),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final dp in ThemeStudioConstants.cornerOptions)
                    _ModeOptionChip(
                      key: ValueKey('studio_corner_$dp'),
                      label: '$dp dp',
                      selected: cornerDp == dp,
                      onTap: () => vm.setCornerRadiusDp(dp),
                    ),
                ],
              ),
              Divider(height: 20, color: theme.divider),
              Text(
                '界面字体',
                style: Theme.of(context).textTheme.bodyMedium
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w600),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                children: [
                  _ModeOptionChip(
                    key: const ValueKey('studio_font_system'),
                    label: '跟随系统',
                    selected: fontChoice != 'mono',
                    onTap: () => vm.setFontChoice('system'),
                  ),
                  _ModeOptionChip(
                    key: const ValueKey('studio_font_mono'),
                    label: '等宽工控字体',
                    selected: fontChoice == 'mono',
                    onTap: () => vm.setFontChoice('mono'),
                  ),
                ],
              ),
              Divider(height: 20, color: theme.divider),
              MergeSemantics(
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '终端光标闪烁',
                            style: Theme.of(context).textTheme.bodyMedium
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w600,
                                ),
                          ),
                          Text(
                            '同步写入 orchestella_settings · 即时作用于原生终端',
                            style: Theme.of(context).textTheme.labelSmall
                                ?.copyWith(color: theme.textDim),
                          ),
                        ],
                      ),
                    ),
                    Switch(
                      key: const ValueKey('studio_cursor_blink_switch'),
                      value: cursorBlink,
                      onChanged: vm.setCursorBlink,
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildBackgroundTab(
    BuildContext context,
    OpticalThemeData theme,
    ThemeTokens? tokens,
    WorkstationViewModel vm,
  ) {
    final hasWallpaperUri =
        tokens?.backgroundUri != null && tokens!.backgroundUri!.isNotEmpty;
    final scrimPct = ((theme.terminalScrimAlpha / 255.0) * 100).round();

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '工作台背景层模式',
                style: Theme.of(context).textTheme.titleSmall
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  _ModeOptionChip(
                    key: const ValueKey('backdrop_mode_tonal'),
                    label: '柔和侧光',
                    selected: vm.backdropMode == OpticalBackdropMode.tonal,
                    onTap: () => vm.setBackdropMode(OpticalBackdropMode.tonal),
                  ),
                  _ModeOptionChip(
                    key: const ValueKey('backdrop_mode_solid'),
                    label: '纯色极简',
                    selected: vm.backdropMode == OpticalBackdropMode.solid,
                    onTap: () => vm.setBackdropMode(OpticalBackdropMode.solid),
                  ),
                  _ModeOptionChip(
                    key: const ValueKey('backdrop_mode_wallpaper'),
                    label: '自定义壁纸',
                    selected: vm.backdropMode == OpticalBackdropMode.wallpaper,
                    onTap: () =>
                        vm.setBackdropMode(OpticalBackdropMode.wallpaper),
                  ),
                ],
              ),
              Divider(height: 22, color: theme.divider),
              Text(
                '系统相册壁纸（Android SAF 授权）',
                style: Theme.of(context).textTheme.bodyMedium
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w600),
              ),
              const SizedBox(height: 4),
              Text(
                hasWallpaperUri
                    ? '已绑定受保护的 content:// 壁纸权限'
                    : '未选择自定义壁纸（切换壁纸模式时可使用招牌预览层）',
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: theme.textDim),
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: FilledButton(
                      key: const ValueKey('studio_pick_wallpaper_btn'),
                      onPressed: () async {
                        vm.setBackdropMode(OpticalBackdropMode.wallpaper);
                        final res = await vm.pickBackgroundWallpaper();
                        if (mounted && res.message != null) {
                          _setFeedback(
                            res.message!,
                            isError: res.status == CommandStatus.failed,
                          );
                        }
                      },
                      style: FilledButton.styleFrom(
                        backgroundColor: theme.primary,
                        foregroundColor: theme.onPrimary,
                      ),
                      child: const Text('选择壁纸图片'),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton(
                      key: const ValueKey('studio_clear_wallpaper_btn'),
                      onPressed: hasWallpaperUri
                          ? () async {
                              await vm.clearBackgroundWallpaper();
                              vm.setBackdropMode(OpticalBackdropMode.tonal);
                              if (mounted) _setFeedback('已清除自定义壁纸');
                            }
                          : null,
                      child: const Text('清除壁纸'),
                    ),
                  ),
                ],
              ),
              Divider(height: 22, color: theme.divider),
              Row(
                children: [
                  Expanded(
                    child: Text(
                      '壁纸对比保护压暗（Scrim）',
                      style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                  Text(
                    '$scrimPct%',
                    style: Theme.of(context).textTheme.labelLarge?.copyWith(
                      color: theme.primaryOnSurface,
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ],
              ),
              Row(
                children: [
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      tooltip: '降低壁纸压暗',
                      onPressed: theme.terminalScrimAlpha > 64
                          ? () => vm.setTerminalScrimAlpha(
                              (theme.terminalScrimAlpha - 16).clamp(64, 240),
                            )
                          : null,
                      icon: Icon(Icons.remove_rounded, color: theme.text),
                    ),
                  ),
                  Expanded(
                    child: Semantics(
                      label: '壁纸对比保护压暗',
                      child: Slider(
                        key: const ValueKey('studio_scrim_slider'),
                        value: theme.terminalScrimAlpha.toDouble(),
                        min: 64,
                        max: 240,
                        divisions: 22,
                        semanticFormatterCallback: (v) =>
                            '${((v / 255.0) * 100).round()}%',
                        onChanged: (v) => vm.setTerminalScrimAlpha(v.round()),
                      ),
                    ),
                  ),
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      tooltip: '提高壁纸压暗',
                      onPressed: theme.terminalScrimAlpha < 240
                          ? () => vm.setTerminalScrimAlpha(
                              (theme.terminalScrimAlpha + 16).clamp(64, 240),
                            )
                          : null,
                      icon: Icon(Icons.add_rounded, color: theme.text),
                    ),
                  ),
                ],
              ),
              Row(
                children: [
                  Expanded(
                    child: Text(
                      '背景柔化模糊',
                      style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                  Text(
                    '${vm.wallpaperBlurSigma.toStringAsFixed(1)} px',
                    style: Theme.of(context).textTheme.labelLarge?.copyWith(
                      color: theme.primaryOnSurface,
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ],
              ),
              Row(
                children: [
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      tooltip: '减少背景模糊',
                      onPressed: vm.wallpaperBlurSigma > 0
                          ? () => vm.setWallpaperBlurSigma(
                              (vm.wallpaperBlurSigma - 1.0).clamp(0.0, 16.0),
                            )
                          : null,
                      icon: Icon(Icons.remove_rounded, color: theme.text),
                    ),
                  ),
                  Expanded(
                    child: Semantics(
                      label: '背景柔化模糊',
                      child: Slider(
                        key: const ValueKey('studio_blur_slider'),
                        value: vm.wallpaperBlurSigma,
                        min: 0,
                        max: 16,
                        divisions: 32,
                        semanticFormatterCallback: (v) =>
                            '${v.toStringAsFixed(1)} px',
                        onChanged: vm.setWallpaperBlurSigma,
                      ),
                    ),
                  ),
                  SizedBox(
                    width: 48,
                    height: 48,
                    child: IconButton(
                      tooltip: '增加背景模糊',
                      onPressed: vm.wallpaperBlurSigma < 16
                          ? () => vm.setWallpaperBlurSigma(
                              (vm.wallpaperBlurSigma + 1.0).clamp(0.0, 16.0),
                            )
                          : null,
                      icon: Icon(Icons.add_rounded, color: theme.text),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        StudioLivePreview(
          backdropMode: vm.backdropMode,
          wallpaperBlurSigma: vm.wallpaperBlurSigma,
          glassTier: vm.requestedGlassTier,
          gpuRefractionEnabled: vm.gpuRefractionEnabled,
          cursorBlink: tokens?.cursorBlink ?? true,
          previewWallpaperAsset: widget.previewWallpaperAsset,
        ),
      ],
    );
  }

  Widget _buildMaterialTab(
    BuildContext context,
    OpticalThemeData theme,
    ThemeTokens? tokens,
    WorkstationViewModel vm,
  ) {
    final glassMode = tokens?.glassMode ?? GlassModeValue.always;
    final activePreset = OrchestellaThemeCatalog.byId(theme.themeId);
    final presetLabel = activePreset?.displayName ?? theme.themeId;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        // Ref-05 Inspired Top Preset + Import/Export + 3-Tier Glass Bar
        OpticalSurfaceCard(
          emphasized: true,
          padding: const EdgeInsets.all(14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              LayoutBuilder(
                builder: (context, constraints) {
              final compactRow =
                      constraints.maxWidth >= 330 &&
                      MediaQuery.textScalerOf(context).scale(1.0) < 1.5;
                  final presetPill = Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 11,
                      vertical: 8,
                    ),
                    decoration: BoxDecoration(
                      color: theme.surfaceRaised,
                      borderRadius: BorderRadius.circular(14),
                      border: Border.all(color: theme.rimBorder),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        ExcludeSemantics(
                          child: Container(
                            width: 9,
                            height: 9,
                            decoration: BoxDecoration(
                              color: theme.primary,
                              shape: BoxShape.circle,
                            ),
                          ),
                        ),
                        const SizedBox(width: 7),
                        Flexible(
                          child: Text(
                            presetLabel,
                            style: Theme.of(context).textTheme.labelMedium
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w700,
                                ),
                            softWrap: true,
                          ),
                        ),
                      ],
                    ),
                  );
                  final importBtn = ConstrainedBox(
                    constraints: const BoxConstraints(
                      minHeight: 48,
                      minWidth: 48,
                    ),
                    child: OutlinedButton(
                      key: const ValueKey('theme_studio_import_btn'),
                      onPressed: _handleImportJson,
                      style: OutlinedButton.styleFrom(
                        foregroundColor: theme.text,
                        backgroundColor: theme.surfaceRaised,
                        side: BorderSide(color: theme.controlBorder),
                        padding: const EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 10,
                        ),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(13),
                        ),
                      ),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          OrchestellaIcon(
                            OrchestellaIconAssets.icOeImport,
                            size: 15,
                            color: theme.text,
                          ),
                          const SizedBox(width: 5),
                          const Text('导入', style: TextStyle(fontSize: 12.5)),
                        ],
                      ),
                    ),
                  );
                  final exportBtn = ConstrainedBox(
                    constraints: const BoxConstraints(
                      minHeight: 48,
                      minWidth: 48,
                    ),
                    child: OutlinedButton(
                      key: const ValueKey('theme_studio_export_btn'),
                      onPressed: _handleExportJson,
                      style: OutlinedButton.styleFrom(
                        foregroundColor: theme.text,
                        backgroundColor: theme.surfaceRaised,
                        side: BorderSide(color: theme.controlBorder),
                        padding: const EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 10,
                        ),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(13),
                        ),
                      ),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          OrchestellaIcon(
                            OrchestellaIconAssets.icOeExport,
                            size: 15,
                            color: theme.text,
                          ),
                          const SizedBox(width: 5),
                          const Text('导出', style: TextStyle(fontSize: 12.5)),
                        ],
                      ),
                    ),
                  );
                  if (compactRow) {
                    return Row(
                      children: [
                        Expanded(child: presetPill),
                        const SizedBox(width: 6),
                        importBtn,
                        const SizedBox(width: 6),
                        exportBtn,
                      ],
                    );
                  }
                  return Wrap(
                    spacing: 6,
                    runSpacing: 8,
                    crossAxisAlignment: WrapCrossAlignment.center,
                    children: [presetPill, importBtn, exportBtn],
                  );
                },
              ),
              const SizedBox(height: 12),
              // 3-Tier Glass Segmented Selector (实底回退 / 轻量玻璃 / 液态玻璃)
              Container(
                padding: const EdgeInsets.all(4),
                decoration: BoxDecoration(
                  color: theme.surfaceLow,
                  borderRadius: BorderRadius.circular(16),
                  border: Border.all(color: theme.rimBorder),
                ),
                child: Row(
                  children: [
                    Expanded(
                      child: _GlassTierSegment(
                        key: const ValueKey('studio_glass_solid'),
                        label: '实底回退',
                        selected: glassMode == GlassModeValue.off,
                        onTap: () => vm.setGlassMode(GlassModeValue.off),
                      ),
                    ),
                    Expanded(
                      child: _GlassTierSegment(
                        key: const ValueKey('studio_glass_light'),
                        label: '轻量玻璃',
                        selected: glassMode == GlassModeValue.auto,
                        onTap: () => vm.setGlassMode(GlassModeValue.auto),
                      ),
                    ),
                    Expanded(
                      child: _GlassTierSegment(
                        key: const ValueKey('studio_glass_full'),
                        label: '液态玻璃',
                        selected: glassMode == GlassModeValue.always,
                        onTap: () => vm.setGlassMode(GlassModeValue.always),
                      ),
                    ),
                  ],
                ),
              ),
              if (vm.reduceTransparency || vm.highContrast || vm.lowRamDevice)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: Text(
                    '检测到系统高对比度 / 减少透明度 / 低内存限制，当前将自动强制回退至实底以保障可读性。',
                    style: Theme.of(context).textTheme.labelSmall
                        ?.copyWith(color: theme.statusError),
                  ),
                ),
            ],
          ),
        ),
        const SizedBox(height: 12),

        // Global Optical & Motion Toggles (Ref-05 inspired)
        OpticalSurfaceCard(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
          child: Column(
            children: [
              MergeSemantics(
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '弹性状态动效',
                            style: Theme.of(context).textTheme.bodyMedium
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w600,
                                ),
                          ),
                          Text(
                            '运行态呼吸边缘、绕形光弧与可打断抽屉过渡',
                            style: Theme.of(context).textTheme.labelSmall
                                ?.copyWith(color: theme.textDim),
                          ),
                        ],
                      ),
                    ),
                    Switch(
                      key: const ValueKey('studio_elastic_motion_switch'),
                      value: vm.elasticMotionEnabled,
                      onChanged: vm.setElasticMotionEnabled,
                    ),
                  ],
                ),
              ),
              Divider(height: 16, color: theme.divider),
              MergeSemantics(
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '控件折射（GPU Shader）',
                            style: Theme.of(context).textTheme.bodyMedium
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w600,
                                ),
                          ),
                          Text(
                            '为悬浮底栏启用 Impeller SDF 边缘折射与色散',
                            style: Theme.of(context).textTheme.labelSmall
                                ?.copyWith(color: theme.textDim),
                          ),
                        ],
                      ),
                    ),
                    Switch(
                      key: const ValueKey('studio_gpu_refraction_switch'),
                      value: vm.gpuRefractionEnabled,
                      onChanged: vm.setGpuRefractionEnabled,
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 14),

        const _SectionHeading(title: '同源实时预览', trailing: '工作站 · 交互控件 · 终端'),
        const SizedBox(height: 8),
        StudioLivePreview(
          backdropMode: vm.backdropMode,
          wallpaperBlurSigma: vm.wallpaperBlurSigma,
          glassTier: vm.requestedGlassTier,
          gpuRefractionEnabled: vm.gpuRefractionEnabled,
          cursorBlink: tokens?.cursorBlink ?? true,
          previewWallpaperAsset: widget.previewWallpaperAsset,
        ),
      ],
    );
  }
}

class _SectionHeading extends StatelessWidget {
  const _SectionHeading({required this.title, this.trailing});

  final String title;
  final String? trailing;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      header: true,
      child: Row(
        children: [
          Expanded(
            child: Text(
              title,
              style: Theme.of(context).textTheme.labelLarge
                  ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
            ),
          ),
          if (trailing != null)
            Text(
              trailing!,
              style: Theme.of(context).textTheme.labelSmall
                  ?.copyWith(color: theme.textDim),
            ),
        ],
      ),
    );
  }
}

class _StudioSegmentChip extends StatefulWidget {
  const _StudioSegmentChip({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_StudioSegmentChip> createState() => _StudioSegmentChipState();
}

class _StudioSegmentChipState extends State<_StudioSegmentChip> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      inMutuallyExclusiveGroup: true,
      child: Material(
        color: widget.selected ? theme.primaryContainer : Colors.transparent,
        borderRadius: BorderRadius.circular(14),
        child: InkWell(
          onTap: widget.onTap,
          onFocusChange: (f) => setState(() => _focused = f),
          borderRadius: BorderRadius.circular(14),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(14),
              border: Border.all(
                color: _focused
                    ? theme.focusRing
                    : widget.selected
                    ? theme.primary.withValues(alpha: 0.40)
                    : Colors.transparent,
                width: _focused ? 2.0 : 1.0,
              ),
            ),
            alignment: Alignment.center,
            child: Text(
              widget.label,
              style: Theme.of(context).textTheme.labelMedium?.copyWith(
                color: widget.selected
                    ? theme.primaryOnContainer
                    : theme.textDim,
                fontWeight: widget.selected ? FontWeight.w700 : FontWeight.w500,
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _GlassTierSegment extends StatefulWidget {
  const _GlassTierSegment({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_GlassTierSegment> createState() => _GlassTierSegmentState();
}

class _GlassTierSegmentState extends State<_GlassTierSegment> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      inMutuallyExclusiveGroup: true,
      child: Material(
        color: widget.selected ? theme.primaryContainer : Colors.transparent,
        borderRadius: BorderRadius.circular(12),
        child: InkWell(
          onTap: widget.onTap,
          onFocusChange: (f) => setState(() => _focused = f),
          borderRadius: BorderRadius.circular(12),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48),
            alignment: Alignment.center,
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(12),
              border: Border.all(
                color: _focused
                    ? theme.focusRing
                    : widget.selected
                    ? theme.primary.withValues(alpha: 0.45)
                    : Colors.transparent,
                width: _focused ? 2.0 : 1.0,
              ),
            ),
            child: Text(
              widget.label,
              style: Theme.of(context).textTheme.labelMedium?.copyWith(
                color: widget.selected
                    ? theme.primaryOnContainer
                    : theme.textDim,
                fontWeight: widget.selected ? FontWeight.w700 : FontWeight.w500,
              ),
              textAlign: TextAlign.center,
            ),
          ),
        ),
      ),
    );
  }
}

/// Native button semantics, focus traversal and activation share the same
/// 48dp hit target. The colored disk stays 36dp; the check is not color-only.
class _AccentSwatchButton extends StatelessWidget {
  const _AccentSwatchButton({
    super.key,
    required this.argb,
    required this.selected,
    required this.onPressed,
  });

  final int argb;
  final bool selected;
  final VoidCallback onPressed;

  static const _names = <int, (String, String)>{
    0xff9b87c4: ('灰紫色', 'Dusty lavender'),
    0xffbd93f9: ('亮紫色', 'Bright violet'),
    0xff8be9fd: ('冰蓝色', 'Ice blue'),
    0xffff79c6: ('玫粉色', 'Rose pink'),
    0xff50fa7b: ('薄荷绿', 'Mint green'),
    0xff61afef: ('天蓝色', 'Sky blue'),
    0xfffe8019: ('琥珀橙', 'Amber orange'),
    0xffd62828: ('猩红色', 'Scarlet'),
  };

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final color = Color(argb);
    final hex = (argb & 0xffffff).toRadixString(16).padLeft(6, '0').toUpperCase();
    final chinese = View.of(context).platformDispatcher.locale.languageCode == 'zh';
    final name = _names[argb] ?? ('自定义颜色', 'Custom color');
    final label = chinese ? '强调色，${name.$1}，#$hex' : 'Accent color, ${name.$2}, #$hex';
    return IconButton(
        isSelected: selected,
        onPressed: onPressed,
        iconSize: 36,
        style: IconButton.styleFrom(
          padding: EdgeInsets.zero,
          fixedSize: const Size.square(48),
          minimumSize: const Size.square(48),
          visualDensity: VisualDensity.standard,
          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
        ).copyWith(
          side: WidgetStateProperty.resolveWith<BorderSide?>((states) =>
              states.contains(WidgetState.focused)
                ? BorderSide(color: theme.focusRing, width: 2)
                : null),
        ),
        icon: Semantics(
          label: label,
          excludeSemantics: true,
          child: Container(
            width: 36,
            height: 36,
            decoration: BoxDecoration(
              color: color,
              shape: BoxShape.circle,
              border: Border.all(
                color: selected ? theme.text : theme.controlBorder,
                width: selected ? 2.5 : 1,
              ),
            ),
            child: selected ? Icon(Icons.check_rounded, size: 19,
                color: color.computeLuminance() > 0.179 ? Colors.black : Colors.white) : null,
          ),
        ),
    );
  }
}

class _ModeOptionChip extends StatefulWidget {
  const _ModeOptionChip({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_ModeOptionChip> createState() => _ModeOptionChipState();
}

class _ModeOptionChipState extends State<_ModeOptionChip> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      child: Material(
        color: widget.selected ? theme.primaryContainer : theme.surfaceRaised,
        borderRadius: BorderRadius.circular(12),
        child: InkWell(
          onTap: widget.onTap,
          onFocusChange: (f) => setState(() => _focused = f),
          borderRadius: BorderRadius.circular(12),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48, minWidth: 48),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(12),
              border: Border.all(
                color: _focused
                    ? theme.focusRing
                    : widget.selected
                    ? theme.primary.withValues(alpha: 0.50)
                    : theme.controlBorder,
                width: _focused ? 2.0 : 1.0,
              ),
            ),
            child: Text(
              widget.label,
              style: Theme.of(context).textTheme.labelMedium?.copyWith(
                color: widget.selected ? theme.primaryOnContainer : theme.text,
                fontWeight: widget.selected ? FontWeight.w700 : FontWeight.w500,
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _MascotFeaturedCard extends StatefulWidget {
  const _MascotFeaturedCard({
    required this.group,
    required this.selected,
    required this.onTap,
  });

  final ThemePresetGroup group;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_MascotFeaturedCard> createState() => _MascotFeaturedCardState();
}

class _MascotFeaturedCardState extends State<_MascotFeaturedCard> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      child: OpticalSurfaceCard(
        emphasized: widget.selected,
        heroHighlight: widget.selected,
        focused: _focused,
        padding: EdgeInsets.zero,
        child: InkWell(
          key: const ValueKey('preset_family_mascot'),
          onTap: widget.onTap,
          onFocusChange: (f) => setState(() => _focused = f),
          borderRadius: BorderRadius.circular(theme.cornerRadius),
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Row(
              children: [
                ClipRRect(
                  borderRadius: BorderRadius.circular(14),
                  child: Image.asset(
                    OrchestellaIconAssets.mascotOriginal,
                    width: 58,
                    height: 58,
                    fit: BoxFit.cover,
                    excludeFromSemantics: true,
                  ),
                ),
                const SizedBox(width: 14),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(
                            child: Text(
                              widget.group.title,
                              style: Theme.of(context).textTheme.titleSmall
                                  ?.copyWith(
                                    color: theme.text,
                                    fontWeight: FontWeight.w700,
                                  ),
                            ),
                          ),
                          if (widget.selected)
                            Container(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 8,
                                vertical: 2,
                              ),
                              decoration: BoxDecoration(
                                color: theme.primary,
                                borderRadius: BorderRadius.circular(999),
                              ),
                              child: Text(
                                '当前使用',
                                style: TextStyle(
                                  color: theme.onPrimary,
                                  fontSize: 10.5,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                            ),
                        ],
                      ),
                      const SizedBox(height: 4),
                      Text(
                        'Orchestella 标志性淡紫工控配色（亮白 / 暗紫独立调校）',
                        style: Theme.of(context).textTheme.bodySmall
                            ?.copyWith(color: theme.textDim),
                      ),
                      const SizedBox(height: 8),
                      _PaletteStripBar(colors: widget.group.theme.stripColors),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _PresetFamilyCard extends StatefulWidget {
  const _PresetFamilyCard({
    super.key,
    required this.group,
    required this.selected,
    required this.onTap,
  });

  final ThemePresetGroup group;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_PresetFamilyCard> createState() => _PresetFamilyCardState();
}

class _PresetFamilyCardState extends State<_PresetFamilyCard> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      child: Material(
        color: widget.selected ? theme.primaryContainer : theme.surface,
        borderRadius: BorderRadius.circular(16),
        child: InkWell(
          onTap: widget.onTap,
          onFocusChange: (f) => setState(() => _focused = f),
          borderRadius: BorderRadius.circular(16),
          child: Container(
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(16),
              border: Border.all(
                color: _focused
                    ? theme.focusRing
                    : widget.selected
                    ? theme.primary.withValues(alpha: 0.65)
                    : theme.controlBorder,
                width: _focused ? 2.0 : (widget.selected ? 1.5 : 1.0),
              ),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        widget.group.title,
                        style: Theme.of(context).textTheme.labelMedium
                            ?.copyWith(
                              color: widget.selected
                                  ? theme.primaryOnContainer
                                  : theme.text,
                              fontWeight: FontWeight.w700,
                            ),
                        softWrap: true,
                      ),
                    ),
                    if (widget.selected)
                      Icon(
                        Icons.check_circle_rounded,
                        size: 16,
                        color: theme.primaryOnContainer,
                      ),
                  ],
                ),
                const SizedBox(height: 8),
                _PaletteStripBar(colors: widget.group.theme.stripColors),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _PaletteStripBar extends StatelessWidget {
  const _PaletteStripBar({required this.colors});

  final List<Color> colors;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return ClipRRect(
      borderRadius: BorderRadius.circular(7),
      child: Container(
        height: 14,
        decoration: BoxDecoration(
          border: Border.all(color: theme.rimBorder, width: 0.7),
          borderRadius: BorderRadius.circular(7),
        ),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (final c in colors)
              Expanded(
                child: ColoredBox(color: c, child: const SizedBox.expand()),
              ),
          ],
        ),
      ),
    );
  }
}

class _CustomSlotRow extends StatefulWidget {
  const _CustomSlotRow({
    required this.slotIndex,
    required this.slot,
    required this.selected,
    required this.onApply,
    required this.onEdit,
    required this.onClear,
  });

  final int slotIndex;
  final CustomThemeSlotData? slot;
  final bool selected;
  final VoidCallback onApply;
  final VoidCallback onEdit;
  final VoidCallback onClear;

  @override
  State<_CustomSlotRow> createState() => _CustomSlotRowState();
}

class _CustomSlotRowState extends State<_CustomSlotRow> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final slot = widget.slot;
    final configured = slot != null;
    final primaryAction = Semantics(
      button: true,
      selected: widget.selected,
      child: Material(
        type: MaterialType.transparency,
        child: InkWell(
          onTap: configured ? widget.onApply : widget.onEdit,
          onFocusChange: (v) {
            if (_focused != v) setState(() => _focused = v);
          },
          borderRadius: BorderRadius.circular(10),
          focusColor: theme.focusRing.withValues(alpha: 0.14),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(10),
              border: _focused
                  ? Border.all(color: theme.focusRing, width: 2.0)
                  : null,
            ),
            padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 6),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Wrap(
                  spacing: 6,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    Text(
                      slot?.name ?? '自定义槽位 ${widget.slotIndex + 1}（未配置）',
                      style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                        color: configured ? theme.text : theme.textDim,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    if (widget.selected)
                      Text(
                        '· 当前',
                        style: TextStyle(
                          color: theme.primaryOnSurface,
                          fontSize: 11.5,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                  ],
                ),
                if (configured) ...[
                  const SizedBox(height: 6),
                  _PaletteStripBar(
                    colors: [
                      Color(slot.backgroundArgb),
                      Color(slot.surfaceArgb),
                      Color(slot.primaryArgb),
                      Color(slot.accentArgb),
                    ],
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
    final trailingActions = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48, minWidth: 48),
          child: TextButton(
            key: ValueKey('custom_slot_edit_${widget.slotIndex}'),
            onPressed: widget.onEdit,
            child: Text(
              configured ? '编辑' : '新建',
              style: TextStyle(color: theme.primaryOnSurface),
            ),
          ),
        ),
        if (configured)
          SizedBox(
            width: 48,
            height: 48,
            child: IconButton(
              tooltip: '清空槽位',
              onPressed: widget.onClear,
              icon: OrchestellaIcon(
                OrchestellaIconAssets.icSymDelete,
                size: 18,
                color: theme.textDim,
              ),
            ),
          ),
      ],
    );
    return LayoutBuilder(
      builder: (context, box) {
        final stackVert =
            box.maxWidth < 340 ||
            MediaQuery.textScalerOf(context).scale(1.0) >= 1.5;
        if (stackVert) {
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [primaryAction, trailingActions],
          );
        }
        return Row(
          children: [
            Expanded(child: primaryAction),
            trailingActions,
          ],
        );
      },
    );
  }
}

class _ImportThemeJsonDialog extends StatefulWidget {
  const _ImportThemeJsonDialog();

  @override
  State<_ImportThemeJsonDialog> createState() => _ImportThemeJsonDialogState();
}

class _ImportThemeJsonDialogState extends State<_ImportThemeJsonDialog> {
  final TextEditingController _controller = TextEditingController();

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return AlertDialog(
      backgroundColor: theme.surface,
      insetPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 24),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(22),
        side: BorderSide(color: theme.rimBorder),
      ),
      title: Semantics(
        header: true,
        child: Text(
          '导入主题参数（JSON）',
          style: TextStyle(color: theme.text, fontWeight: FontWeight.w700),
        ),
      ),
      content: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 360),
        child: TextField(
          key: const ValueKey('theme_import_json_field'),
          controller: _controller,
          maxLines: 6,
          style: TextStyle(
            fontFamily: 'monospace',
            fontSize: 12,
            color: theme.text,
          ),
          decoration: InputDecoration(
            hintText: '{"schemaVersion":1,"theme_id":"mascot-dark",...}',
            hintStyle: TextStyle(color: theme.textDim),
            filled: true,
            fillColor: theme.surfaceRaised,
            border: OutlineInputBorder(borderRadius: BorderRadius.circular(14)),
          ),
        ),
      ),
      actions: [
        ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48),
          child: TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: Text('取消', style: TextStyle(color: theme.textDim)),
          ),
        ),
        ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48),
          child: FilledButton(
            key: const ValueKey('theme_import_confirm_btn'),
            onPressed: () => Navigator.of(context).pop(_controller.text),
            style: FilledButton.styleFrom(
              backgroundColor: theme.primary,
              foregroundColor: theme.onPrimary,
            ),
            child: const Text('校验并导入'),
          ),
        ),
      ],
    );
  }
}
