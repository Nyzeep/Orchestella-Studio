import 'package:flutter/foundation.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';

/// Three-tier optical glass rendering modes required by Orchestella.
enum OpticalGlassTier {
  /// Full bounded real backdrop sampling + Impeller SDF refraction shader.
  full,

  /// Lightweight bounded frost + theme tint + 1px specular rim (no heavy refraction).
  light,

  /// High-opacity solid optical fallback (reduce transparency, high contrast,
  /// low-RAM/low-perf downgrade, or missing shader/Impeller).
  solid,
}

@immutable
class OpticalGlassResolution {
  const OpticalGlassResolution({
    required this.effectiveTier,
    required this.fallbackReason,
    required this.requestedTier,
  });

  final OpticalGlassTier effectiveTier;
  final OpticalGlassTier requestedTier;
  final String? fallbackReason;

  bool get isFallback => effectiveTier != requestedTier;
}

/// Deterministic resolver mapping user/host settings + system accessibility +
/// runtime shader readiness onto the honest rendering tier.
OpticalGlassResolution resolveOpticalGlassTier({
  required OpticalGlassTier requestedTier,
  required bool reduceTransparency,
  required bool highContrast,
  required bool lowRamDevice,
  required bool shaderReady,
  required bool nestedInsideGlass,
  bool frameBudgetDowngraded = false,
  bool hotPathActive = false,
  String? hotPathReason,
  bool contrastFallback = false,
}) {
  if (nestedInsideGlass) {
    return OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: requestedTier,
      fallbackReason: 'nested_glass_prevented',
    );
  }
  if (reduceTransparency) {
    return OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: requestedTier,
      fallbackReason: 'reduce_transparency',
    );
  }
  if (highContrast) {
    return OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: requestedTier,
      fallbackReason: 'high_contrast',
    );
  }
  if (contrastFallback) {
    return OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: requestedTier,
      fallbackReason: 'contrast_fallback',
    );
  }
  if (requestedTier == OpticalGlassTier.solid) {
    return const OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: OpticalGlassTier.solid,
      fallbackReason: null,
    );
  }
  if (lowRamDevice) {
    return OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: requestedTier,
      fallbackReason: 'low_ram_device',
    );
  }
  // Keep the complete accessibility and IME overrides. A frame-budget
  // fallback is different: no sampler, no blur and no capture, but the
  // transmitter and highlights should still read as glass.
  if (hotPathActive && hotPathReason != 'hot_scroll_fallback') {
    return OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: requestedTier,
      fallbackReason: hotPathReason ?? 'hot_path_fallback',
    );
  }
  if (frameBudgetDowngraded) {
    return OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.light,
      requestedTier: requestedTier,
      fallbackReason: 'frame_budget_exceeded',
    );
  }
  if (hotPathActive && !shaderReady && requestedTier == OpticalGlassTier.full) {
    return const OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.light,
      requestedTier: OpticalGlassTier.full,
      fallbackReason: 'awaiting_settled_sample',
    );
  }
  if (requestedTier == OpticalGlassTier.full && !shaderReady) {
    // Never pass off a translucent flat fill as Full glass when shader is missing.
    return const OpticalGlassResolution(
      effectiveTier: OpticalGlassTier.solid,
      requestedTier: OpticalGlassTier.full,
      fallbackReason: 'shader_unavailable',
    );
  }
  return OpticalGlassResolution(
    effectiveTier: requestedTier,
    requestedTier: requestedTier,
    fallbackReason: null,
  );
}

OpticalGlassTier tierFromBridge(GlassTierValue value) => switch (value) {
  GlassTierValue.full => OpticalGlassTier.full,
  GlassTierValue.light => OpticalGlassTier.light,
  GlassTierValue.solid => OpticalGlassTier.solid,
};
