import 'package:material_ui/material_ui.dart';

import '../../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../../core/glass/optical_glass_host.dart';
import '../../../core/glass/optical_glass_tier.dart';
import '../../../core/icons/orchestella_icon_assets.g.dart';
import '../../../core/icons/orchestella_icons.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';

/// Inline live interactive preview for the Theme & Material Studio (combining
/// Ref-05 interactive controls + Orchestella HomePreview & TerminalPalette).
///
/// Uses the EXACT SAME [OpticalThemeData], [OpticalWorkbenchBackdrop],
/// [OpticalSurfaceCard], and [OpticalGlassPane] as the live Workstation screen.
class StudioLivePreview extends StatefulWidget {
  const StudioLivePreview({
    super.key,
    required this.backdropMode,
    required this.wallpaperBlurSigma,
    required this.glassTier,
    required this.gpuRefractionEnabled,
    required this.cursorBlink,
    this.previewWallpaperAsset,
  });

  final OpticalBackdropMode backdropMode;
  final double wallpaperBlurSigma;
  final OpticalGlassTier glassTier;
  final bool gpuRefractionEnabled;
  final bool cursorBlink;
  final String? previewWallpaperAsset;

  @override
  State<StudioLivePreview> createState() => _StudioLivePreviewState();
}

class _StudioLivePreviewState extends State<StudioLivePreview> {
  bool _sampleSwitch = true;
  double _sampleSlider = 0.54;
  int _samplePressCount = 0;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final supportingInk = OpticalSurfaceCard.inkOnCard(
      context,
      theme.textDim,
      hero: true,
    );
    final percentText = '${(_sampleSlider * 100).round()}%';

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        // This miniature depicts a session; it must not announce fake buttons.
        Semantics(
          label: '工作站外观预览：运行中的 Ubuntu，主操作为续接终端',
          image: true,
          child: ExcludeSemantics(
            child: ClipRRect(
              key: const ValueKey('studio_workstation_mini_preview'),
              borderRadius: BorderRadius.circular(theme.cornerRadius),
              child: DecoratedBox(
                decoration: BoxDecoration(
                  border: Border.all(color: theme.rimBorder),
                  borderRadius: BorderRadius.circular(theme.cornerRadius),
                ),
                child: Stack(
                  children: [
                    Positioned.fill(
                      child: OpticalWorkbenchBackdrop(
                        mode: widget.backdropMode,
                        wallpaperBlurSigma: widget.wallpaperBlurSigma,
                        previewWallpaperAsset:
                            widget.previewWallpaperAsset ??
                            (widget.backdropMode ==
                                    OpticalBackdropMode.wallpaper
                                ? OrchestellaIconAssets.mascotOriginal
                                : null),
                      ),
                    ),
                    Padding(
                      padding: const EdgeInsets.all(12),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          OpticalSurfaceCard(
                            emphasized: true,
                            heroHighlight: true,
                            hasBackdropArtwork:
                                widget.backdropMode ==
                                OpticalBackdropMode.wallpaper,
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
                                      iconSize: 17,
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
                                        color: theme.primary,
                                        borderRadius: BorderRadius.circular(10),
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
                                                color: theme.onPrimary,
                                                fontWeight: FontWeight.w700,
                                              ),
                                        ),
                                      ),
                                    ),
                                    Text(
                                      '停止',
                                      style: Theme.of(context)
                                          .textTheme
                                          .labelSmall
                                          ?.copyWith(color: supportingInk),
                                    ),
                                    OrchestellaIcon(
                                      OrchestellaIconAssets.icSymInfo,
                                      size: 16,
                                      color: theme.textDim,
                                    ),
                                  ],
                                ),
                              ],
                            ),
                          ),
                          const SizedBox(height: 8),
                          Center(
                            child: OpticalGlassPane(
                              tierOverride: widget.glassTier,
                              refractionStrength: widget.gpuRefractionEnabled
                                  ? 10.0
                                  : 0.0,
                              borderRadius: BorderRadius.circular(18),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 12,
                                vertical: 6,
                              ),
                              child: Wrap(
                                spacing: 12,
                                crossAxisAlignment: WrapCrossAlignment.center,
                                children: [
                                  Text(
                                    '工作站',
                                    style: Theme.of(context)
                                        .textTheme
                                        .labelSmall
                                        ?.copyWith(
                                          color: OpticalThemeData.legibleOn(
                                            theme.primary,
                                            theme.surfaceFloating,
                                          ),
                                        ),
                                  ),
                                  OrchestellaIcon(
                                    OrchestellaIconAssets.icSymStorage,
                                    size: 14,
                                    color: theme.textDim,
                                  ),
                                  OrchestellaIcon(
                                    OrchestellaIconAssets.icSymMemory,
                                    size: 14,
                                    color: theme.textDim,
                                  ),
                                  OrchestellaIcon(
                                    OrchestellaIconAssets.icOePalette,
                                    size: 14,
                                    color: theme.textDim,
                                  ),
                                ],
                              ),
                            ),
                          ),
                        ],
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
        OpticalSurfaceCard(
          key: const ValueKey('studio_interactive_controls_preview'),
          borderRadius: (theme.cornerRadius - 2).clamp(10, 22),
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '交互预览',
                style: Theme.of(context).textTheme.labelMedium?.copyWith(
                  color: theme.textDim,
                  fontWeight: FontWeight.w600,
                ),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 10,
                runSpacing: 8,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton(
                      key: const ValueKey('studio_preview_button'),
                      onPressed: () {
                        setState(() => _samplePressCount++);
                      },
                      style: OutlinedButton.styleFrom(
                        foregroundColor: theme.text,
                        backgroundColor: theme.surfaceRaised,
                        side: BorderSide(color: theme.rimBorder),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(14),
                        ),
                      ),
                      child: Text(
                        _samplePressCount == 0
                            ? '按钮'
                            : '按钮 · $_samplePressCount',
                      ),
                    ),
                  ),
                  Semantics(
                    label: '示例开关',
                    child: Switch(
                      key: const ValueKey('studio_preview_switch'),
                      value: _sampleSwitch,
                      onChanged: (v) => setState(() => _sampleSwitch = v),
                    ),
                  ),
                  SizedBox(
                    width: 150,
                    child: Semantics(
                      label: '示例滑动条',
                      child: Slider(
                        key: const ValueKey('studio_preview_slider'),
                        value: _sampleSlider,
                        divisions: 20,
                        semanticFormatterCallback: (v) => '${(v * 100).round()}%',
                        onChanged: (v) => setState(() => _sampleSlider = v),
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
            ],
          ),
        ),
        const SizedBox(height: 12),

        // 3. Authentic 16-Color Terminal Palette Preview
        Container(
          key: const ValueKey('studio_terminal_palette_preview'),
          decoration: BoxDecoration(
            color: theme.terminalBg,
            borderRadius: BorderRadius.circular(
              (theme.cornerRadius - 2).clamp(10, 22),
            ),
            border: Border.all(color: theme.rimBorder, width: 1),
          ),
          padding: const EdgeInsets.all(14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  OrchestellaIcon(
                    OrchestellaIconAssets.icSymTerminal,
                    size: 14,
                    color: theme.ansiColors[6],
                  ),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(
                      '终端配色预览 · 16 色 ANSI',
                      style: Theme.of(context).textTheme.labelSmall?.copyWith(
                        color: theme.terminalFg.withValues(alpha: 0.80),
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                  Text(
                    widget.cursorBlink ? '光标闪烁' : '常亮光标',
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                      color: theme.ansiColors[2],
                      fontSize: 10.5,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              Text.rich(
                TextSpan(
                  style: TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 12,
                    height: 1.4,
                    color: theme.terminalFg,
                  ),
                  children: [
                    TextSpan(
                      text: 'ubuntu@orchestella',
                      style: TextStyle(
                        color: theme.ansiColors[2],
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                    const TextSpan(text: ':'),
                    TextSpan(
                      text: '~/workspace',
                      style: TextStyle(color: theme.ansiColors[4]),
                    ),
                    const TextSpan(text: r'$ uname -sr'),
                    const TextSpan(text: '\nLinux 6.12.0-uml-arm64  '),
                    TextSpan(
                      text: 'OK',
                      style: TextStyle(
                        color: theme.ansiColors[10],
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                    TextSpan(
                      text: ' ▌',
                      style: TextStyle(
                        color: OpticalThemeData.legibleOn(
                          theme.primary,
                          theme.terminalBg,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 10),
              Row(
                children: [
                  for (var i = 0; i < 8 && i < theme.ansiColors.length; i++)
                    Expanded(
                      child: Container(
                        height: 8,
                        margin: EdgeInsets.only(right: i == 7 ? 0 : 3),
                        decoration: BoxDecoration(
                          color: theme.ansiColors[i],
                          borderRadius: BorderRadius.circular(3),
                        ),
                      ),
                    ),
                ],
              ),
              const SizedBox(height: 3),
              Row(
                children: [
                  for (var i = 8; i < 16 && i < theme.ansiColors.length; i++)
                    Expanded(
                      child: Container(
                        height: 8,
                        margin: EdgeInsets.only(right: i == 15 ? 0 : 3),
                        decoration: BoxDecoration(
                          color: theme.ansiColors[i],
                          borderRadius: BorderRadius.circular(3),
                        ),
                      ),
                    ),
                ],
              ),
            ],
          ),
        ),
      ],
    );
  }
}
