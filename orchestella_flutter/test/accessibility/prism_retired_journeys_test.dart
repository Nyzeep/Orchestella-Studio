import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

class _HardwareBridge extends FakeWorkspaceBridgeService {
  _HardwareBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  bool sampled = false;

  @override
  Future<HostHardwareInfoData> getHostHardwareInfo() async {
    final host = await super.getHostHardwareInfo();
    if (!sampled) {
      host.totalCores = 0;
      host.recommendedCores = 0;
    }
    host.availRamMb = sampled ? 0 : -1;
    host.storageAvailBytes = sampled ? 0 : -1;
    return host;
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<void> launch(
    WidgetTester tester,
    FakeWorkspaceBridgeService bridge, {
    Size viewport = const Size(412, 892),
  }) async {
    await tester.binding.setSurfaceSize(viewport);
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
  }

  Future<void> tap(WidgetTester tester, String id) async {
    final target = workspaceTarget(id);
    expect(target.hitTestable(), findsOneWidget, reason: id);
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  void expectAccessibleTarget(WidgetTester tester, String id) {
    final target = workspaceTarget(id);
    expect(target.hitTestable(), findsOneWidget, reason: id);
    final rect = tester.getRect(target);
    expect(rect.width, greaterThanOrEqualTo(48), reason: id);
    expect(rect.height, greaterThanOrEqualTo(48), reason: id);
  }

  testWidgets(
    'At 343dp and 130% text the dock and wizard preserve the scrolled catalog',
    (tester) async {
      tester.platformDispatcher.textScaleFactorTestValue = 1.3;
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      await launch(tester, bridge, viewport: const Size(343, 800));

      const pages = {
        'workstation': 'workstation_scroll_view',
        'instances': 'instances_scroll_view',
        'hardware': 'hardware_scroll_view',
        'distros': 'distros_scroll_view',
        'config': 'shell_settings_screen',
      };
      void expectOnly(String active) {
        for (final entry in pages.entries) {
          final id = 'dock_item_${entry.key}';
          expectAccessibleTarget(tester, id);
          final button = tester.widget<Semantics>(workspaceTarget(id));
          expect(button.properties.selected, entry.key == active, reason: id);
          expect(
            workspaceTarget(entry.value),
            entry.key == active ? findsOneWidget : findsNothing,
          );
        }
      }

      expectOnly('workstation');
      await tap(tester, 'dock_item_distros');
      final catalog = workspaceTarget('distros_scroll_view');
      final scrollable = find
          .descendant(of: catalog, matching: find.byType(Scrollable))
          .first;
      double offset() =>
          tester.state<ScrollableState>(scrollable).position.pixels;
      const install = 'distro_install_debian';
      await tester.scrollUntilVisible(
        workspaceTarget(install),
        180,
        scrollable: scrollable,
      );
      await tester.pumpAndSettle();
      final before = offset();
      expect(before, greaterThan(0));

      for (final tab in ['instances', 'hardware', 'config', 'distros']) {
        await tap(tester, 'dock_item_$tab');
        expectOnly(tab);
      }
      expect(offset(), closeTo(before, .5));
      await tap(tester, install);
      expectAccessibleTarget(tester, 'wizard_back_btn');
      expect(
        find.descendant(
          of: workspaceTarget('wizard_selected_summary'),
          matching: find.text('Debian 12 Bookworm'),
        ),
        findsOneWidget,
      );
      expect(workspaceTarget('wizard_native_install'), findsOneWidget);
      expect(workspaceTarget('workstation_floating_dock'), findsNothing);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(workspaceTarget('create_instance_wizard_screen'), findsNothing);
      expectOnly('distros');
      expect(offset(), closeTo(before, .5));
      expect(workspaceTarget(install).hitTestable(), findsOneWidget);
      expect(bridge.nativeInstallRequests, isEmpty);
      expect(bridge.legacyRouteCalls, isEmpty);
    },
  );

  testWidgets(
    'Back discards an entered delete phrase and keeps the filtered instance',
    (tester) async {
      tester.platformDispatcher.textScaleFactorTestValue = 1.3;
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      await launch(tester, bridge, viewport: const Size(343, 800));
      await tap(tester, 'dock_item_instances');
      await tap(tester, 'instances_filter_stopped');

      Future<void> openDelete() async {
        const more = 'instance_more_inst-debian';
        await tester.ensureVisible(workspaceTarget(more));
        await tester.pumpAndSettle();
        await tap(tester, more);
        await tap(tester, 'menu_action_delete');
      }

      await openDelete();
      final field = workspaceTarget('confirm_dialog_phrase_field');
      await tester.enterText(field, '确认删除');
      await tester.pump();
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(field, findsNothing);
      expect(workspaceTarget('instance_card_inst-debian'), findsOneWidget);
      expect(workspaceTarget('instance_card_inst-ubuntu'), findsNothing);
      await openDelete();
      final editor = find.descendant(
        of: field,
        matching: find.byType(EditableText),
      );
      expect(tester.widget<EditableText>(editor).controller.text, isEmpty);
      await tap(tester, 'confirm_dialog_cancel_btn');
      expect(bridge.deleteInstanceCalls, isEmpty);
      expect(bridge.legacyRouteCalls, isEmpty);
    },
  );

  testWidgets('Settings show action names and retain backup and power state', (
    tester,
  ) async {
    await launch(
      tester,
      FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      ),
    );
    await tap(tester, 'dock_item_config');
    for (final title in ['系统与镜像源', '诊断日志', '导出实例备份']) {
      expect(find.text(title), findsOneWidget);
    }
    for (final repeated in ['终端、动效与电池策略', '控制台与应用日志', '选择 ZIP 归档']) {
      expect(find.text(repeated), findsNothing);
    }
    expect(find.textContaining('请先关闭'), findsWidgets);
  });

  testWidgets('Hardware distinguishes absent readings from measured zero', (
    tester,
  ) async {
    final bridge = _HardwareBridge();
    await launch(tester, bridge);
    await tap(tester, 'dock_item_hardware');
    Finder within(String id, String label) => find.descendant(
      of: workspaceTarget('hardware_$id'),
      matching: find.text(label),
    );
    const capacities = ['ram_available', 'storage_available'];
    expect(within('cpu_recommended', '—'), findsOneWidget);
    for (final id in capacities) {
      expect(within(id, '—'), findsOneWidget);
      expect(within(id, '未采样'), findsOneWidget);
      expect(within(id, '0%'), findsNothing);
    }
    bridge.sampled = true;
    await tap(tester, 'hardware_refresh_btn');
    expect(within('cpu_recommended', '6 / 8 核'), findsNothing);
    for (var i = 0; i < 8; i++) {
      expect(workspaceTarget('cpu_core_$i'), findsOneWidget);
    }
    expect(workspaceTarget('cpu_core_8'), findsNothing);
    for (final id in ['cpu_recommended', ...capacities]) {
      final key = 'hardware_$id';
      expectAccessibleTarget(tester, key);
      expect(find.textContaining('总容量'), findsNothing);
      await tap(tester, key);
      expect(
        find.textContaining(id == 'cpu_recommended' ? '建议分配不超过 6 核' : '总容量'),
        findsOneWidget,
      );
      await tap(tester, 'hardware_resource_close');
    }
    for (final id in capacities) {
      expect(within(id, '未采样'), findsNothing);
      expect(within(id, '—'), findsNothing);
      expect(within(id, '0%'), findsOneWidget);
    }
  });

  testWidgets(
    'Back dismisses the preview before Studio and keeps wallpaper on Settings',
    (tester) async {
      const wallpaper = 'content://test/studio.png';
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          backgroundUri: wallpaper,
          surfaceOpacityPercent: 75,
          pureBlack: true,
          reduceMotion: true,
        ),
      );
      await launch(tester, bridge);
      await tap(tester, 'dock_item_config');
      await tap(tester, 'settings_open_theme_studio_btn');
      expectAccessibleTarget(tester, 'theme_studio_back_btn');
      await tap(tester, 'studio_mode_light');
      expect(bridge.currentSnapshot.theme.mode, ThemeModeValue.light);
      expect(bridge.currentSnapshot.theme.pureBlack, isFalse);
      expect(find.text('仅在深色模式下生效'), findsOneWidget);

      await tap(tester, 'studio_tab_material');
      final terminal = workspaceTarget('studio_terminal_palette_preview');
      expect(terminal, findsOneWidget);
      await tester.ensureVisible(workspaceTarget('studio_preview_button'));
      await tester.pumpAndSettle();
      await tap(tester, 'studio_preview_button');
      expect(workspaceTarget('confirm_dialog_cancel_btn'), findsOneWidget);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(workspaceTarget('confirm_dialog_cancel_btn'), findsNothing);
      expect(terminal, findsOneWidget);
      expect(workspaceTarget('shell_settings_screen'), findsNothing);

      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(workspaceTarget('workstation_theme_studio_screen'), findsNothing);
      expect(workspaceTarget('shell_settings_screen'), findsOneWidget);
      expect(bridge.currentSnapshot.theme.backgroundUri, wallpaper);
      expect(bridge.currentSnapshot.theme.surfaceOpacityPercent, 75);
      expect(bridge.currentSnapshot.theme.mode, ThemeModeValue.light);
      expect(bridge.legacyRouteCalls, isEmpty);
    },
  );
}
