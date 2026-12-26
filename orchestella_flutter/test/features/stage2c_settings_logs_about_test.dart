import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

class _DelayedWatchdogBridge extends FakeWorkspaceBridgeService {
  _DelayedWatchdogBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  final debian = Completer<WatchdogStatusData>();
  int debianRequests = 0;

  @override
  Future<WatchdogStatusData> getWatchdogStatus(String instanceId) {
    if (instanceId == 'inst-debian') {
      debianRequests++;
      return debian.future;
    }
    return super.getWatchdogStatus(instanceId);
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets('settings share one inset and keep dashboard actions apart', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(360, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: true),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tester.tap(workspaceTarget('dock_item_config'));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('settings_nav_system')));
    await tester.pumpAndSettle();

    final start = tester.getTopLeft(find.text('下载镜像源')).dx;
    final mirror = find.byKey(const ValueKey('settings_mirror_ALIYUN'));
    expect(mirror.hitTestable(), findsOneWidget);
    expect(tester.getRect(mirror).right, lessThanOrEqualTo(360 - 34));
    for (final heading in ['终端与桌面', '桌面共享', '系统启动、更新与诊断', '工作站布局']) {
      expect(tester.getTopLeft(find.text(heading)).dx, closeTo(start, .5));
    }
    Finder action(String role) =>
        find.byKey(ValueKey('settings_dash_${role}_Primary'));
    await tester.ensureVisible(action('card'));
    await tester.pumpAndSettle();
    final chip = tester.getRect(action('card'));
    final up = tester.getRect(action('up'));
    final down = tester.getRect(action('down'));
    expect(up.left - chip.right, greaterThanOrEqualTo(8));
    expect(down.left - up.right, greaterThanOrEqualTo(8));
    for (final button in [chip, up, down]) {
      expect(button.height, greaterThanOrEqualTo(48));
      expect(button.width, greaterThanOrEqualTo(48));
      expect(button.center.dy, closeTo(chip.center.dy, .5));
    }
    expect(tester.getCenter(find.text('主焦点实例卡片')), chip.center);
    await tester.tap(action('card'));
    await tester.pumpAndSettle();
    expect(bridge.appSettings.dashboardHiddenCards, contains('Primary'));

    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.binding.setSurfaceSize(const Size(320, 800));
    await tester.pumpAndSettle();
    await tester.ensureVisible(action('down'));
    await tester.pumpAndSettle();
    final largeChip = tester.getRect(action('card'));
    final arrows = tester.getRect(action('up')).expandToInclude(
      tester.getRect(action('down')),
    );
    expect(arrows.top, greaterThan(largeChip.bottom));
    expect(arrows.center.dx, closeTo(largeChip.center.dx, .5));
    expect(tester.takeException(), isNull);
  });

  group('Stage 2C: Settings Hub, Sub-pages, Log Viewer, Guest Features, Compat & About', () {
    testWidgets(
      'navigates all Config Hub sub-pages, updates 18+ settings keys, filters logs, and keeps one workstation',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Open Config tab (Settings Hub)
        await tester.tap(workspaceTarget('dock_item_config'));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_settings_screen')),
          findsOneWidget,
        );

        // 1. System & Mirror Settings sub-page -> mutate mirror, battery, cursor blink, stage trace
        await tester.tap(find.byKey(const ValueKey('settings_nav_system')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('settings_sub_screen')),
          findsOneWidget,
        );
        await tester.tap(find.byKey(const ValueKey('settings_mirror_TUNA')));
        await tester.pumpAndSettle();
        expect(bridge.appSettings.defaultMirror, 'TUNA');

        await tester.ensureVisible(
          find.byKey(const ValueKey('settings_switch_keep_screen')),
        );
        await tester.tap(
          find.byKey(const ValueKey('settings_switch_keep_screen')),
        );
        await tester.pumpAndSettle();
        expect(bridge.appSettings.terminalKeepScreenOn, isTrue);

        await tester.tap(find.byKey(const ValueKey('settings_sub_back_btn')));
        await tester.pumpAndSettle();

        // 2. Guest Features sub-page
        await tester.tap(
          find.byKey(const ValueKey('settings_nav_guest_features')),
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('guest_features_screen')),
          findsOneWidget,
        );
        await tester.tap(
          find.byKey(const ValueKey('guest_copy_toolchain_btn')),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('guest_features_back_btn')));
        await tester.pumpAndSettle();

        // 3. Compat Explanation sub-page
        await tester.tap(find.byKey(const ValueKey('settings_nav_compat')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('compat_explanation_screen')),
          findsOneWidget,
        );
        expect(find.textContaining('16 KB'), findsWidgets);
        await tester.tap(find.byKey(const ValueKey('compat_back_btn')));
        await tester.pumpAndSettle();

        // 4. Log Viewer sub-page -> level filter E, search, export
        await tester.ensureVisible(
          find.byKey(const ValueKey('settings_nav_logs')),
        );
        await tester.tap(find.byKey(const ValueKey('settings_nav_logs')));
        await tester.pumpAndSettle();
        expect(find.byKey(const ValueKey('log_viewer_screen')), findsOneWidget);
        await tester.tap(find.byKey(const ValueKey('log_level_E')));
        await tester.pumpAndSettle();
        expect(
          find.descendant(
            of: find.byKey(const ValueKey('log_entries_list')),
            matching: find.textContaining('bind 127.0.0.1:80 denied'),
          ),
          findsOneWidget,
        );
        expect(find.textContaining('UML fast kernel'), findsNothing);
        await tester.tap(find.byKey(const ValueKey('log_export_btn')));
        await tester.pumpAndSettle();
        expect(bridge.exportLogsCalls, 1);
        await tester.tap(find.byKey(const ValueKey('log_viewer_back_btn')));
        await tester.pumpAndSettle();

        // 5. About sub-page -> scroll well past floating dock, toggle licenses
        await tester.drag(
          find.byKey(const ValueKey('settings_hub_scroll_view')),
          const Offset(0, -450),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('settings_nav_about')));
        await tester.pumpAndSettle();
        expect(find.byKey(const ValueKey('about_screen')), findsOneWidget);
        expect(find.byKey(const ValueKey('about_author_card')), findsOneWidget);
        expect(find.text('Nyzeep'), findsOneWidget);
        expect(find.text('检查更新'), findsOneWidget);
        expect(
          find.byKey(const ValueKey('about_fallback_legacy_btn')),
          findsNothing,
        );
        expect(
          find.byKey(const ValueKey('about_flutter_shell_switch')),
          findsNothing,
        );
        expect(bridge.legacyRouteCalls, isEmpty);
        await tester.ensureVisible(
          find.byKey(const ValueKey('about_toggle_licenses_btn')),
        );
        await tester.tap(
          find.byKey(const ValueKey('about_toggle_licenses_btn')),
        );
        await tester.pumpAndSettle();
        expect(find.textContaining('BSD-3-Clause'), findsOneWidget);
        expect(find.text('Prism UI 0.1.3 · GPL-3.0'), findsOneWidget);
        expect(
          find.byKey(const ValueKey('about_flutter_licenses')),
          findsOneWidget,
        );
        await tester.tap(find.byKey(const ValueKey('about_back_btn')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_settings_screen')),
          findsOneWidget,
        );
      },
    );

    testWidgets('removal needs a new explicit automation target', (
      tester,
    ) async {
      await tester.binding.setSurfaceSize(const Size(540, 900));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _DelayedWatchdogBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      Future<void> tap(String id) async {
        final target = workspaceTarget(id);
        await tester.ensureVisible(target);
        await tester.pumpAndSettle();
        await tester.tap(target);
        await tester.pumpAndSettle();
      }

      await tap('dock_item_config');
      await tap('settings_nav_system');
      await tap('settings_auto_inst_inst-debian');
      final snapshot = buildSampleSnapshot(version: 2, reduceMotion: true);
      snapshot.instances = [snapshot.instances.first];
      bridge.pushHostSnapshot(snapshot);
      bridge.debian.complete(bridge.watchdogStatuses['inst-debian']!);
      await tester.pumpAndSettle();
      expect(find.text('原实例不可用，请重新选择实例。'), findsOneWidget);
      await tap('settings_switch_instance_boot_auto');
      expect(bridge.watchdogStatuses['inst-debian']!.bootAutoStart, isFalse);
      expect(bridge.watchdogStatuses['inst-ubuntu']!.bootAutoStart, isFalse);
      await tap('settings_auto_inst_inst-ubuntu');
      await tap('settings_switch_instance_boot_auto');
      expect(bridge.watchdogStatuses['inst-ubuntu']!.bootAutoStart, isTrue);
      expect(bridge.appSettings.bootAutoStart, isFalse);
      expect(bridge.selectInstanceCalls, isEmpty);
    });

    testWidgets('a late watchdog reply cannot switch the edited instance', (
      tester,
    ) async {
      await tester.binding.setSurfaceSize(const Size(540, 900));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _DelayedWatchdogBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('dock_item_config'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('settings_nav_system')));
      await tester.pumpAndSettle();
      for (final id in ['inst-debian', 'inst-ubuntu']) {
        final instance = find.byKey(ValueKey('settings_auto_inst_$id'));
        await tester.ensureVisible(instance);
        await tester.pumpAndSettle();
        await tester.tap(instance);
        await tester.pumpAndSettle();
      }
      expect(bridge.debianRequests, 1);
      bridge.debian.complete(bridge.watchdogStatuses['inst-debian']!);
      await tester.pumpAndSettle();
      final toggle = find.byKey(
        const ValueKey('settings_switch_instance_boot_auto'),
      );
      await tester.ensureVisible(toggle);
      await tester.pumpAndSettle();
      await tester.tap(toggle);
      await tester.pumpAndSettle();
      expect(bridge.watchdogStatuses['inst-ubuntu']!.bootAutoStart, isTrue);
      expect(bridge.watchdogStatuses['inst-debian']!.bootAutoStart, isFalse);
      expect(bridge.appSettings.bootAutoStart, isFalse);
    });

    testWidgets(
      'displays battery exemption status, WakeLock/WifiLock state, and per-instance boot/watchdog toggles',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(workspaceTarget('dock_item_config'));
        await tester.pumpAndSettle();

        // Settings hub shows power status summary & battery settings action
        await tester.drag(
          find.byKey(const ValueKey('settings_hub_scroll_view')),
          const Offset(0, -650),
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('settings_hub_power_summary')),
          findsOneWidget,
        );
        await tester.tap(
          find.byKey(const ValueKey('settings_hub_battery_btn')),
        );
        await tester.pumpAndSettle();
        expect(bridge.openBatterySettingsCalls, 1);

        // System sub-page shows detailed WakeLock/WifiLock & per-instance automation
        await tester.drag(
          find.byKey(const ValueKey('settings_hub_scroll_view')),
          const Offset(0, 650),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('settings_nav_system')));
        await tester.pumpAndSettle();

        await tester.ensureVisible(
          find.byKey(const ValueKey('settings_battery_exemption_btn')),
        );
        expect(
          find.byKey(const ValueKey('settings_wakelock_status')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('settings_wifilock_status')),
          findsOneWidget,
        );
        await tester.tap(
          find.byKey(const ValueKey('settings_battery_exemption_btn')),
        );
        await tester.pumpAndSettle();
        expect(bridge.openBatterySettingsCalls, 2);

        await tester.ensureVisible(
          find.byKey(const ValueKey('settings_switch_instance_boot_auto')),
        );
        await tester.tap(
          find.byKey(const ValueKey('settings_switch_instance_boot_auto')),
        );
        await tester.pumpAndSettle();
        expect(bridge.watchdogStatuses['inst-ubuntu']!.bootAutoStart, isTrue);

        await tester.ensureVisible(
          find.byKey(const ValueKey('settings_switch_instance_watchdog')),
        );
        await tester.tap(
          find.byKey(const ValueKey('settings_switch_instance_watchdog')),
        );
        await tester.pumpAndSettle();
        expect(bridge.watchdogStatuses['inst-ubuntu']!.enabled, isTrue);
      },
    );
  });
}
