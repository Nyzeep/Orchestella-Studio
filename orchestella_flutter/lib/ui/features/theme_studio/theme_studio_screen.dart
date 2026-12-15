import 'dart:async' show Timer, scheduleMicrotask;

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/glass/optical_glass_host.dart';
import '../../core/glass/prism_controls.dart';
import '../../core/glass/optical_glass_tier.dart';
import '../../core/glass/traveling_glass_tabs.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_dial.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_signature.dart';
import '../../core/theme/optical_tokens.dart';
import '../../core/theme/theme_catalog.dart';
import '../workstation/workstation_view_model.dart';
import 'widgets/accent_wheel.dart';
import 'widgets/custom_slot_editor_dialog.dart';
import 'widgets/studio_live_preview.dart';

enum ThemeStudioTab { presets, accent, background, material }

/// The workspace and interactive preview read the same Android theme.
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
  final Object _studioGlassGroup = Object();
  final TextEditingController _hexController = TextEditingController();
  final TextEditingController _glowHexController = TextEditingController();
  final TextEditingController _terminalFgHexController =
      TextEditingController();
  final TextEditingController _terminalPromptHexController =
      TextEditingController();
  bool _savingGlow = false;
  bool _savingTerminalFg = false;
  bool _savingTerminalPrompt = false;
  String? _statusMessage;
  bool _statusIsError = false;
  String? _toastMessage;
  bool _toastIsError = false;
  Timer? _toastTimer;

  @override
  void initState() {
    super.initState();
    _activeTab = widget.initialTab;
  }

  @override
  void dispose() {
    _toastTimer?.cancel();
    _hexController.dispose();
    _glowHexController.dispose();
    _terminalFgHexController.dispose();
    _terminalPromptHexController.dispose();
    super.dispose();
  }

  void _setFeedback(String message, {bool isError = false}) {
    setState(() {
      _statusMessage = message;
      _statusIsError = isError;
    });
  }

  void _showBubbleToast(String message, {bool isError = false}) {
    _toastTimer?.cancel();
    setState(() {
      _toastMessage = message;
      _toastIsError = isError;
    });
    _toastTimer = Timer(const Duration(milliseconds: 1800), () {
      if (!mounted) return;
      setState(() => _toastMessage = null);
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
        return prism.AlertDialog(
          title: '导出主题参数（v${result.schemaVersion}）',
          hasFields: false,
          actions: [
            ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 48),
              child: prism.TextButton(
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
              child: prism.FilledButton(
                onPressed: () => Navigator.of(ctx).pop(),
                style: prism.ButtonStyle.from(
                  backgroundColor: theme.primary,
                  foregroundColor: theme.onPrimary,
                ),
                child: const Text('完成'),
              ),
            ),
          ],
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 360),
            child: SingleChildScrollView(
              child: prism.SelectableText(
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
        _showBubbleToast('已保存并启用「${saved.name}」');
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
          reduceMotion: vm.reduceMotion,
          preferPlainSurfaces: vm.highContrast || vm.reduceTransparency,
          plateTransmission:
              !vm.lowRamDevice &&
              vm.requestedGlassTier != OpticalGlassTier.solid,
          frosted: vm.requestedGlassTier == OpticalGlassTier.light,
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
                      _buildSegmentedTabBar(),
                      if (_statusMessage != null)
                        Padding(
                          padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
                          child: Semantics(
                            container: true,
                            liveRegion: true,
                            child: Container(
                              key: const ValueKey(
                                'theme_studio_feedback_banner',
                              ),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 12,
                                vertical: 8,
                              ),
                              decoration: BoxDecoration(
                                color: _statusIsError
                                    ? theme.statusError.withValues(alpha: 0.14)
                                    : theme.primaryContainer,
                                borderRadius: BorderRadius.circular(
                                  theme.cardCornerRadius,
                                ),
                                border: Border.all(
                                  color: _statusIsError
                                      ? theme.statusError.withValues(
                                          alpha: 0.45,
                                        )
                                      : theme.primary.withValues(alpha: 0.35),
                                ),
                              ),
                              child: _StudioLabel(
                                _statusMessage!,
                                style: (styles) => styles.bodySmall?.copyWith(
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
                        child: KeyedSubtree(
                          key: ValueKey(_activeTab),
                          child: switch (_activeTab) {
                            ThemeStudioTab.presets => _buildPresetsTab(
                              theme,
                              tokens,
                              vm,
                            ),
                            ThemeStudioTab.accent => _studioPage(
                              _buildAccentTab(theme, tokens, vm),
                            ),
                            ThemeStudioTab.background => _studioPage(
                              _buildBackgroundTab(theme, tokens, vm),
                            ),
                            ThemeStudioTab.material => _studioPage(
                              _buildMaterialTab(theme, tokens, vm),
                            ),
                          },
                        ),
                      ),
                    ],
                  ),
                ),
                if (_toastMessage != null)
                  Positioned(
                    left: 20,
                    right: 20,
                    bottom: 24,
                    child: SafeArea(
                      top: false,
                      child: IgnorePointer(
                        child: Center(
                          child: Semantics(
                            container: true,
                            liveRegion: true,
                            child: Container(
                              key: const ValueKey('theme_studio_bubble_toast'),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 16,
                                vertical: 10,
                              ),
                              decoration: BoxDecoration(
                                color: _toastIsError
                                    ? theme.statusError
                                    : theme.surfaceRaised.withValues(
                                        alpha: 0.96,
                                      ),
                                borderRadius: BorderRadius.circular(999),
                                border: Border.all(
                                  color: _toastIsError
                                      ? theme.statusError
                                      : theme.primary.withValues(alpha: 0.45),
                                ),
                                boxShadow: [
                                  BoxShadow(
                                    color: Colors.black.withValues(alpha: 0.28),
                                    blurRadius: 16,
                                    offset: const Offset(0, 6),
                                  ),
                                ],
                              ),
                              child: _StudioLabel(
                                _toastMessage!,
                                style: (styles) => styles.bodySmall?.copyWith(
                                  color: _toastIsError
                                      ? Colors.white
                                      : theme.text,
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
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
    return OpticalPageBar(
      backKey: const ValueKey('theme_studio_back_btn'),
      backLabel: '返回工作站',
      onBack: widget.onClose,
      title: '主题与材质工作室',
      subtitle: OpticalSignature.nameOf(theme, vm.themeTokens),

      action: prism.IconButton(
        key: const ValueKey('theme_studio_settings_btn'),
        tooltip: '系统与镜像源设置',
        onPressed: () => vm.openSettingsSubpage('system'),
        icon: OrchestellaIcon(
          OrchestellaIconAssets.icSymSettings,
          size: 20,
          color: theme.bubbleInk,
        ),
      ),
    );
  }

  // Local preference checks complement the app's single Prism glass scope.
  bool get _canRefractTabs {
    final vm = widget.viewModel;
    return vm.requestedGlassTier == OpticalGlassTier.full &&
        vm.gpuRefractionEnabled &&
        !vm.glassFrameBudgetDowngraded &&
        !vm.lowRamDevice &&
        !vm.highContrast &&
        !vm.reduceTransparency;
  }

  Widget _buildSegmentedTabBar() {
    final tabs = <(ThemeStudioTab tab, String label, String key)>[
      (ThemeStudioTab.presets, '预设主题', 'studio_tab_presets'),
      (ThemeStudioTab.accent, '强调色', 'studio_tab_accent'),
      (ThemeStudioTab.background, '背景壁纸', 'studio_tab_background'),
      (ThemeStudioTab.material, '材质动效', 'studio_tab_material'),
    ];
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
      child: RepaintBoundary(
        child: prism.LiquidGlassGroup(
          shared: _studioGlassGroup,
          child: TravelingGlassTabs(
            refractionEnabled: _canRefractTabs,
            reduceMotion: widget.viewModel.reduceMotion,
            labels: tabs.map((item) => item.$2).toList(),
            itemKeys: tabs.map((item) => ValueKey(item.$3)).toList(),
            selectedIndex: _activeTab.index,
            onSelected: (index) => setState(() => _activeTab = tabs[index].$1),
          ),
        ),
      ),
    );
  }

  Widget _studioPage(Widget content) => ListView(
    key: const ValueKey('theme_studio_scroll_view'),
    padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
    children: [
      Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 720),
          child: content,
        ),
      ),
    ],
  );

  Widget _buildPresetsTab(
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

    Widget header() => prism.LiquidGlassGroup(
      shared: _studioGlassGroup,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
        // Mode & Pure Black Controls
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _StudioLabel(
                '明暗模式',
                style: (styles) => styles.labelLarge?.copyWith(
                  color: theme.text,
                  fontWeight: FontWeight.w700,
                ),
              ),
              const SizedBox(height: 10),
              GlassChoices<ThemeModeValue>(
                keyPrefix: 'studio_mode_',
                items: const [
                  (ThemeModeValue.system, '跟随系统'),
                  (ThemeModeValue.light, '浅色'),
                  (ThemeModeValue.dark, '深色'),
                ],
                value: currentMode,
                refractionEnabled: _canRefractTabs,
                onChanged: vm.setThemeMode,
              ),
              const SizedBox(height: 10),
              const prism.Divider(height: 1),
              const SizedBox(height: 8),
              MergeSemantics(
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          _StudioLabel(
                            'OLED 纯黑模式',
                            style: (styles) => styles.bodyMedium?.copyWith(
                              color: theme.isDark ? theme.text : theme.textDim,
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                          _StudioLabel(
                            theme.isDark ? '使用纯黑背景，关闭主题渐变' : '仅在深色模式下生效',
                            style: (styles) => styles.labelSmall?.copyWith(
                              color: theme.textDim,
                            ),
                          ),
                        ],
                      ),
                    ),
                    SizedBox(
                      height: 48,
                      child: prism.Switch(
                        key: const ValueKey('studio_pure_black_switch'),
                        value: theme.pureBlack,
                        onChanged: theme.isDark ? vm.setPureBlack : null,
                      ),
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
      ],
      ),
    );

    Widget footer() => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 16),

        // 3 Custom Theme Slots
        const _SectionHeading(title: '自定义主题槽位', trailing: '3 个独立槽位'),
        const SizedBox(height: 8),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(12),
          child: Column(
            children: [
              for (var i = 0; i < 3; i++) ...[
                if (i > 0) const prism.Divider(height: 14),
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

    Widget card(ThemePresetGroup group) => _PresetFamilyCard(
      key: ValueKey('preset_family_${group.familyId}'),
      group: group,
      selected: activeId == group.theme.id,
      onTap: () => vm.setThemeId(group.theme.id),
    );

    // Lazily mount whole rows. Unlike a fixed-aspect grid, a row can grow
    // with the longer localised label, even when only one card wraps.
    return LayoutBuilder(
      builder: (context, constraints) {
        final width = constraints.maxWidth;
        final inset = width > 752 ? (width - 720) / 2 : 16.0;
        final textScale = MediaQuery.textScalerOf(context).scale(14) / 14;
        final columns = width - 2 * inset >= 380 && textScale < 1.5 ? 2 : 1;
        final rows = (otherGroups.length + columns - 1) ~/ columns;
        return ListView.builder(
          key: const ValueKey('theme_studio_scroll_view'),
          padding: EdgeInsets.fromLTRB(inset, 12, inset, 28),
          itemCount: rows + 2,
          itemBuilder: (_, index) {
            if (index == 0) return header();
            if (index == rows + 1) return footer();
            final first = (index - 1) * columns;
            return Padding(
              padding: EdgeInsets.only(top: index == 1 ? 0 : 10),
              child: columns == 1
                  ? card(otherGroups[first])
                  : Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      spacing: 10,
                      children: [
                        Expanded(child: card(otherGroups[first])),
                        Expanded(
                          child: first + 1 < otherGroups.length
                              ? card(otherGroups[first + 1])
                              : const SizedBox.shrink(),
                        ),
                      ],
                    ),
            );
          },
        );
      },
    );
  }

  Future<void> _saveGlow(int? argb) async {
    if (_savingGlow) return;
    setState(() => _savingGlow = true);
    final saved = await widget.viewModel.setTelemetryGlow(argb);
    if (!mounted) return;
    setState(() => _savingGlow = false);
    if (saved) _glowHexController.clear();
    _showBubbleToast(
      saved
          ? argb == null
                ? '遥测发光色已恢复跟随主题强调色'
                : '已应用遥测发光色 ${_glowHex(argb)}'
          : '遥测发光色未保存，请重试',
      isError: !saved,
    );
  }

  String _glowHex(int argb) =>
      '#${(argb & 0xFFFFFF).toRadixString(16).toUpperCase().padLeft(6, '0')}';

  Future<void> _saveTerminalFg(int? argb) async {
    if (_savingTerminalFg) return;
    setState(() => _savingTerminalFg = true);
    final saved = await widget.viewModel.setTerminalCustomForeground(argb);
    if (!mounted) return;
    setState(() => _savingTerminalFg = false);
    if (saved) _terminalFgHexController.clear();
    _showBubbleToast(
      saved
          ? argb == null
                ? '终端命令行字体颜色已恢复跟随主题'
                : '已应用终端字体颜色 ${_glowHex(argb)}'
          : '终端字体颜色未保存，请重试',
      isError: !saved,
    );
  }

  Future<void> _saveTerminalPrompt(int? argb) async {
    if (_savingTerminalPrompt) return;
    setState(() => _savingTerminalPrompt = true);
    final saved = await widget.viewModel.setTerminalPromptAccent(argb);
    if (!mounted) return;
    setState(() => _savingTerminalPrompt = false);
    if (saved) _terminalPromptHexController.clear();
    _showBubbleToast(
      saved
          ? argb == null
                ? '终端提示符符号颜色已恢复跟随主题'
                : '已应用终端符号颜色 ${_glowHex(argb)}'
          : '终端符号颜色未保存，请重试',
      isError: !saved,
    );
  }

  Widget _buildTerminalCliColorsCard(
    OpticalThemeData theme,
    ThemeTokens? tokens,
  ) {
    final fgOverride = tokens?.terminalCustomFgArgb;
    final promptOverride = tokens?.terminalPromptAccentArgb;
    final termBg = Color(tokens?.terminalBgArgb ?? theme.terminalBg.toARGB32());
    final termFg = Color(tokens?.terminalFgArgb ?? theme.terminalFg.toARGB32());
    final ansi = theme.ansiColors;
    final symbolColor = promptOverride != null
        ? Color(promptOverride)
        : (ansi.length > 5 ? ansi[5] : theme.accent);
    const fgSwatches = <int>[
      0xFFF8F8F2,
      0xFFEFEAF5,
      0xFF50FA7B,
      0xFF8BE9FD,
      0xFFF1FA8C,
      0xFFFFB86C,
      0xFFFF79C6,
      0xFF1A1720,
    ];
    const promptSwatches = <int>[
      0xFFFF79C6,
      0xFF50FA7B,
      0xFF8BE9FD,
      0xFFBD93F9,
      0xFFF1FA8C,
      0xFFFE8019,
      0xFF61AFEF,
      0xFFD62828,
    ];

    void applyFgHex() {
      final input = _terminalFgHexController.text.trim();
      if (!RegExp(r'^#?[0-9A-Fa-f]{6}$').hasMatch(input)) {
        _showBubbleToast('请输入 6 位十六进制颜色，例如 #50FA7B', isError: true);
        return;
      }
      _saveTerminalFg(
        0xFF000000 | int.parse(input.replaceFirst('#', ''), radix: 16),
      );
    }

    void applyPromptHex() {
      final input = _terminalPromptHexController.text.trim();
      if (!RegExp(r'^#?[0-9A-Fa-f]{6}$').hasMatch(input)) {
        _showBubbleToast('请输入 6 位十六进制颜色，例如 #FF79C6', isError: true);
        return;
      }
      _saveTerminalPrompt(
        0xFF000000 | int.parse(input.replaceFirst('#', ''), radix: 16),
      );
    }

    return OpticalSurfaceCard(
      key: const ValueKey('terminal_cli_colors_card'),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 8,
        children: [
          _StudioLabel(
            '终端命令行配色',
            style: (styles) => styles.titleSmall?.copyWith(
              color: theme.text,
              fontWeight: FontWeight.w700,
            ),
          ),
          _StudioLabel(
            '仅修改终端内命令行字体与提示符符号颜色，不影响外部界面文字。',
            style: (styles) => styles.bodySmall?.copyWith(color: theme.textDim),
          ),
          Container(
            key: const ValueKey('terminal_cli_colors_preview'),
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
            decoration: BoxDecoration(
              color: termBg,
              borderRadius: BorderRadius.circular(10),
              border: Border.all(color: theme.controlBorder),
            ),
            child: DecoratedBox(
              decoration: BoxDecoration(
                border: Border(
                  left: BorderSide(color: symbolColor, width: 2),
                ),
              ),
              child: Padding(
                padding: const EdgeInsets.only(left: 8),
                child: Text.rich(
                  TextSpan(
                    style: TextStyle(
                      fontFamily: 'JetBrains Mono NL',
                      fontFamilyFallback: const ['monospace'],
                      fontSize: 12,
                      color: termFg,
                    ),
                    children: [
                      TextSpan(
                        text: 'root@orchestella',
                        style: TextStyle(
                          color: ansi.length > 6 ? ansi[6] : termFg,
                        ),
                      ),
                      const TextSpan(text: ':'),
                      TextSpan(
                        text: '~',
                        style: TextStyle(
                          color: ansi.length > 4 ? ansi[4] : termFg,
                        ),
                      ),
                      TextSpan(
                        text: '# ',
                        style: TextStyle(
                          color: symbolColor,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                      const TextSpan(text: 'echo "终端字体与符号"'),
                    ],
                  ),
                ),
              ),
            ),
          ),
          const SizedBox(height: 2),
          _StudioLabel(
            '命令行字体颜色',
            style: (styles) => styles.bodyMedium?.copyWith(
              color: theme.text,
              fontWeight: FontWeight.w600,
            ),
          ),
          AccentWheel(
            color: fgOverride == null ? termFg : Color(fgOverride),
            keyPrefix: 'terminal_fg',
            semanticsLabel: '终端字体色相',
            onCommit: (color) {
              _terminalFgHexController.clear();
              _saveTerminalFg(color.toARGB32());
            },
          ),
          Wrap(
            spacing: 6,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              PreferenceChoice(
                key: const ValueKey('terminal_fg_follow_theme_chip'),
                label: const Text('跟随主题'),
                selected: fgOverride == null,
                onSelected: _savingTerminalFg || fgOverride == null
                    ? null
                    : (_) => _saveTerminalFg(null),
              ),
              _StudioLabel(
                _glowHex(fgOverride ?? termFg.toARGB32()),
                style: (styles) => styles.labelMedium?.copyWith(
                  color: theme.textDim,
                  fontFamily: 'monospace',
                ),
              ),
            ],
          ),
          Wrap(
            spacing: 6,
            runSpacing: 4,
            children: [
              for (final swatch in fgSwatches)
                _AccentSwatchButton(
                  key: ValueKey('terminal_fg_swatch_${swatch.toRadixString(16)}'),
                  argb: swatch,
                  selected:
                      fgOverride != null &&
                      (fgOverride & 0x00FFFFFF) == (swatch & 0x00FFFFFF),
                  semanticsZh: '终端字体颜色',
                  semanticsEn: 'Terminal text color',
                  onPressed: _savingTerminalFg
                      ? null
                      : () => _saveTerminalFg(swatch),
                ),
            ],
          ),
          Row(
            children: [
              Expanded(
                child: MergeSemantics(
                  child: Semantics(
                    label: '终端命令行字体颜色，六位十六进制颜色',
                    child: prism.TextField(
                      key: const ValueKey('terminal_fg_hex_input'),
                      controller: _terminalFgHexController,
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
              ),
              const SizedBox(width: 8),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: prism.FilledButton(
                  key: const ValueKey('terminal_fg_hex_apply'),
                  onPressed: _savingTerminalFg ? null : applyFgHex,
                  style: prism.ButtonStyle.from(
                    backgroundColor: theme.primary,
                    foregroundColor: theme.onPrimary,
                  ),
                  child: const Text('应用', semanticsLabel: '应用终端字体颜色'),
                ),
              ),
            ],
          ),
          const prism.Divider(height: 16),
          _StudioLabel(
            '提示符符号颜色（# / \$）',
            style: (styles) => styles.bodyMedium?.copyWith(
              color: theme.text,
              fontWeight: FontWeight.w600,
            ),
          ),
          AccentWheel(
            color: promptOverride == null ? symbolColor : Color(promptOverride),
            keyPrefix: 'terminal_prompt',
            semanticsLabel: '终端符号色相',
            onCommit: (color) {
              _terminalPromptHexController.clear();
              _saveTerminalPrompt(color.toARGB32());
            },
          ),
          Wrap(
            spacing: 6,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              PreferenceChoice(
                key: const ValueKey('terminal_prompt_follow_theme_chip'),
                label: const Text('跟随主题'),
                selected: promptOverride == null,
                onSelected: _savingTerminalPrompt || promptOverride == null
                    ? null
                    : (_) => _saveTerminalPrompt(null),
              ),
              _StudioLabel(
                _glowHex(promptOverride ?? symbolColor.toARGB32()),
                style: (styles) => styles.labelMedium?.copyWith(
                  color: theme.textDim,
                  fontFamily: 'monospace',
                ),
              ),
            ],
          ),
          Wrap(
            spacing: 6,
            runSpacing: 4,
            children: [
              for (final swatch in promptSwatches)
                _AccentSwatchButton(
                  key: ValueKey(
                    'terminal_prompt_swatch_${swatch.toRadixString(16)}',
                  ),
                  argb: swatch,
                  selected:
                      promptOverride != null &&
                      (promptOverride & 0x00FFFFFF) == (swatch & 0x00FFFFFF),
                  semanticsZh: '终端符号颜色',
                  semanticsEn: 'Terminal symbol color',
                  onPressed: _savingTerminalPrompt
                      ? null
                      : () => _saveTerminalPrompt(swatch),
                ),
            ],
          ),
          Row(
            children: [
              Expanded(
                child: MergeSemantics(
                  child: Semantics(
                    label: '终端提示符符号颜色，六位十六进制颜色',
                    child: prism.TextField(
                      key: const ValueKey('terminal_prompt_hex_input'),
                      controller: _terminalPromptHexController,
                      style: TextStyle(
                        color: theme.text,
                        fontFamily: 'monospace',
                      ),
                      decoration: prism.InputDecoration(
                        constraints: const BoxConstraints(minHeight: 48),
                        hintText: '#FF79C6',
                        hintStyle: TextStyle(color: theme.textDim),
                        filled: true,
                        fillColor: theme.surfaceRaised,
                      ),
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: prism.FilledButton(
                  key: const ValueKey('terminal_prompt_hex_apply'),
                  onPressed: _savingTerminalPrompt ? null : applyPromptHex,
                  style: prism.ButtonStyle.from(
                    backgroundColor: theme.primary,
                    foregroundColor: theme.onPrimary,
                  ),
                  child: const Text('应用', semanticsLabel: '应用终端符号颜色'),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildGlowCard(OpticalThemeData theme, int? argb) {
    void applyHex() {
      final input = _glowHexController.text.trim();
      if (!RegExp(r'^#?[0-9A-Fa-f]{6}$').hasMatch(input)) {
        _showBubbleToast('请输入 6 位十六进制颜色，例如 #9B87C4', isError: true);
        return;
      }
      _saveGlow(0xFF000000 | int.parse(input.replaceFirst('#', ''), radix: 16));
    }

    return OpticalSurfaceCard(
      key: const ValueKey('telemetry_glow_card'),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 8,
        children: [
          _StudioLabel(
            '遥测发光色',
            style: (styles) => styles.titleSmall?.copyWith(
              color: theme.text,
              fontWeight: FontWeight.w700,
            ),
          ),
          _StudioLabel(
            '用于资源图表、CPU 核心方格和容量条；不改变成功、警告和错误状态。',
            style: (styles) => styles.bodySmall?.copyWith(color: theme.textDim),
          ),
          OpticalMeter(
            key: const ValueKey('telemetry_glow_preview'),
            label: '遥测发光色预览',
            fraction: .58,
            color: theme.telemetryGlow,
          ),
          AccentWheel(
            color: argb == null ? theme.accent : Color(argb),
            keyPrefix: 'telemetry_glow',
            semanticsLabel: '遥测发光色色相',
            onCommit: (color) {
              _glowHexController.clear();
              _saveGlow(color.toARGB32());
            },
          ),
          Wrap(
            spacing: 6,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              PreferenceChoice(
                key: const ValueKey('telemetry_glow_follow'),
                label: const Text('跟随主题强调色'),
                selected: argb == null,
                onSelected: _savingGlow || argb == null
                    ? null
                    : (_) => _saveGlow(null),
              ),
              _StudioLabel(
                _glowHex(argb ?? theme.accent.toARGB32()),
                style: (styles) => styles.labelMedium?.copyWith(
                  color: theme.textDim,
                  fontFamily: 'monospace',
                ),
              ),
            ],
          ),
          Wrap(
            spacing: 6,
            runSpacing: 4,
            children: [
              for (final swatch in ThemeStudioConstants.accentSwatches)
                _AccentSwatchButton(
                  key: ValueKey(
                    'telemetry_glow_swatch_${swatch.toRadixString(16)}',
                  ),
                  argb: swatch,
                  selected: argb == swatch,
                  telemetryGlow: true,
                  onPressed: _savingGlow ? null : () => _saveGlow(swatch),
                ),
            ],
          ),
          Row(
            children: [
              Expanded(
                child: MergeSemantics(
                  child: Semantics(
                    label: '遥测发光色，六位十六进制颜色',
                    child: prism.TextField(
                      key: const ValueKey('telemetry_glow_hex_input'),
                      controller: _glowHexController,
                      style: TextStyle(
                        color: theme.text,
                        fontFamily: 'monospace',
                      ),
                      decoration: prism.InputDecoration(
                        constraints: const BoxConstraints(minHeight: 48),
                        hintText: '#9B87C4',
                        hintStyle: TextStyle(color: theme.textDim),
                        filled: true,
                        fillColor: theme.surfaceRaised,
                      ),
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: prism.FilledButton(
                  key: const ValueKey('telemetry_glow_hex_apply'),
                  onPressed: _savingGlow ? null : applyHex,
                  style: prism.ButtonStyle.from(
                    backgroundColor: theme.primary,
                    foregroundColor: theme.onPrimary,
                  ),
                  child: const Text('应用', semanticsLabel: '应用遥测发光色'),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildAccentTab(
    OpticalThemeData theme,
    ThemeTokens? tokens,
    WorkstationViewModel vm,
  ) {
    final customAccent = tokens?.customAccentArgb;
    final opacityPct =
        tokens?.surfaceOpacityPercent ?? theme.surfaceOpacityPercent;
    final cornerDp = theme.cardCornerRadius.round();
    // A legacy import can carry 0 or an in-between value. Show the saved
    // choice instead of losing the selection or silently rounding it.
    final corners = {...ThemeStudioConstants.cornerOptions, cornerDp}.toList()
      ..sort();
    final fontChoice = tokens?.fontChoice ?? 'system';
    final cursorBlink = tokens?.cursorBlink ?? true;

    return prism.LiquidGlassGroup(
      shared: _studioGlassGroup,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          RepaintBoundary(
            child: OpticalSurfaceCard(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Expanded(
                        child: _StudioLabel(
                          '强调色覆盖',
                      style: (styles) => styles.titleSmall?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                  _StudioLabel(
                    customAccent == null
                        ? '跟随主题'
                        : '#${(customAccent & 0x00FFFFFF).toRadixString(16).toUpperCase().padLeft(6, '0')}',
                    style: (styles) => styles.labelMedium?.copyWith(
                      color: theme.primaryOnSurface,
                      fontFamily: 'monospace',
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              AccentWheel(
                color: customAccent == null
                    ? theme.primary
                    : Color(customAccent),
                onCommit: (color) {
                  _hexController.clear();
                  vm.setCustomAccent(color.toARGB32());
                },
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 6,
                runSpacing: 4,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  PreferenceChoice(
                    key: const ValueKey('accent_follow_theme_chip'),
                    label: const Text('跟随主题'),
                    selected: customAccent == null,
                    onSelected: (_) => vm.setCustomAccent(null),
                  ),
                  for (final argb in ThemeStudioConstants.accentSwatches)
                    _AccentSwatchButton(
                      key: ValueKey('accent_swatch_${argb.toRadixString(16)}'),
                      argb: argb,
                      selected:
                          customAccent != null &&
                          (customAccent & 0x00ffffff) == (argb & 0x00ffffff),
                      onPressed: () => vm.setCustomAccent(argb),
                    ),
                ],
              ),
              const SizedBox(height: 12),
              Row(
                children: [
                  Expanded(
                    child: prism.TextField(
                      key: const ValueKey('accent_hex_input'),
                      controller: _hexController,
                      style: TextStyle(
                        color: theme.text,
                        fontFamily: 'monospace',
                      ),
                      decoration: prism.InputDecoration(
                        constraints: const BoxConstraints(minHeight: 48),
                        hintText: '#9B87C4',
                        hintStyle: TextStyle(color: theme.textDim),
                        filled: true,
                        fillColor: theme.surfaceRaised,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: prism.FilledButton(
                      key: const ValueKey('accent_hex_apply_btn'),
                      onPressed: () {
                        final raw = _hexController.text.trim().replaceAll(
                          '#',
                          '',
                        );
                        final parsed = int.tryParse(raw, radix: 16);
                        if (raw.length == 6 && parsed != null) {
                          vm.setCustomAccent(0xFF000000 | parsed);
                          _showBubbleToast('已应用自定义强调色 #${raw.toUpperCase()}');
                        } else {
                          _showBubbleToast(
                            '请输入 6 位十六进制颜色，例如 #9B87C4',
                            isError: true,
                          );
                        }
                      },
                      style: prism.ButtonStyle.from(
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
        ),
        const SizedBox(height: 12),

        // Surface Opacity + Corner Radius + Font + Cursor Blink
        RepaintBoundary(
          child: OpticalSurfaceCard(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                _StudioSlider(
                  sliderKey: const ValueKey('studio_surface_opacity_slider'),
                label: '卡片表面不透明度',
                decrease: '降低表面不透明度',
                increase: '提高表面不透明度',
                value: opacityPct.toDouble().clamp(55, 100),
                min: 55,
                max: 100,
                divisions: 45,
                buttonStep: 5,
                format: (v) => '${v.round()}%',
                onCommit: (v) => vm.setSurfaceOpacityPercent(v.round()),
              ),
              const prism.Divider(height: 18),
              _StudioLabel(
                '卡片与按钮圆角 (dp)',
                style: (styles) => styles.bodyMedium?.copyWith(
                  color: theme.text,
                  fontWeight: FontWeight.w600,
                ),
              ),
              const SizedBox(height: 8),
              GlassChoices<int>(
                keyPrefix: 'studio_corner_',
                items: [for (final dp in corners) (dp, '$dp')],
                value: cornerDp,
                refractionEnabled: _canRefractTabs,
                onChanged: vm.setCornerRadiusDp,
              ),
              const prism.Divider(height: 20),
              _StudioLabel(
                '界面字体',
                style: (styles) => styles.bodyMedium?.copyWith(
                  color: theme.text,
                  fontWeight: FontWeight.w600,
                ),
              ),
              const SizedBox(height: 8),
              GlassChoices<String>(
                keyPrefix: 'studio_font_',
                items: const [('system', '跟随系统'), ('mono', '等宽工控字体')],
                value: fontChoice == 'mono' ? 'mono' : 'system',
                refractionEnabled: _canRefractTabs,
                onChanged: vm.setFontChoice,
              ),
              const prism.Divider(height: 20),
              MergeSemantics(
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          _StudioLabel(
                            '终端光标闪烁',
                            style: (styles) => styles.bodyMedium?.copyWith(
                              color: theme.text,
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                          _StudioLabel(
                            '立即应用到原生终端',
                            style: (styles) => styles.labelSmall?.copyWith(
                              color: theme.textDim,
                            ),
                          ),
                        ],
                      ),
                    ),
                    SizedBox(
                      height: 48,
                      child: prism.Switch(
                        key: const ValueKey('studio_cursor_blink_switch'),
                        value: cursorBlink,
                        onChanged: vm.setCursorBlink,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
          ),
        ),
        const SizedBox(height: 12),
        RepaintBoundary(child: _buildGlowCard(theme, tokens?.telemetryGlowArgb)),
        const SizedBox(height: 12),
        RepaintBoundary(child: _buildTerminalCliColorsCard(theme, tokens)),
      ],
      ),
    );
  }

  Widget _buildBackgroundTab(
    OpticalThemeData theme,
    ThemeTokens? tokens,
    WorkstationViewModel vm,
  ) {
    final hasWallpaperUri =
        tokens?.backgroundUri != null && tokens!.backgroundUri!.isNotEmpty;
    final oled =
        theme.pureBlack && vm.backdropMode != OpticalBackdropMode.wallpaper;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        RepaintBoundary(
          child: prism.LiquidGlassGroup(
            shared: _studioGlassGroup,
            child: OpticalSurfaceCard(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  _StudioLabel(
                    '工作站背景',
                style: (styles) => styles.titleSmall?.copyWith(
                  color: theme.text,
                  fontWeight: FontWeight.w700,
                ),
              ),
              const SizedBox(height: 10),
              GlassChoices<OpticalBackdropMode>(
                keyPrefix: 'backdrop_mode_',
                items: const [
                  (OpticalBackdropMode.tonal, '主题渐变'),
                  (OpticalBackdropMode.solid, '纯色'),
                  (OpticalBackdropMode.wallpaper, '自定义壁纸'),
                ],
                value: oled ? OpticalBackdropMode.solid : vm.backdropMode,
                refractionEnabled: _canRefractTabs,
                onChanged: (mode) async {
                  if (mode == OpticalBackdropMode.tonal && theme.pureBlack) {
                    await vm.setPureBlack(false);
                  }
                  if (mounted) vm.setBackdropMode(mode);
                },
              ),
              if (theme.pureBlack)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: _StudioLabel(
                    '选择主题渐变会关闭 OLED 纯黑模式。',
                    style: (styles) => styles.bodySmall,
                  ),
                ),
              const prism.Divider(height: 22),
              _StudioLabel(
                '背景图片',
                style: (styles) => styles.bodyMedium?.copyWith(
                  color: theme.text,
                  fontWeight: FontWeight.w600,
                ),
              ),
              const SizedBox(height: 4),
              _StudioLabel(
                hasWallpaperUri ? '已选择壁纸' : '从设备中选择一张图片',
                style: (styles) =>
                    styles.bodySmall?.copyWith(color: theme.textDim),
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: prism.FilledButton(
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
                      style: prism.ButtonStyle.from(
                        backgroundColor: theme.primary,
                        foregroundColor: theme.onPrimary,
                      ),
                      child: const Text('选择壁纸'),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: prism.TextButton(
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
              const prism.Divider(height: 22),
              _StudioSlider(
                sliderKey: const ValueKey('studio_scrim_slider'),
                label: '壁纸遮罩',
                semanticLabel: '壁纸对比保护压暗',
                decrease: '降低壁纸压暗',
                increase: '提高壁纸压暗',
                value: theme.terminalScrimAlpha.toDouble().clamp(64, 240),
                min: 64,
                max: 240,
                divisions: 22,
                buttonStep: 16,
                format: (v) => '${((v / 255.0) * 100).round()}%',
                onCommit: (v) => vm.setTerminalScrimAlpha(v.round()),
              ),
              _StudioSlider(
                sliderKey: const ValueKey('studio_blur_slider'),
                label: '背景柔化模糊',
                decrease: '减少背景模糊',
                increase: '增加背景模糊',
                value: vm.wallpaperBlurSigma,
                min: 0,
                max: 16,
                divisions: 32,
                buttonStep: 1,
                format: (v) => '${v.toStringAsFixed(1)} px',
                onCommit: (v) async => vm.setWallpaperBlurSigma(v),
              ),
            ],
          ),
        ),
        ),
        ),
        const SizedBox(height: 12),
        RepaintBoundary(
          child: StudioLivePreview(
            backdropMode: vm.backdropMode,
            wallpaperBlurSigma: vm.wallpaperBlurSigma,
            glassTier: vm.lowRamDevice
                ? OpticalGlassTier.solid
                : vm.requestedGlassTier,
            capped: vm.glassFrameBudgetDowngraded,
            gpuRefractionEnabled: vm.gpuRefractionEnabled,
            terminalTokens: tokens,
            previewWallpaperAsset: widget.previewWallpaperAsset,
          ),
        ),
      ],
    );
  }

  Widget _buildMaterialTab(
    OpticalThemeData theme,
    ThemeTokens? tokens,
    WorkstationViewModel vm,
  ) {
    final stored = tokens?.glassMode ?? GlassModeValue.always;
    // Older imported settings could pair 'auto' with 'ultra'. Reflect that
    // choice rather than labelling an actively refracting surface as frost.
    final glassMode =
        stored == GlassModeValue.auto &&
            vm.requestedGlassTier == OpticalGlassTier.full
        ? GlassModeValue.always
        : stored;
    final options = <(GlassModeValue, String, String)>[
      (GlassModeValue.off, '纯平面', 'studio_glass_solid'),
      (GlassModeValue.auto, '磨砂玻璃', 'studio_glass_light'),
      (GlassModeValue.always, '液态玻璃', 'studio_glass_full'),
    ];

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        RepaintBoundary(
          child: prism.LiquidGlassGroup(
            shared: _studioGlassGroup,
            child: OpticalSurfaceCard(
              emphasized: true,
              padding: const EdgeInsets.all(14),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  _StudioLabel(
                    '全局材质',
                style: (styles) => styles.titleMedium?.copyWith(
                  color: theme.text,
                  fontWeight: FontWeight.w700,
                ),
              ),
              const SizedBox(height: 12),
              // The three material modes keep the established persisted bridge
              // encoding: off/none, auto/standard, always/ultra.
              TravelingGlassTabs(
                refractionEnabled: _canRefractTabs,
                reduceMotion: vm.reduceMotion,
                labels: options.map((option) => option.$2).toList(),
                itemKeys: options.map((option) => ValueKey(option.$3)).toList(),
                selectedIndex: options.indexWhere(
                  (option) => option.$1 == glassMode,
                ),
                onSelected: (index) => vm.setGlassMode(options[index].$1),
              ),
              if (!vm.reduceTransparency &&
                  !vm.highContrast &&
                  !vm.lowRamDevice)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: _StudioLabel(
                    glassMode == GlassModeValue.off
                        ? '使用实色控件，关闭背景模糊与折射。'
                        : vm.requestedGlassTier == OpticalGlassTier.solid
                        ? '当前设备的保护策略仅支持纯平面。'
                        : vm.glassFrameBudgetDowngraded
                        ? '为保持流畅，暂用轻量透光材质，保留所选偏好。'
                        : glassMode == GlassModeValue.always
                        ? '边缘汇聚背景光，导航选区随手势伸缩。'
                        : '柔化背后的细节，让文字和图标更突出。',
                    style: (styles) =>
                        styles.bodySmall?.copyWith(color: theme.textDim),
                  ),
                ),
              if (vm.glassFrameBudgetDowngraded &&
                  vm.requestedGlassTier != OpticalGlassTier.solid &&
                  !vm.reduceTransparency &&
                  !vm.highContrast &&
                  !vm.lowRamDevice)
                prism.TextButton(
                  key: const ValueKey('studio_retry_glass'),
                  onPressed: () {
                    OrchestellaGlassHost.retryFrameBudget(context);
                    vm.clearGlassDeviceCapDowngrade();
                  },
                  child: const Text('重新启用玻璃并检测流畅度'),
                ),
              if (vm.reduceTransparency || vm.highContrast || vm.lowRamDevice)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: _StudioLabel(
                    '当前设备或无障碍设置要求使用不透明背景。',
                    style: (styles) =>
                        styles.labelSmall?.copyWith(color: theme.statusError),
                  ),
                ),
            ],
          ),
        ),
        ),
        ),
        const SizedBox(height: 12),

        RepaintBoundary(
          child: OpticalSurfaceCard(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
          child: Wrap(
            spacing: 12,
            runSpacing: 4,
            children: [
              prism.TextButton.icon(
                key: const ValueKey('theme_studio_import_btn'),
                onPressed: _handleImportJson,
                style: prism.ButtonStyle.from(
                  minimumSize: const Size(48, 48),
                  foregroundColor: theme.primaryOnSurface,
                ),
                icon: const OrchestellaIcon(
                  OrchestellaIconAssets.icOeImport,
                  size: 16,
                ),
                label: const Text('导入主题'),
              ),
              prism.TextButton.icon(
                key: const ValueKey('theme_studio_export_btn'),
                onPressed: _handleExportJson,
                style: prism.ButtonStyle.from(
                  minimumSize: const Size(48, 48),
                  foregroundColor: theme.primaryOnSurface,
                ),
                icon: const OrchestellaIcon(
                  OrchestellaIconAssets.icOeExport,
                  size: 16,
                ),
                label: const Text('导出主题'),
              ),
            ],
          ),
        ),
        ),
        const SizedBox(height: 12),
        // Global Optical & Motion Toggles (Ref-05 inspired)
        RepaintBoundary(
          child: OpticalSurfaceCard(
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
                          _StudioLabel(
                            '弹性动效',
                            style: (styles) => styles.bodyMedium?.copyWith(
                              color: theme.text,
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                          _StudioLabel(
                            '滑动导航、打开抽屉时使用弹性过渡',
                            style: (styles) => styles.labelSmall?.copyWith(
                              color: theme.textDim,
                            ),
                          ),
                        ],
                      ),
                    ),
                    SizedBox(
                      height: 48,
                      child: prism.Switch(
                        key: const ValueKey('studio_elastic_motion_switch'),
                        value: vm.elasticMotionEnabled,
                        onChanged: vm.setElasticMotionEnabled,
                      ),
                    ),
                  ],
                ),
              ),
              if (glassMode == GlassModeValue.always)
                const prism.Divider(height: 16),
              if (glassMode == GlassModeValue.always)
                MergeSemantics(
                  child: Row(
                    children: [
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            _StudioLabel(
                              '玻璃折射',
                              style: (styles) => styles.bodyMedium?.copyWith(
                                color: theme.text,
                                fontWeight: FontWeight.w600,
                              ),
                            ),
                            _StudioLabel(
                              '沿导航边缘和选区折射背景光',
                              style: (styles) => styles.labelSmall?.copyWith(
                                color: theme.textDim,
                              ),
                            ),
                          ],
                        ),
                      ),
                      SizedBox(
                        height: 48,
                        child: prism.Switch(
                          key: const ValueKey('studio_gpu_refraction_switch'),
                          value: vm.gpuRefractionEnabled,
                          onChanged: vm.setGpuRefractionEnabled,
                        ),
                      ),
                    ],
                  ),
                ),
            ],
          ),
        ),
        ),
        const SizedBox(height: 14),

        const _SectionHeading(title: '实时预览', trailing: '工作站 · 交互控件 · 终端'),
        const SizedBox(height: 8),
        RepaintBoundary(
          child: StudioLivePreview(
            backdropMode: vm.backdropMode,
            wallpaperBlurSigma: vm.wallpaperBlurSigma,
            glassTier: vm.lowRamDevice
                ? OpticalGlassTier.solid
                : vm.requestedGlassTier,
            capped: vm.glassFrameBudgetDowngraded,
            gpuRefractionEnabled: vm.gpuRefractionEnabled,
            terminalTokens: tokens,
            previewWallpaperAsset: widget.previewWallpaperAsset,
          ),
        ),
      ],
    );
  }
}

// Listen to Material's interpolating text styles at the label, not the
// enclosing preset list, card or preview. Colors still follow OpticalTheme,
// and locale, typography, scaling and accessibility still come from context.
class _StudioLabel extends StatelessWidget {
  const _StudioLabel(this.text, {required this.style, this.softWrap});

  final String text;
  final TextStyle? Function(TextTheme) style;
  final bool? softWrap;

  @override
  Widget build(BuildContext context) =>
      Text(text, style: style(Theme.of(context).textTheme), softWrap: softWrap);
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
            child: _StudioLabel(
              title,
              style: (styles) => styles.labelLarge?.copyWith(
                color: theme.text,
                fontWeight: FontWeight.w700,
              ),
            ),
          ),
          if (trailing != null)
            _StudioLabel(
              trailing!,
              style: (styles) =>
                  styles.labelSmall?.copyWith(color: theme.textDim),
            ),
        ],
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
    this.telemetryGlow = false,
    this.semanticsZh,
    this.semanticsEn,
  });

  final int argb;
  final bool selected;
  final VoidCallback? onPressed;
  final bool telemetryGlow;
  final String? semanticsZh;
  final String? semanticsEn;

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
    final hex = (argb & 0xffffff)
        .toRadixString(16)
        .padLeft(6, '0')
        .toUpperCase();
    final chinese =
        View.of(context).platformDispatcher.locale.languageCode == 'zh';
    final name = _names[argb] ?? ('自定义颜色', 'Custom color');
    final prefixZh = semanticsZh ?? (telemetryGlow ? '遥测发光色' : '强调色');
    final prefixEn = semanticsEn ?? (telemetryGlow ? 'Telemetry glow' : 'Accent color');
    final label = chinese
        ? '$prefixZh，${name.$1}，#$hex'
        : '$prefixEn, ${name.$2}, #$hex';
    return prism.IconButton(
      isSelected: selected,
      onPressed: onPressed,
      iconSize: 36,
      style: prism.ButtonStyle.from(
        padding: EdgeInsets.zero,
        fixedSize: const Size.square(48),
        minimumSize: const Size.square(48),
      ),
      icon: Semantics(
        label: label,
        // Prism only marks the positive state. Announce an unselected
        // swatch as such too, on the same native button semantics node.
        selected: selected ? null : false,
        excludeSemantics: true,
        child: Container(
          width: 36,
          height: 36,
          decoration: BoxDecoration(
            color: color,
            shape: BoxShape.circle,
            boxShadow: selected && !OpticalTheme.plainSurfacesOf(context)
                ? [
                    BoxShadow(
                      color: color.withValues(alpha: .40),
                      blurRadius: 12,
                    ),
                  ]
                : null,
            border: Border.all(
              color: selected ? theme.text : theme.controlBorder,
              width: selected ? 2.5 : 1,
            ),
          ),
          child: selected
              ? Icon(
                  Icons.check_rounded,
                  size: 19,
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

class _MascotFeaturedCard extends StatelessWidget {
  const _MascotFeaturedCard({
    required this.group,
    required this.selected,
    required this.onTap,
  });

  final ThemePresetGroup group;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return OpticalSurfaceCard(
      emphasized: selected,
      heroHighlight: selected,
      padding: EdgeInsets.zero,
      child: prism.PressSurface(
        key: const ValueKey('preset_family_mascot'),
        selected: selected,
        fill: Colors.transparent,
        onPressed: onTap,
        shape: prism.AppShape.all(theme.cardCornerRadius),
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
                  cacheWidth: (58 * MediaQuery.devicePixelRatioOf(context))
                      .round()
                      .clamp(58, 512),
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
                          child: _StudioLabel(
                            group.title,
                            style: (styles) => styles.titleSmall?.copyWith(
                              color: theme.text,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                        ),
                        if (selected)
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
                    _StudioLabel(
                      '浅色与深色各有一套淡紫配色',
                      style: (styles) =>
                          styles.bodySmall?.copyWith(color: theme.textDim),
                    ),
                    const SizedBox(height: 8),
                    _PaletteStripBar(colors: group.theme.stripColors),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _PresetFamilyCard extends StatelessWidget {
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
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return prism.PressSurface(
      shape: prism.AppShape.all(theme.cardCornerRadius),
      fill: selected ? theme.primaryContainer : theme.surface,
      selected: selected,
      onPressed: onTap,
      side: OpticalTheme.plainSurfacesOf(context)
          ? BorderSide(color: theme.controlBorder)
          : BorderSide.none,
      padding: const EdgeInsets.all(12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              Expanded(
                child: _StudioLabel(
                  group.title,
                  style: (styles) => styles.labelMedium?.copyWith(
                    color: selected ? theme.primaryOnContainer : theme.text,
                    fontSize: 13,
                    fontWeight: selected ? FontWeight.w700 : FontWeight.w600,
                  ),
                  softWrap: true,
                ),
              ),
              if (selected)
                Icon(
                  Icons.check_circle_rounded,
                  size: 16,
                  color: theme.primaryOnContainer,
                ),
            ],
          ),
          const SizedBox(height: 8),
          _PaletteStripBar(colors: group.theme.stripColors),
        ],
      ),
    );
  }
}

class _PaletteStripBar extends StatelessWidget {
  const _PaletteStripBar({required this.colors});

  final List<Color> colors;

  @override
  Widget build(BuildContext context) {
    return ClipRRect(
      borderRadius: BorderRadius.circular(10),
      child: SizedBox(
        height: 18,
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

class _CustomSlotRow extends StatelessWidget {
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
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final slot = this.slot;
    final configured = slot != null;
    final primaryAction = prism.PressSurface(
      selected: selected,
      shape: theme.roundedActionShape,
      fill: Colors.transparent,
      onPressed: configured ? onApply : onEdit,
      minimum: const BoxConstraints(minHeight: 48),
      padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 6),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          Wrap(
            spacing: 6,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              _StudioLabel(
                slot?.name ?? '自定义槽位 ${slotIndex + 1}（未配置）',
                style: (styles) => styles.bodyMedium?.copyWith(
                  color: configured ? theme.text : theme.textDim,
                  fontWeight: FontWeight.w600,
                ),
              ),
              if (selected)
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
    );
    final trailingActions = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 48, minWidth: 48),
          child: prism.TextButton(
            key: ValueKey('custom_slot_edit_$slotIndex'),
            onPressed: onEdit,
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
            child: prism.IconButton(
              tooltip: '清空槽位',
              onPressed: onClear,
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
    return prism.AlertDialog(
      title: '导入主题参数（JSON）',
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
            key: const ValueKey('theme_import_confirm_btn'),
            onPressed: () => Navigator.of(context).pop(_controller.text),
            style: prism.ButtonStyle.from(
              backgroundColor: theme.primary,
              foregroundColor: theme.onPrimary,
            ),
            child: const Text('校验并导入'),
          ),
        ),
      ],
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 360),
        child: prism.TextField(
          key: const ValueKey('theme_import_json_field'),
          controller: _controller,
          maxLines: 6,
          style: TextStyle(
            fontFamily: 'monospace',
            fontSize: 12,
            color: theme.text,
          ),
          decoration: prism.InputDecoration(
            hintText: '{"schemaVersion":1,"theme_id":"mascot-dark",...}',
            hintStyle: TextStyle(color: theme.textDim),
            filled: true,
            fillColor: theme.surfaceRaised,
          ),
        ),
      ),
    );
  }
}

/// Moving the lens must not publish a new Android workspace snapshot on
/// every notch. Keep the thumb, caption and spoken units in one local draft.
class _StudioSlider extends StatefulWidget {
  const _StudioSlider({
    required this.label,
    this.semanticLabel,
    required this.decrease,
    required this.increase,
    required this.sliderKey,
    required this.value,
    required this.min,
    required this.max,
    required this.divisions,
    required this.buttonStep,
    required this.format,
    required this.onCommit,
  });

  final String label, decrease, increase;
  final String? semanticLabel;
  final Key sliderKey;
  final double value, min, max, buttonStep;
  final int divisions;
  final String Function(double) format;
  final Future<void> Function(double) onCommit;

  @override
  State<_StudioSlider> createState() => _StudioSliderState();
}

class _StudioSliderState extends State<_StudioSlider> {
  final _draft = ValueNotifier<double?>(null);
  double? _pending;
  int _revision = 0;
  final _pointers = <int>{};
  bool _cancelled = false;

  double get _saved => _pending ?? widget.value;
  double get _step => (widget.max - widget.min) / widget.divisions;
  double _snap(double value) =>
      widget.min + ((value - widget.min) / _step).round() * _step;

  @override
  void dispose() {
    _draft.dispose();
    super.dispose();
  }

  void _preview(double value) {
    if (!_cancelled) _draft.value = value;
  }

  void _discard() => _draft.value = null;

  void _release(PointerEvent event) {
    _pointers.remove(event.pointer);
    if (event is PointerCancelEvent) {
      _cancelled = true;
      _discard();
    }
    if (_pointers.isEmpty && _cancelled) {
      // Keep the guard through Prism's synchronous gesture dispatch.
      scheduleMicrotask(() => _cancelled = false);
    }
  }

  void _end(double value) {
    // Prism 0.1.3 also calls onChangeEnd on tap/drag cancellation. A
    // vertical scroll or a tap losing to a drag ends with a finger still
    // down; a system cancellation has no up. Neither is a commit.
    if (_pointers.isNotEmpty || _cancelled) {
      _discard();
      return;
    }
    _commit(_snap(value));
  }

  Future<void> _commit(double next) async {
    final value = next.clamp(widget.min, widget.max);
    if (value == _saved) {
      _discard();
      return;
    }
    final revision = ++_revision;
    _discard();
    setState(() => _pending = value);
    try {
      await widget.onCommit(value);
    } finally {
      // An earlier Android response must not snap a newer gesture back.
      if (mounted && revision == _revision) setState(() => _pending = null);
    }
  }

  Widget _buildTrack(BuildContext context, double? draft, Widget? child) {
    final value = draft == null ? _saved : _snap(draft);
    final next = (value + _step).clamp(widget.min, widget.max);
    final previous = (value - _step).clamp(widget.min, widget.max);
    final text = widget.format(value);
    return Semantics(
      label: widget.semanticLabel ?? widget.label,
      slider: true,
      enabled: true,
      excludeSemantics: true,
      value: text,
      increasedValue: widget.format(next),
      decreasedValue: widget.format(previous),
      onIncrease: () => _commit(next),
      onDecrease: () => _commit(previous),
      child: Listener(
        onPointerDown: (event) {
          _pointers.add(event.pointer);
          if (_pointers.length > 1) {
            _cancelled = true;
            _discard();
          }
        },
        onPointerUp: _release,
        onPointerCancel: _release,
        child: IntensitySlider(
          sliderKey: widget.sliderKey,
          label: text,
          value: draft ?? value,
          min: widget.min,
          max: widget.max,
          // Only the moving lens gets substeps. A 22-stop rail would
          // otherwise jump ~10 dp at once. Keep Prism's floating label,
          // full keyboard steps, spoken values and Android units intact.
          divisions: draft != null && _pointers.isNotEmpty
              ? widget.divisions * 32
              : widget.divisions,
          onChanged: _preview,
          onChangeEnd: _end,
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final value = _saved;
    return RepaintBoundary(
      child: Column(
        children: [
          Row(
            children: [
              Expanded(
                child: _StudioLabel(
                  widget.label,
                  style: (styles) => styles.bodyMedium?.copyWith(
                    color: theme.text,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
              ValueListenableBuilder(
                valueListenable: _draft,
                builder: (context, draft, _) => _StudioLabel(
                  widget.format(draft == null ? value : _snap(draft)),
                  style: (styles) => styles.labelLarge?.copyWith(
                    color: theme.primaryOnSurface,
                    fontFeatures: const [FontFeature.tabularFigures()],
                  ),
                ),
              ),
            ],
          ),
          Row(
            children: [
              SizedBox.square(
                dimension: 48,
                child: GlassStepButton(
                  tooltip: widget.decrease,
                  onPressed: value > widget.min
                      ? () => _commit(value - widget.buttonStep)
                      : null,
                  icon: const Icon(Icons.remove_rounded),
                ),
              ),
              Expanded(
                child: ValueListenableBuilder(
                  valueListenable: _draft,
                  builder: _buildTrack,
                ),
              ),
              SizedBox.square(
                dimension: 48,
                child: GlassStepButton(
                  tooltip: widget.increase,
                  onPressed: value < widget.max
                      ? () => _commit(value + widget.buttonStep)
                      : null,
                  icon: const Icon(Icons.add_rounded),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}
