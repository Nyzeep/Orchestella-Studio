import 'dart:async';

import 'package:flutter/semantics.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/primary_instance_deck.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

class _ControlledSettingsBridge extends FakeWorkspaceBridgeService {
  _ControlledSettingsBridge({required super.initialSnapshot});

  Future<AppSettingsData> Function(AppSettingsData current)? onGetSettings;
  Future<AppSettingsData> Function(AppSettingsData next)? onUpdateSettings;
  int updateCalls = 0;

  @override
  Future<AppSettingsData> getAppSettings() async {
    if (onGetSettings != null) {
      return onGetSettings!(appSettings);
    }
    return super.getAppSettings();
  }

  @override
  Future<AppSettingsData> updateAppSettings(AppSettingsData settings) async {
    updateCalls++;
    if (onUpdateSettings != null) {
      return onUpdateSettings!(settings);
    }
    return super.updateAppSettings(settings);
  }
}

AppSettingsData _copySettings(
  AppSettingsData s, {
  List<String>? order,
  List<String>? hidden,
}) => AppSettingsData(
  bootAutoStart: s.bootAutoStart,
  updateCheckEnabled: s.updateCheckEnabled,
  batteryPolicy: s.batteryPolicy,
  terminalCursorBlink: s.terminalCursorBlink,
  terminalKeepScreenOn: s.terminalKeepScreenOn,
  terminalCanvasRenderer: s.terminalCanvasRenderer,
  terminalBellHaptic: s.terminalBellHaptic,
  terminalBellFlash: s.terminalBellFlash,
  acceleratorLaneEnabled: s.acceleratorLaneEnabled,
  stageTraceDiagnosticsEnabled: s.stageTraceDiagnosticsEnabled,
  desktopClipboardSync: s.desktopClipboardSync,
  umlDisplayShmEnabled: s.umlDisplayShmEnabled,
  sectionMotion: s.sectionMotion,
  defaultMirror: s.defaultMirror,
  dashboardCardOrder: order ?? s.dashboardCardOrder,
  dashboardHiddenCards: hidden ?? s.dashboardHiddenCards,
  flutterShellEnabled: s.flutterShellEnabled,
);

Future<void> _openSystemSettings(WidgetTester tester) async {
  await tester.tap(workspaceTarget('dock_item_config'));
  await tester.pumpAndSettle();
  await tester.tap(find.byKey(const ValueKey('settings_nav_system')));
  await tester.pumpAndSettle();
}

Future<void> _closeSettingsAndReturnHome(WidgetTester tester) async {
  await tester.binding.handlePopRoute();
  await tester.pumpAndSettle();
  await tester.tap(workspaceTarget('dock_item_workstation'));
  await tester.pumpAndSettle();
}

Future<void> _tapSettingsControl(WidgetTester tester, String keyId) async {
  final finder = find.byKey(ValueKey(keyId));
  await tester.ensureVisible(finder);
  await tester.pumpAndSettle();
  await tester.tap(finder);
  await tester.pumpAndSettle();
}

void main() {
  setUpAll(() async {
    await ensureReadableTestFonts();
  });

  group('Workstation layout persistence and rendering sync', () {
    testWidgets(
      'settings reorder and independent Storage hide/restore immediately update real Workstation home widgets and cold-launch order',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 1400));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = _ControlledSettingsBridge(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        final primaryFinder = find.byType(PrimaryInstanceDeck);
        final storageFinder = find.byKey(
          const ValueKey('telemetry_storage_slot'),
        );
        final metricsFinder = find.byKey(
          const ValueKey('telemetry_meter_strip'),
        );
        final recentFinder = find.byKey(
          const ValueKey('workstation_history_section'),
        );

        // Default adjacent resource cards share a single strip.
        expect(primaryFinder, findsOneWidget);
        expect(storageFinder, findsOneWidget);
        expect(metricsFinder, findsOneWidget);
        expect(recentFinder, findsOneWidget);
        expect(
          tester.getTopLeft(primaryFinder).dy,
          lessThan(tester.getTopLeft(storageFinder).dy),
        );
        expect(
          tester.getTopLeft(storageFinder).dy,
          greaterThanOrEqualTo(tester.getTopLeft(metricsFinder).dy),
        );
        expect(
          tester.getTopLeft(metricsFinder).dy,
          lessThan(tester.getTopLeft(recentFinder).dy),
        );

        // 1. Move Primary down in Settings -> return to Workstation.
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_down_Primary');
        await _closeSettingsAndReturnHome(tester);

        expect(
          tester.getTopLeft(storageFinder).dy,
          lessThan(tester.getTopLeft(primaryFinder).dy),
        );
        expect(
          tester.getTopLeft(primaryFinder).dy,
          lessThan(tester.getTopLeft(metricsFinder).dy),
        );

        // 2. Move Recent to the very top -> return to Workstation.
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_up_Recent');
        await _tapSettingsControl(tester, 'settings_dash_up_Recent');
        await _tapSettingsControl(tester, 'settings_dash_up_Recent');
        await _closeSettingsAndReturnHome(tester);

        expect(
          tester.getTopLeft(recentFinder).dy,
          lessThan(tester.getTopLeft(storageFinder).dy),
        );
        expect(
          tester.getTopLeft(storageFinder).dy,
          lessThan(tester.getTopLeft(primaryFinder).dy),
        );
        expect(
          tester.getTopLeft(primaryFinder).dy,
          lessThan(tester.getTopLeft(metricsFinder).dy),
        );

        // Verify Semantics OrdinalSortKey follows the reordered visual order.
        double sortOrderOf(Finder target) {
          final semanticsWidget = tester
              .widgetList<Semantics>(
                find.ancestor(of: target, matching: find.byType(Semantics)),
              )
              .firstWhere((s) => s.properties.sortKey is OrdinalSortKey);
          return (semanticsWidget.properties.sortKey! as OrdinalSortKey).order;
        }

        expect(sortOrderOf(recentFinder), lessThan(sortOrderOf(storageFinder)));
        expect(
          sortOrderOf(storageFinder),
          lessThan(sortOrderOf(primaryFinder)),
        );
        expect(
          sortOrderOf(primaryFinder),
          lessThan(sortOrderOf(metricsFinder)),
        );

        // 3. Independently hide Storage while keeping Metrics visible.
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_card_Storage');
        await _closeSettingsAndReturnHome(tester);

        expect(storageFinder, findsNothing);
        expect(metricsFinder, findsOneWidget);
        expect(
          tester.getTopLeft(recentFinder).dy,
          lessThan(tester.getTopLeft(primaryFinder).dy),
        );

        // 4. Restore Storage independently.
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_card_Storage');
        await _closeSettingsAndReturnHome(tester);

        expect(storageFinder, findsOneWidget);
        expect(metricsFinder, findsOneWidget);
        expect(
          tester.getTopLeft(recentFinder).dy,
          lessThan(tester.getTopLeft(storageFinder).dy),
        );

        // 5. Simulate process kill & cold relaunch against the persisted settings.
        final persisted = bridge.appSettings;
        final coldBridge = _ControlledSettingsBridge(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: true,
          ),
        )..appSettings = persisted;
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            key: const ValueKey('cold_relaunch'),
            bridgeService: coldBridge,
          ),
        );
        await tester.pumpAndSettle();

        expect(
          tester.getTopLeft(recentFinder).dy,
          lessThan(tester.getTopLeft(storageFinder).dy),
        );
        expect(
          tester.getTopLeft(storageFinder).dy,
          lessThan(tester.getTopLeft(primaryFinder).dy),
        );
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'rapid consecutive taps in Settings queue cleanly and failed writes roll back without mutating home',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = _ControlledSettingsBridge(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: true,
          ),
        );
        final firstWrite = Completer<void>();
        var call = 0;
        bridge.onUpdateSettings = (next) async {
          call++;
          if (call == 1) {
            await firstWrite.future;
          }
          bridge.appSettings = next;
          return next;
        };

        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await _openSystemSettings(tester);
        final downPrimary = find.byKey(
          const ValueKey('settings_dash_down_Primary'),
        );
        await tester.ensureVisible(downPrimary);
        await tester.pumpAndSettle();

        // Tap twice rapidly before first write finishes.
        await tester.tap(downPrimary);
        await tester.pump();
        await tester.tap(downPrimary);
        await tester.pump();

        firstWrite.complete();
        await tester.pumpAndSettle();

        expect(bridge.updateCalls, 2);
        expect(bridge.appSettings.dashboardCardOrder, [
          'Storage',
          'Metrics',
          'Primary',
          'Recent',
        ]);

        // Now force write failure and verify rollback in both Settings & Home.
        bridge.onUpdateSettings = (_) async => throw StateError('disk full');
        await _tapSettingsControl(tester, 'settings_dash_up_Primary');
        expect(find.textContaining('保存设置失败'), findsOneWidget);
        expect(bridge.appSettings.dashboardCardOrder, [
          'Storage',
          'Metrics',
          'Primary',
          'Recent',
        ]);

        await _closeSettingsAndReturnHome(tester);
        expect(
          tester
              .getTopLeft(find.byKey(const ValueKey('telemetry_storage_slot')))
              .dy,
          greaterThanOrEqualTo(
            tester
                .getTopLeft(find.byKey(const ValueKey('telemetry_meter_strip')))
                .dy,
          ),
        );
        expect(
          tester
              .getTopLeft(find.byKey(const ValueKey('telemetry_meter_strip')))
              .dy,
          lessThan(tester.getTopLeft(find.byType(PrimaryInstanceDeck)).dy),
        );
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'stale async getAppSettings reply cannot overwrite a newer saved layout',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final staleRead = Completer<AppSettingsData>();
        var readCount = 0;
        final bridge = _ControlledSettingsBridge(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: true,
          ),
        );
        final staleSettings = bridge.appSettings;
        bridge.onGetSettings = (current) {
          readCount++;
          if (readCount == 1) return staleRead.future;
          return Future<AppSettingsData>.value(current);
        };

        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_down_Primary');
        await _closeSettingsAndReturnHome(tester);

        // Complete the stale initial read AFTER the user saved a new order.
        staleRead.complete(staleSettings);
        await tester.pumpAndSettle();

        expect(
          tester
              .getTopLeft(find.byKey(const ValueKey('telemetry_storage_slot')))
              .dy,
          lessThan(tester.getTopLeft(find.byType(PrimaryInstanceDeck)).dy),
        );
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'cached workstation tab updates after switching tabs, hiding Primary keeps instance entry & errors, and hiding all cards offers recovery',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final snap = buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
          reduceMotion: true,
        );
        final bridge = _ControlledSettingsBridge(initialSnapshot: snap);
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Switch away to Instances so Workstation tab is cached offstage.
        await tester.tap(workspaceTarget('dock_item_instances'));
        await tester.pumpAndSettle();

        // Hide Primary while on Config -> System.
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_card_Primary');
        await _closeSettingsAndReturnHome(tester);

        expect(find.byType(PrimaryInstanceDeck), findsNothing);
        expect(
          find.byKey(const ValueKey('workstation_hidden_primary_entry')),
          findsOneWidget,
        );

        // Hide the remaining 3 cards -> all cards hidden shows recovery entry.
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_card_Storage');
        await _tapSettingsControl(tester, 'settings_dash_card_Metrics');
        await _tapSettingsControl(tester, 'settings_dash_card_Recent');
        await _closeSettingsAndReturnHome(tester);

        expect(find.byType(PrimaryInstanceDeck), findsNothing);
        expect(
          find.byKey(const ValueKey('telemetry_storage_slot')),
          findsNothing,
        );
        expect(
          find.byKey(const ValueKey('telemetry_meter_strip')),
          findsNothing,
        );
        expect(
          find.byKey(const ValueKey('workstation_history_section')),
          findsNothing,
        );
        expect(
          find.byKey(const ValueKey('workstation_all_cards_hidden_card')),
          findsOneWidget,
        );

        // Tap direct restore action to recover all cards cleanly.
        await tester.tap(
          find.byKey(const ValueKey('workstation_restore_layout_btn')),
        );
        await tester.pumpAndSettle();

        expect(find.byType(PrimaryInstanceDeck), findsOneWidget);
        expect(
          find.byKey(const ValueKey('telemetry_storage_slot')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('telemetry_meter_strip')),
          findsOneWidget,
        );
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'normalizes unknown, duplicate, and legacy missing card IDs without crashes across Settings and Workstation',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = _ControlledSettingsBridge(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: true,
          ),
        );
        bridge.appSettings = _copySettings(
          bridge.appSettings,
          order: const ['Recent', 'UnknownLegacy', 'primary', 'Primary'],
          hidden: const ['GhostCard', 'storage', 'Storage'],
        );

        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Storage is hidden; missing Metrics is appended; Recent comes before Primary.
        expect(
          find.byKey(const ValueKey('telemetry_storage_slot')),
          findsNothing,
        );
        expect(
          find.byKey(const ValueKey('telemetry_meter_strip')),
          findsOneWidget,
        );
        expect(
          tester
              .getTopLeft(
                find.byKey(const ValueKey('workstation_history_section')),
              )
              .dy,
          lessThan(tester.getTopLeft(find.byType(PrimaryInstanceDeck)).dy),
        );
        expect(
          tester.getTopLeft(find.byType(PrimaryInstanceDeck)).dy,
          lessThan(
            tester
                .getTopLeft(find.byKey(const ValueKey('telemetry_meter_strip')))
                .dy,
          ),
        );

        // Opening Settings with the corrupted raw record must also render 4 clean rows without duplicate keys.
        await _openSystemSettings(tester);
        for (final id in ['Primary', 'Storage', 'Metrics', 'Recent']) {
          expect(
            find.byKey(ValueKey('settings_dash_card_$id')),
            findsOneWidget,
          );
        }
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'custom layout holds across 320/360/412 dp, 200% text scale, landscape, wide screen, and unknown telemetry',
      (tester) async {
        addTearDown(() => tester.binding.setSurfaceSize(null));
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);

        final bridge = _ControlledSettingsBridge(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: true,
          ),
        );
        bridge.appSettings = _copySettings(
          bridge.appSettings,
          order: const ['Metrics', 'Primary', 'Storage', 'Recent'],
        );

        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        for (final entry in const [
          (Size(320, 900), 1.0),
          (Size(360, 900), 1.0),
          (Size(412, 915), 1.0),
          (Size(320, 900), 2.0),
          (Size(640, 360), 1.0),
          (Size(1080, 650), 1.0),
        ]) {
          tester.platformDispatcher.textScaleFactorTestValue = entry.$2;
          await tester.binding.setSurfaceSize(entry.$1);
          await tester.pumpAndSettle();
          expect(tester.takeException(), isNull);
          expect(
            tester
                .getTopLeft(find.byKey(const ValueKey('telemetry_meter_strip')))
                .dy,
            lessThan(tester.getTopLeft(find.byType(PrimaryInstanceDeck)).dy),
          );
        }

        // Unknown telemetry keeps exact 3 '未采样' slots and does not crash when Storage is visible.
        tester.platformDispatcher.textScaleFactorTestValue = 1.0;
        await tester.binding.setSurfaceSize(const Size(360, 1200));
        final unknownBridge = _ControlledSettingsBridge(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            telemetryKnown: false,
            reduceMotion: true,
          ),
        );
        unknownBridge.appSettings = _copySettings(
          unknownBridge.appSettings,
          order: const ['Storage', 'Metrics', 'Primary', 'Recent'],
        );
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            key: const ValueKey('unknown_telemetry'),
            bridgeService: unknownBridge,
          ),
        );
        await tester.pumpAndSettle();
        expect(find.text('未采样'), findsNWidgets(3));
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'hiding Metrics resets active drill-down so Storage stays visible, and hiding Primary keeps host errors visible',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final snap = buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
          reduceMotion: true,
        );
        final bridge = _ControlledSettingsBridge(initialSnapshot: snap);
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Drill into RAM (which hides telemetry_storage_slot while drilled in).
        await tester.tap(find.byKey(const ValueKey('telemetry_ram_slot')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('telemetry_storage_slot')),
          findsNothing,
        );

        // Hide Metrics in Settings -> returning home resets drill-down and shows Storage!
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_card_Metrics');
        await _closeSettingsAndReturnHome(tester);

        expect(
          find.byKey(const ValueKey('telemetry_meter_strip')),
          findsNothing,
        );
        expect(
          find.byKey(const ValueKey('telemetry_storage_slot')),
          findsOneWidget,
        );

        // Hide Primary while a host error is active -> error banner stays visible.
        await _openSystemSettings(tester);
        await _tapSettingsControl(tester, 'settings_dash_card_Primary');
        await _closeSettingsAndReturnHome(tester);

        bridge.pushHostSnapshot(
          buildSampleSnapshot(
            version: 10,
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: true,
            lastError: BridgeError(
              code: 'HOST_ERR',
              message: '测试宿主错误提示',
              retryable: true,
            ),
          ),
        );
        await tester.pumpAndSettle();

        expect(find.byType(PrimaryInstanceDeck), findsNothing);
        expect(find.byKey(const ValueKey('host_error_banner')), findsOneWidget);
        expect(find.text('测试宿主错误提示'), findsOneWidget);
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'no instances with only Recent visible renders recovery card instead of blank home',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final snap = buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
          reduceMotion: true,
        );
        snap.instances.clear();
        final bridge = _ControlledSettingsBridge(initialSnapshot: snap);
        bridge.appSettings = _copySettings(
          bridge.appSettings,
          hidden: const ['Primary', 'Storage', 'Metrics'],
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        expect(
          find.byKey(const ValueKey('workstation_all_cards_hidden_card')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('workstation_restore_layout_btn')),
          findsOneWidget,
        );
        expect(tester.takeException(), isNull);
      },
    );
  });
}
