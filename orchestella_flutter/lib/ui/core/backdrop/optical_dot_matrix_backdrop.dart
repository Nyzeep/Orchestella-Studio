import 'dart:io';
import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';

import '../theme/optical_tokens.dart';

/// Backdrop visual style selectable in the Theme & Material Studio.
enum OpticalBackdropMode { tonal, solid, wallpaper }

/// Static tonal field or user wallpaper, isolated in a [RepaintBoundary].
/// Keep the existing import path for other Flutter features.
class OpticalWorkbenchBackdrop extends StatelessWidget {
  const OpticalWorkbenchBackdrop({
    super.key,
    this.mode = OpticalBackdropMode.tonal,
    this.wallpaperBlurSigma = 0.0,
    this.previewWallpaperAsset,
  });

  final OpticalBackdropMode mode;
  final double wallpaperBlurSigma;

  /// Optional bundled image asset used for Theme Studio wallpaper preview / tests
  /// when no Android SAF file is picked yet.
  final String? previewWallpaperAsset;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final filePath = theme.backgroundFilePath;
    final plain = OpticalTheme.plainSurfacesOf(context);
    final showWallpaper = mode == OpticalBackdropMode.wallpaper && !plain;
    final hasRealFile =
        showWallpaper &&
        filePath != null &&
        filePath.isNotEmpty &&
        File(filePath).existsSync();

    Widget? wallpaperLayer;
    if (showWallpaper) {
      Widget? imageWidget;
      if (hasRealFile) {
        imageWidget = Image.file(
          File(filePath),
          fit: BoxFit.cover,
          width: double.infinity,
          height: double.infinity,
          errorBuilder: (_, _, _) => const SizedBox.shrink(),
        );
      } else if (previewWallpaperAsset != null) {
        imageWidget = Image.asset(
          previewWallpaperAsset!,
          fit: BoxFit.cover,
          width: double.infinity,
          height: double.infinity,
        );
      }
      if (imageWidget != null) {
        if (wallpaperBlurSigma > 0.2) {
          imageWidget = ImageFiltered(
            imageFilter: ui.ImageFilter.blur(
              sigmaX: wallpaperBlurSigma,
              sigmaY: wallpaperBlurSigma,
            ),
            child: imageWidget,
          );
        }
        // Adaptive contrast scrim ensures >= 4.5:1 legibility even over bright wallpapers.
        final scrimAlpha = (theme.terminalScrimAlpha / 255.0).clamp(0.32, 0.88);
        wallpaperLayer = Stack(
          fit: StackFit.expand,
          children: [
            imageWidget,
            ColoredBox(color: theme.background.withValues(alpha: scrimAlpha)),
          ],
        );
      }
    }

    return RepaintBoundary(
      child: Stack(
        fit: StackFit.expand,
        children: [
          ColoredBox(color: theme.background),
          ?wallpaperLayer,
          if (mode == OpticalBackdropMode.tonal && !plain && !theme.pureBlack)
            Align(
              alignment: Alignment.topCenter,
              child: FractionallySizedBox(
                widthFactor: 1,
                heightFactor: 0.36,
                child: DecoratedBox(
                  key: const ValueKey('optical_tonal_light'),
                  decoration: BoxDecoration(
                    gradient: RadialGradient(
                      // Radius is measured against the shorter extent. The
                      // last stop is clear before the local field ends.
                      center: const Alignment(0.78, -1.0),
                      radius: 0.9,
                      colors: [
                        theme.primary.withValues(
                          alpha: theme.isDark ? 0.065 : 0.055,
                        ),
                        theme.primary.withValues(alpha: 0),
                      ],
                    ),
                  ),
                  child: const SizedBox.expand(),
                ),
              ),
            ),
        ],
      ),
    );
  }
}
