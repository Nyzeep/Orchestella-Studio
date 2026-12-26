import 'package:flutter_svg/flutter_svg.dart';
import 'package:material_ui/material_ui.dart';

import '../theme/optical_tokens.dart';
import 'orchestella_icon_assets.g.dart';

/// Actions with no Android vector counterpart. Use with [OrchestellaIcon].
abstract final class OrchestellaGlyphs {
  static const features = 'orchestella:features';
  static const editor = 'orchestella:editor';

  static final _svgCache = <(String, bool), String>{};

  /// Fixed optical grades keep the SVG cache independent of fractional sizes.
  /// A 16 dp symbol needs a little more ink than the same mark in the dock.
  static String? svgFor(String id, {double size = 24}) {
    final path = _lineIcons[id];
    if (path == null) return null;
    final compact = size < 19;
    return _svgCache.putIfAbsent((id, compact), () {
      final weight = compact ? 2.15 : 1.9;
      return '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">'
          '<path d="$path" fill="none" stroke="currentColor" '
          'stroke-width="$weight" stroke-linecap="round" stroke-linejoin="round"/>'
          '</svg>';
    });
  }
}

// Shared 24-unit line icons. Map by asset ID to keep the Android sync output
// intact. Simple, open counters keep the small glass controls legible.
const _lineIcons = <String, String>{
  OrchestellaIconAssets.icSymDesktopWindows: 'M5 3.5h14q2.5 0 2.5 2.5v9q0 2.5-2.5 2.5H5q-2.5 0-2.5-2.5V6Q2.5 3.5 5 3.5Z M12 17.5V21M8 21h8M6.5 8l2.3 2.2-2.3 2.2M12 12.5h4',
  OrchestellaIconAssets.icSymStorage:
      'M3 7l9-4.5L21 7l-9 4.5Z M3 12l9 4.5 9-4.5 M3 17l9 4.5 9-4.5',
  OrchestellaIconAssets.icSymMemory: 'M8 5h8q3 0 3 3v8q0 3-3 3H8q-3 0-3-3V8q0-3 3-3Z M9.5 9.5h5v5h-5Z M9 2v3m6-3v3M9 19v3m6-3v3M2 9h3m-3 6h3M19 9h3m-3 6h3',
  OrchestellaIconAssets.icSymGlobe: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0Z M3 12h18M12 3C6.5 7.6 6.5 16.4 12 21 17.5 16.4 17.5 7.6 12 3Z',
  OrchestellaIconAssets.icSymSettings: 'M3 7h4m5 0h9M3 17h9m5 0h4 M12 7a2.6 2.6 0 1 1-5.2 0A2.6 2.6 0 1 1 12 7 M17.2 17a2.6 2.6 0 1 1-5.2 0 2.6 2.6 0 1 1 5.2 0',
  OrchestellaIconAssets.icSymTerminal: 'M7 4.5h10Q21.5 4.5 21.5 9v6q0 4.5-4.5 4.5H7Q2.5 19.5 2.5 15V9q0-4.5 4.5-4.5Z M7 9l3.5 3L7 15m6.5 0H17',
  OrchestellaIconAssets.icSymPowerSettingsNew:
      'M12 2.5v9M6.4 5.9a8.7 8.7 0 1 0 11.2 0',
  OrchestellaIconAssets.icSymInfo:
      'M21.3 12a9.3 9.3 0 1 1-18.6 0 9.3 9.3 0 1 1 18.6 0 M12 11v5.3M12 7.4v.2',
  // The ribbon: three pigments, paired sweep, and a latched toolbox.
  OrchestellaIconAssets.icOePalette: 'M12 2.8c5.2 0 9.4 3.8 9.4 8.3 0 3.2-2.1 4.7-5 4.7H15c-2.2 0-2.2 1.6-1.5 3.1.7 1.5-.5 2.3-2.2 2.3C6.5 21.2 2.6 17.3 2.6 12 2.6 6.8 6.6 2.8 12 2.8Z M7.5 11h.7m3.1-3.5h.7m3.7 2.6h.7',
  OrchestellaIconAssets.icOeRefresh: 'M3.4 10A8.8 8.8 0 0 1 18 5.6l2.6 2.6m0-5.1v5.1h-5.1 M20.6 14A8.8 8.8 0 0 1 6 18.4l-2.6-2.6m0 5.1v-5.1h5.1',
  OrchestellaIconAssets.icOeTools: 'M6.5 7h11q4 0 4 4v5q0 4-4 4h-11q-4 0-4-4v-5q0-4 4-4Z M8 7V5.8Q8 3.5 10.3 3.5h3.4Q16 3.5 16 5.8V7 M3 11.6q9 3.2 18 0 M12 12v3.4',
  // Separate starting the runtime from adding guest tools or editing a file.
  OrchestellaIconAssets.icSymRocket: 'M7 12.8C10 6.1 14 3.4 21 3c-.4 7-3.1 11-9.8 14Z M9 9l-4 .4-2.4 3.4 4.4.1 M15 15l-.4 4-3.4 2.4-.1-4.4 M15 9h.4 M6.4 17.6l-3 3',
  OrchestellaIconAssets.icSymRestartAlt:
      'M10.7 5A8.1 8.1 0 1 1 4.3 10 M14 2.2l-3.7 3L14 8.6',
  OrchestellaIconAssets.icOeEngine: 'M4.8 18.8C-.6 12.8 3.5 4 12 4s12.6 8.8 7.2 14.8H4.8Z M12 4.5v2.3 M4.3 9l2 1.1 M11 15l5.2-5.5',
  OrchestellaIconAssets.icOeSsh: 'M12.1 11a5.3 5.3 0 1 1-1.1-7.1 5.3 5.3 0 0 1 1.1 7.1Z M11.6 11.6l9.1 9.1 M15.3 15.3l2.5-2.5 M18.7 18.7l2.1-2.1 M7 7h.2',
  OrchestellaIconAssets.icOePort: 'M3 5.2h6.2a3 3 0 0 1 0 6H3Z M21 12.8h-6.2a3 3 0 0 0 0 6H21Z M5.8 11.2v2.6q0 2 2 2h4 M18.2 12.8v-2.6q0-2-2-2h-4',
  OrchestellaGlyphs.features: 'M5.5 3.5h2.3Q10 3.5 10 5.7V8q0 2-2 2H5.5q-2 0-2-2V5.5q0-2 2-2Z M17.3 3v7.5m-3.8-3.8H21 M5.5 14H8q2 0 2 2v2.5q0 2-2 2H5.5q-2 0-2-2V16q0-2 2-2Z M16 14h2.5q2 0 2 2v2.5q0 2-2 2H16q-2 0-2-2V16q0-2 2-2Z',
  OrchestellaGlyphs.editor: 'M3.2 20.8l1-5.2L16 3.8q1.6-1.6 3.2 0l1 1q1.6 1.6 0 3.2L8.4 19.8Z M13.8 6l4.2 4.2 M13.8 20.5h7',
  OrchestellaIconAssets.icSymContentCopy: 'M11 7.5h6.5q3 0 3 3V18q0 3-3 3H11q-3 0-3-3v-7.5q0-3 3-3Z M3.5 15V6q0-3 3-3H15',
  OrchestellaIconAssets.icSymDelete: 'M3.5 6.5h17 M9 6V4.8Q9 3 10.8 3h2.4Q15 3 15 4.8V6 M5.5 7l1 11q.3 3 3.4 3h4.2q3.1 0 3.4-3l1-11 M10 11v5.4m4-5.4v5.4',
  OrchestellaIconAssets.icSymPin:
      'M6.4 3.5h11.2 M8 4l-.7 6Q4 11.6 4 15h16q0-3.4-3.3-5L16 4 M12 15v6',
  OrchestellaIconAssets.icSymTune: 'M6 3.5v7m0 4V21 M12 3.5V6m0 4v11 M18 3.5V14m0 4v3 M3.5 12.5h5 M9.5 8h5 M15.5 16h5',
  OrchestellaIconAssets.icSymWarning: 'M9.8 5q2.2-3.8 4.4 0l6.5 11.6q2 3.5-2 3.5H5.3q-4 0-2-3.5Z M12 9v3.5m0 3.8v.1',
  OrchestellaIconAssets.icOeExport:
      'M9.5 14.5 20 4 M13 4h7v7 M8 5H6q-3 0-3 3v9q0 4 4 4h9q3 0 3-3v-2',
  OrchestellaIconAssets.icSymBolt:
      'M14.3 2.7 4 13.1h7.1l-1.4 8.2L20 10.9h-7.1Z',
  OrchestellaIconAssets.icSymHardDisk:
      'M2.5 14l3-9h13l3 9v4q0 2-2 2h-15q-2 0-2-2Z M3 13h18M16 16.5h1.4',
  OrchestellaIconAssets.icOeShield:
      'M12 2.5 20 6v5q0 6-8 10.5Q4 17 4 11V6Z M8.5 11.5l2.4 2.4 4.8-5',
  OrchestellaIconAssets.icOeLog:
      'M5 4q0-1 1-1h9l4 4v13q0 1-1 1H6q-1 0-1-1Z M9 9h3m-3 4h6m-6 4h4',
  OrchestellaIconAssets.icOeImport:
      'M12 3v11m-4-4 4 4 4-4M3 15v3q0 2 2 2h14q2 0 2-2v-3',
  OrchestellaIconAssets.icOeBackup:
      'M12 14V3m-4 4 4-4 4 4M3 15v3q0 2 2 2h14q2 0 2-2v-3',
};

class OrchestellaIcon extends StatelessWidget {
  const OrchestellaIcon(
    this.assetPath, {
    super.key,
    this.size = 20,
    this.color,
    this.semanticsLabel,
  });

  final String assetPath;
  final double size;
  final Color? color;
  final String? semanticsLabel;

  @override
  Widget build(BuildContext context) {
    final effectiveColor = color ?? IconTheme.of(context).color;
    final drawing = OrchestellaGlyphs.svgFor(assetPath, size: size);
    if (drawing != null) {
      return SvgPicture.string(
        drawing,
        width: size,
        height: size,
        semanticsLabel: semanticsLabel,
        excludeFromSemantics: semanticsLabel == null,
        // These single-ink paths already use currentColor. Resolve it while
        // loading rather than asking vector_graphics to saveLayer per glyph
        // on every status-rim tick. Brand marks use the asset path below.
        theme: SvgTheme(currentColor: effectiveColor ?? Colors.black),
      );
    }
    return SvgPicture.asset(
      assetPath,
      width: size,
      height: size,
      semanticsLabel: semanticsLabel,
      excludeFromSemantics: semanticsLabel == null,
      colorFilter: effectiveColor != null
          ? ColorFilter.mode(effectiveColor, BlendMode.srcIn)
          : null,
    );
  }
}

/// Brand distro icon resolver matching Android `Oe3DistroIcons.kt` 1:1.
class DistroIcon extends StatelessWidget {
  const DistroIcon({
    super.key,
    required this.distroId,
    this.size = 24,
    this.color,
    this.semanticsLabel,
  });

  final String? distroId;
  final double size;
  final Color? color;
  final String? semanticsLabel;

  static String monochromeAssetFor(String? distroId) {
    final key = distroId?.trim().toLowerCase() ?? '';
    return switch (key) {
      'ubuntu' || 'ubuntu-26.04' || 'ubuntu-26.04.1' => OrchestellaIconAssets.oe3DistroUbuntu,
      'debian' => OrchestellaIconAssets.oe3DistroDebian,
      'fedora' || 'fedora-45' => OrchestellaIconAssets.icDistroFedora,
      'arch' || 'archlinux' => OrchestellaIconAssets.oe3DistroArchlinux,
      'opensuse' || 'suse' => OrchestellaIconAssets.oe3DistroOpensuse,
      'almalinux' || 'alma' => OrchestellaIconAssets.oe3DistroAlmalinux,
      'rocky' || 'rockylinux' => OrchestellaIconAssets.oe3DistroRockylinux,
      'alpine' || 'alpinelinux' => OrchestellaIconAssets.oe3DistroAlpinelinux,
      'kali' || 'kalilinux' => OrchestellaIconAssets.oe3DistroKalilinux,
      _ => OrchestellaIconAssets.oe3DistroLinux,
    };
  }

  static String displayNameFor(String? distroId) {
    final key = distroId?.trim().toLowerCase() ?? '';
    return switch (key) {
      'ubuntu' => 'Ubuntu',
      'ubuntu-26.04' || 'ubuntu-26.04.1' => 'Ubuntu 26.04.1 LTS',
      'debian' => 'Debian',
      'fedora' => 'Fedora',
      'fedora-45' => 'Fedora 45',
      'arch' || 'archlinux' => 'Arch Linux',
      'opensuse' || 'suse' => 'openSUSE',
      'almalinux' || 'alma' => 'AlmaLinux',
      'rocky' || 'rockylinux' => 'Rocky Linux',
      'alpine' || 'alpinelinux' => 'Alpine Linux',
      'kali' || 'kalilinux' => 'Kali Linux',
      _ => 'Linux',
    };
  }

  @override
  Widget build(BuildContext context) {
    return OrchestellaIcon(
      monochromeAssetFor(distroId),
      size: size,
      color: color,
      semanticsLabel: semanticsLabel,
    );
  }
}

/// A single ink keeps the distribution legible at small sizes.
class DistroEmblemBadge extends StatelessWidget {
  const DistroEmblemBadge({
    super.key,
    required this.distroId,
    this.boxSize = 48,
    this.iconSize = 26,
    this.emphasized = false,
  });

  final String? distroId;
  final double boxSize;
  final double iconSize;
  final bool emphasized;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final ink = emphasized ? theme.signalInk : theme.text;
    return Container(
      width: boxSize,
      height: boxSize,
      alignment: Alignment.center,
      decoration: emphasized
          ? BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topLeft,
                end: Alignment.bottomRight,
                colors: [
                  theme.signal,
                  Color.lerp(theme.signal, theme.text, .42)!,
                ],
              ),
              borderRadius: BorderRadius.circular(boxSize * .28),
            )
          : null,
      child: DistroIcon(
        distroId: distroId,
        size: emphasized ? iconSize.clamp(0.0, boxSize * .76) : iconSize,
        color: ink,
      ),
    );
  }
}
