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
    Widget? wallpaperLayer;
    if (showWallpaper) {
      final size = MediaQuery.maybeSizeOf(context);
      final dpr = MediaQuery.maybeDevicePixelRatioOf(context);
      int? decodeWidth;
      int? decodeHeight;
      if (size != null &&
          dpr != null &&
          size.width.isFinite &&
          size.width > 0 &&
          size.height.isFinite &&
          size.height > 0 &&
          dpr.isFinite &&
          dpr > 0) {
        // Bound decoding along the viewport's primary axis so BoxFit.cover
        // never downscales a landscape wallpaper to portrait width (4x blur)
        // while still capping decoded textures at 2048px.
        if (size.height > size.width) {
          decodeHeight = (size.height * dpr).round().clamp(256, 2048);
        } else {
          decodeWidth = (size.width * dpr).round().clamp(256, 2048);
        }
      }
      final preview = previewWallpaperAsset == null
          ? null
          : Image.asset(
              previewWallpaperAsset!,
              fit: BoxFit.cover,
              width: double.infinity,
              height: double.infinity,
              cacheWidth: decodeWidth,
              cacheHeight: decodeHeight,
            );
      Widget? imageWidget = preview;
      // FileImage loads asynchronously. Never stat wallpaper storage on the UI thread.
      if (filePath != null && filePath.isNotEmpty) {
        imageWidget = Image.file(
          File(filePath),
          fit: BoxFit.cover,
          width: double.infinity,
          height: double.infinity,
          cacheWidth: decodeWidth,
          cacheHeight: decodeHeight,
          errorBuilder: (_, _, _) => preview ?? const SizedBox.shrink(),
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
          // The opaque tonal gradient already covers the entire viewport.
          if (mode != OpticalBackdropMode.tonal || plain || theme.pureBlack)
            ColoredBox(color: theme.background),
          ?wallpaperLayer,
          if (mode == OpticalBackdropMode.tonal && !plain && !theme.pureBlack)
            AnimatedContainer(
              key: const ValueKey('optical_tonal_light'),
              duration: OpticalTheme.motionOff(context)
                  ? Duration.zero
                  : const Duration(milliseconds: 240),
              curve: Curves.easeOutCubic,
              decoration: BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.topCenter,
                  end: Alignment.bottomCenter,
                  colors: [
                    theme.fieldStart,
                    theme.fieldStart,
                    theme.fieldLight,
                    theme.fieldEnd,
                  ],
                  stops: const [0, .22, .83, 1],
                ),
              ),
            ),
        ],
      ),
    );
  }
}
