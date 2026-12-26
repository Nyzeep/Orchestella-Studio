import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../core/backdrop/workbench_backdrop.dart';
import '../../../core/glass/prism_controls.dart';
import '../../../core/glass/optical_glass_host.dart';
import '../../../core/glass/optical_glass_tier.dart';
import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/overlays/optical_overlays.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../workstation/widgets/floating_glass_dock.dart';
import 'studio_terminal_preview.dart';

/// Inline live interactive preview for the Theme & Material Studio (combining
/// Ref-05 interactive controls + Orchestella HomePreview & TerminalPalette).
///
/// Uses the EXACT SAME [OpticalThemeData], [OpticalWorkbenchBackdrop],
/// [OpticalSurfaceCard], and [FloatingGlassDock] as the live Workstation screen.
class StudioLivePreview extends StatelessWidget {
  const StudioLivePreview({
    super.key,
    required this.backdropMode,
    required this.wallpaperBlurSigma,
    required this.glassTier,
    required this.gpuRefractionEnabled,
    this.terminalTokens,
    this.capped = false,
    this.previewWallpaperAsset,
  });

  final OpticalBackdropMode backdropMode;
  final double wallpaperBlurSigma;
  final OpticalGlassTier glassTier;
  final bool gpuRefractionEnabled;
  final ThemeTokens? terminalTokens;
  final bool capped;
  final String? previewWallpaperAsset;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final supportingInk = OpticalSurfaceCard.inkOnCard(
      context,
      theme.textDim,
      hero: true,
    );

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        ClipRRect(
          key: const ValueKey('studio_workstation_mini_preview'),
          borderRadius: BorderRadius.circular(theme.cardCornerRadius),
          child: DecoratedBox(
            decoration: BoxDecoration(
              border: glassTier == OpticalGlassTier.solid
                  ? null
                  : Border.all(color: theme.rimBorder),
              borderRadius: BorderRadius.circular(theme.cardCornerRadius),
            ),
            child: _PreviewGlass(
              key: ValueKey((glassTier, capped)),
              tier: glassTier,
              capped: capped,
              field: OpticalWorkbenchBackdrop(
                mode: backdropMode,
                wallpaperBlurSigma: wallpaperBlurSigma,
                previewWallpaperAsset:
                    previewWallpaperAsset ??
                    (backdropMode == OpticalBackdropMode.wallpaper
                        ? OrchestellaIconAssets.mascotOriginal
                        : null),
              ),
              chrome: Padding(
                // Match the real desk padding without changing the shared
                // dock frame's own insets.
                padding: const EdgeInsets.symmetric(vertical: 12),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    // The mock session must not announce fake actions.
                    Semantics(
                      label: '工作站外观预览：运行中的 Ubuntu，主操作为续接终端',
                      image: true,
                      excludeSemantics: true,
                      child: Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 12),
                        child: OpticalSurfaceCard(
                          emphasized: true,
                          heroHighlight: true,
                          hasBackdropArtwork:
                              backdropMode == OpticalBackdropMode.wallpaper,
                          padding: const EdgeInsets.all(12),
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                'UML · 运行中',
                                style: Theme.of(context).textTheme.labelSmall
                                    ?.copyWith(color: supportingInk),
                              ),
                              const SizedBox(height: 5),
                              Row(
                                children: [
                                  const DistroEmblemBadge(
                                    distroId: 'ubuntu',
                                    boxSize: 30,
                                    iconSize: 24,
                                  ),
                                  const SizedBox(width: 8),
                                  Expanded(
                                    child: Text(
                                      'Ubuntu 24.04 LTS',
                                      style: Theme.of(context)
                                          .textTheme
                                          .titleSmall
                                          ?.copyWith(
                                            color: theme.text,
                                            fontWeight: FontWeight.w700,
                                          ),
                                    ),
                                  ),
                                ],
                              ),
                              const SizedBox(height: 10),
                              Wrap(
                                spacing: 10,
                                runSpacing: 6,
                                crossAxisAlignment: WrapCrossAlignment.center,
                                children: [
                                  DecoratedBox(
                                    decoration: BoxDecoration(
                                      color: theme.signal,
                                      borderRadius: BorderRadius.circular(
                                        theme.cornerRadius * .6,
                                      ),
                                    ),
                                    child: Padding(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 10,
                                        vertical: 6,
                                      ),
                                      child: Text(
                                        '续接原生终端',
                                        style: Theme.of(context)
                                            .textTheme
                                            .labelMedium
                                            ?.copyWith(
                                              color: theme.signalInk,
                                              fontWeight: FontWeight.w600,
                                            ),
                                      ),
                                    ),
                                  ),
                                  DecoratedBox(
                                    decoration: BoxDecoration(
                                      borderRadius: BorderRadius.circular(
                                        theme.cornerRadius * .6,
                                      ),
                                      color: theme.grip,
                                    ),
                                    child: Padding(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 10,
                                        vertical: 6,
                                      ),
                                      child: Row(
                                        mainAxisSize: MainAxisSize.min,
                                        spacing: 5,
                                        children: [
                                          OrchestellaIcon(
                                            OrchestellaIconAssets.icSymInfo,
                                            size: 14,
                                            color: theme.gripInk,
                                          ),
                                          Text(
                                            '详情',
                                            style: Theme.of(context)
                                                .textTheme
                                                .labelSmall
                                                ?.copyWith(
                                                  color: theme.gripInk,
                                                ),
                                          ),
                                        ],
                                      ),
                                    ),
                                  ),
                                ],
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(height: 8),
                    Semantics(
                      container: true,
                      explicitChildNodes: true,
                      label: '导航效果预览，不会切换页面',
                      // This is an embedded viewport. Leave room for Prism's
                      // spring and rim, not the phone's system-bar inset.
                      child: MediaQuery.removePadding(
                        context: context,
                        removeBottom: true,
                        child: Padding(
                          padding: const EdgeInsets.symmetric(horizontal: 16),
                          child: Center(
                            child: _PreviewDock(
                              tier: glassTier,
                              refraction: gpuRefractionEnabled,
                            ),
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
        const SizedBox(height: 12),

        // 2. Ref-05 Inspired Interactive Controls Preview
        const _InteractivePreview(),
        const SizedBox(height: 12),

        StudioTerminalPreview(tokens: terminalTokens, glassTier: glassTier),
      ],
    );
  }
}

// Exercise the same gestures, optics and accessibility as the main dock.
// The selection belongs here, never to the user's workspace or preferences.
class _PreviewDock extends StatefulWidget {
  const _PreviewDock({required this.tier, required this.refraction});

  final OpticalGlassTier tier;
  final bool refraction;

  @override
  State<_PreviewDock> createState() => _PreviewDockState();
}

class _PreviewDockState extends State<_PreviewDock> {
  String _selected = kWorkstationDockItems.first.keyId;

  @override
  Widget build(BuildContext context) => FloatingGlassDock(
    activeKey: _selected,
    onSelect: (key) => setState(() => _selected = key),
    tierOverride: widget.tier,
    gpuRefractionEnabled: widget.refraction,
    reduceMotion: OpticalTheme.motionOff(context),
  );
}

// An isolated tier policy only. The workspace owns the sole Prism host.
class _PreviewGlass extends StatefulWidget {
  const _PreviewGlass({
    required super.key,
    required this.tier,
    required this.capped,
    required this.field,
    required this.chrome,
  });
  final OpticalGlassTier tier;
  final bool capped;
  final Widget field;
  final Widget chrome;

  @override
  State<_PreviewGlass> createState() => _PreviewGlassState();
}

class _PreviewGlassState extends State<_PreviewGlass> {
  late final _sample = OrchestellaGlassHostController(
    requestedTier: widget.tier,
    initialFrameBudgetDowngraded: widget.capped,
  );
  @override
  void dispose() {
    _sample.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => OrchestellaGlassHost(
    controller: _sample,
    autoAttachFrameMetrics: false,
    reduceTransparency: OpticalTheme.plainSurfacesOf(context),
    sizeToOverlay: true,
    backdrop: widget.field,
    overlay: widget.chrome,
  );
}

// Dragging the sample slider must not rebuild the workstation's glass,
// wallpaper or terminal palette. All three still inherit live theme changes.
class _InteractivePreview extends StatefulWidget {
  const _InteractivePreview();

  @override
  State<_InteractivePreview> createState() => _InteractivePreviewState();
}

class _InteractivePreviewState extends State<_InteractivePreview> {
  static const _initialSwitch = true;
  static const _initialSlider = 0.54;
  bool _sampleSwitch = _initialSwitch;
  double _sampleSlider = _initialSlider;
  bool? _resetConfirmed;

  Future<void> _previewReset() async {
    final result = await OpticalConfirmDialog.show(
      context,
      title: '重置示例控件？',
      message: '开关和滑块将恢复到初始状态。此操作只影响预览，不会更改主题设置。',
      confirmLabel: '重置',
    );
    if (!mounted) return;
    final confirmed = result != null;
    setState(() {
      _resetConfirmed = confirmed;
      if (confirmed) {
        _sampleSwitch = _initialSwitch;
        _sampleSlider = _initialSlider;
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final percentText = '${(_sampleSlider * 100).round()}%';
    return OpticalSurfaceCard(
      key: const ValueKey('studio_interactive_controls_preview'),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            '交互预览',
            style: Theme.of(context).textTheme.labelMedium
                ?.copyWith(color: theme.textDim, fontWeight: FontWeight.w600),
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 10,
            runSpacing: 8,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 48),
                child: prism.TextButton(
                  key: const ValueKey('studio_preview_button'),
                  onPressed: _previewReset,
                  style: prism.ButtonStyle.from(
                    foregroundColor: theme.text,
                    backgroundColor: theme.surfaceRaised,
                    shape: theme.roundedActionShape,
                  ),
                  child: const Text(
                    '重置示例',
                    style: TextStyle(fontWeight: FontWeight.w700),
                  ),
                ),
              ),
              SizedBox(
                height: 48,
                child: prism.Switch(
                  semanticLabel: '示例开关',
                  key: const ValueKey('studio_preview_switch'),
                  value: _sampleSwitch,
                  onChanged: (v) => setState(() {
                    _sampleSwitch = v;
                    _resetConfirmed = null;
                  }),
                ),
              ),
              SizedBox(
                width: 150,
                height: 48,
                child: Semantics(
                  label: '示例滑动条',
                  child: IntensitySlider(
                    sliderKey: const ValueKey('studio_preview_slider'),
                    value: _sampleSlider,
                    divisions: 20,
                    label: percentText,
                    onChanged: (v) => setState(() {
                      _sampleSlider = v;
                      _resetConfirmed = null;
                    }),
                  ),
                ),
              ),
              Text(
                percentText,
                style: Theme.of(context).textTheme.labelMedium?.copyWith(
                  color: theme.text,
                  fontFeatures: const [FontFeature.tabularFigures()],
                ),
              ),
            ],
          ),
          if (_resetConfirmed case final confirmed?) ...[
            const SizedBox(height: 8),
            Semantics(
              liveRegion: true,
              child: Text(
                confirmed ? '示例已重置' : '已取消，保留当前示例',
                style: Theme.of(context).textTheme.labelMedium
                    ?.copyWith(color: theme.textDim),
              ),
            ),
          ],
        ],
      ),
    );
  }
}
