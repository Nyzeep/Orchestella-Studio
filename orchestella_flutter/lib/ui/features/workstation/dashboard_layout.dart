import 'package:flutter/foundation.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';

/// Canonical card IDs matching Kotlin `DashboardCardId` / `DashboardEditSpec`.
const List<String> kDefaultDashboardCardOrder = <String>[
  'Primary',
  'Storage',
  'Metrics',
  'Recent',
];

const Map<String, String> _canonicalByLower = <String, String>{
  'primary': 'Primary',
  'storage': 'Storage',
  'metrics': 'Metrics',
  'recent': 'Recent',
};

/// Normalized workstation dashboard layout derived from [AppSettingsData].
///
/// Mirrors `DashboardEditSpec` on Android:
/// - Case-insensitive canonical matching.
/// - Drops unknown or blank card IDs.
/// - Deduplicates preserving first occurrence.
/// - Appends any missing canonical card IDs in default order so legacy
///   persisted records never lose cards.
@immutable
class DashboardLayoutConfig {
  const DashboardLayoutConfig({
    required this.order,
    required this.hiddenOrder,
  });

  const DashboardLayoutConfig.defaults()
    : order = kDefaultDashboardCardOrder,
      hiddenOrder = const <String>[];

  factory DashboardLayoutConfig.fromSettings(AppSettingsData? settings) {
    if (settings == null) {
      return const DashboardLayoutConfig.defaults();
    }
    return DashboardLayoutConfig(
      order: normalizeOrder(settings.dashboardCardOrder),
      hiddenOrder: normalizeHidden(settings.dashboardHiddenCards),
    );
  }

  final List<String> order;
  final List<String> hiddenOrder;

  static String? canonicalizeId(String raw) =>
      _canonicalByLower[raw.trim().toLowerCase()];

  static List<String> normalizeOrder(Iterable<String>? raw) {
    final result = <String>[];
    final seen = <String>{};
    if (raw != null) {
      for (final token in raw) {
        final canonical = canonicalizeId(token);
        if (canonical != null && seen.add(canonical)) {
          result.add(canonical);
        }
      }
    }
    for (final id in kDefaultDashboardCardOrder) {
      if (seen.add(id)) {
        result.add(id);
      }
    }
    return List<String>.unmodifiable(result);
  }

  static List<String> normalizeHidden(Iterable<String>? raw) {
    final result = <String>[];
    final seen = <String>{};
    if (raw != null) {
      for (final token in raw) {
        final canonical = canonicalizeId(token);
        if (canonical != null && seen.add(canonical)) {
          result.add(canonical);
        }
      }
    }
    return List<String>.unmodifiable(result);
  }

  bool isVisible(String id) => !hiddenOrder.contains(id);

  List<String> get visibleOrder => <String>[
    for (final id in order)
      if (isVisible(id)) id,
  ];

  bool get isAllHidden => visibleOrder.isEmpty;

  @override
  bool operator ==(Object other) =>
      identical(this, other) ||
      other is DashboardLayoutConfig &&
          listEquals(order, other.order) &&
          listEquals(hiddenOrder, other.hiddenOrder);

  @override
  int get hashCode => Object.hash(
    Object.hashAll(order),
    Object.hashAll(hiddenOrder),
  );
}

AppSettingsData copyAppSettings(
  AppSettingsData s, {
  bool? bootAutoStart,
  bool? updateCheckEnabled,
  String? batteryPolicy,
  bool? terminalCursorBlink,
  bool? terminalKeepScreenOn,
  bool? terminalCanvasRenderer,
  bool? terminalBellHaptic,
  bool? terminalBellFlash,
  bool? acceleratorLaneEnabled,
  bool? stageTraceDiagnosticsEnabled,
  bool? desktopClipboardSync,
  bool? umlDisplayShmEnabled,
  String? sectionMotion,
  String? defaultMirror,
  List<String>? dashboardCardOrder,
  List<String>? dashboardHiddenCards,
  bool? flutterShellEnabled,
}) => AppSettingsData(
  bootAutoStart: bootAutoStart ?? s.bootAutoStart,
  updateCheckEnabled: updateCheckEnabled ?? s.updateCheckEnabled,
  batteryPolicy: batteryPolicy ?? s.batteryPolicy,
  terminalCursorBlink: terminalCursorBlink ?? s.terminalCursorBlink,
  terminalKeepScreenOn: terminalKeepScreenOn ?? s.terminalKeepScreenOn,
  terminalCanvasRenderer: terminalCanvasRenderer ?? s.terminalCanvasRenderer,
  terminalBellHaptic: terminalBellHaptic ?? s.terminalBellHaptic,
  terminalBellFlash: terminalBellFlash ?? s.terminalBellFlash,
  acceleratorLaneEnabled: acceleratorLaneEnabled ?? s.acceleratorLaneEnabled,
  stageTraceDiagnosticsEnabled:
      stageTraceDiagnosticsEnabled ?? s.stageTraceDiagnosticsEnabled,
  desktopClipboardSync: desktopClipboardSync ?? s.desktopClipboardSync,
  umlDisplayShmEnabled: umlDisplayShmEnabled ?? s.umlDisplayShmEnabled,
  sectionMotion: sectionMotion ?? s.sectionMotion,
  defaultMirror: defaultMirror ?? s.defaultMirror,
  dashboardCardOrder: dashboardCardOrder ?? s.dashboardCardOrder,
  dashboardHiddenCards: dashboardHiddenCards ?? s.dashboardHiddenCards,
  flutterShellEnabled: flutterShellEnabled ?? s.flutterShellEnabled,
);
