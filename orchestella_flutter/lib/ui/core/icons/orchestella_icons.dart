import 'package:flutter_svg/flutter_svg.dart';
import 'package:material_ui/material_ui.dart';

import '../theme/optical_tokens.dart';
import 'orchestella_icon_assets.g.dart';

/// Monochrome or multi-color vector icon rendered from Orchestella's synced
/// Android Vector Drawable SVG assets (`assets/icons/*.svg`).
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
    this.colorful = false,
    this.semanticsLabel,
  });

  final String? distroId;
  final double size;
  final Color? color;
  final bool colorful;
  final String? semanticsLabel;

  static String monochromeAssetFor(String? distroId) {
    final key = distroId?.trim().toLowerCase() ?? '';
    return switch (key) {
      'ubuntu' => OrchestellaIconAssets.oe3DistroUbuntu,
      'debian' => OrchestellaIconAssets.oe3DistroDebian,
      'fedora' => OrchestellaIconAssets.oe3DistroFedora,
      'arch' || 'archlinux' => OrchestellaIconAssets.oe3DistroArchlinux,
      'opensuse' || 'suse' => OrchestellaIconAssets.oe3DistroOpensuse,
      'almalinux' || 'alma' => OrchestellaIconAssets.oe3DistroAlmalinux,
      'rocky' || 'rockylinux' => OrchestellaIconAssets.oe3DistroRockylinux,
      'alpine' || 'alpinelinux' => OrchestellaIconAssets.oe3DistroAlpinelinux,
      'kali' || 'kalilinux' => OrchestellaIconAssets.oe3DistroKalilinux,
      _ => OrchestellaIconAssets.oe3DistroLinux,
    };
  }

  static String? colorfulAssetFor(String? distroId) {
    final key = distroId?.trim().toLowerCase() ?? '';
    return switch (key) {
      'ubuntu' => OrchestellaIconAssets.icDistroUbuntu,
      'debian' => OrchestellaIconAssets.icDistroDebian,
      'fedora' => OrchestellaIconAssets.icDistroFedora,
      'arch' || 'archlinux' => OrchestellaIconAssets.icDistroArch,
      'opensuse' || 'suse' => OrchestellaIconAssets.icDistroOpensuse,
      'almalinux' || 'alma' => OrchestellaIconAssets.icDistroAlmalinux,
      'rocky' || 'rockylinux' => OrchestellaIconAssets.icDistroRocky,
      _ => null,
    };
  }

  static String displayNameFor(String? distroId) {
    final key = distroId?.trim().toLowerCase() ?? '';
    return switch (key) {
      'ubuntu' => 'Ubuntu',
      'debian' => 'Debian',
      'fedora' => 'Fedora',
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
    if (colorful) {
      final coloredPath = colorfulAssetFor(distroId);
      if (coloredPath != null) {
        return SvgPicture.asset(
          coloredPath,
          width: size,
          height: size,
          semanticsLabel: semanticsLabel,
          excludeFromSemantics: semanticsLabel == null,
        );
      }
    }
    return OrchestellaIcon(
      monochromeAssetFor(distroId),
      size: size,
      color: color,
      semanticsLabel: semanticsLabel,
    );
  }
}

/// Refined squircle distro badge echoing Orchestella `after-v2` hero & row badges.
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
    final bg = emphasized
        ? Color.alphaBlend(
            theme.primary.withValues(alpha: theme.isDark ? 0.16 : 0.12),
            theme.surfaceRaised,
          )
        : theme.surfaceRaised;
    final tint = emphasized ? theme.primary : theme.text;
    final radius = boxSize * 0.30;

    return Container(
      width: boxSize,
      height: boxSize,
      decoration: BoxDecoration(
        color: bg,
        borderRadius: BorderRadius.circular(radius),
        border: Border.all(
          color: emphasized
              ? theme.primary.withValues(alpha: theme.isDark ? 0.30 : 0.24)
              : theme.rimBorder,
          width: 1,
        ),
      ),
      alignment: Alignment.center,
      child: DistroIcon(distroId: distroId, size: iconSize, color: tint),
    );
  }
}
