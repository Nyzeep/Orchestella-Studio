import 'dart:ui' as ui;

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<FakeWorkspaceBridgeService> open(WidgetTester tester) async {
    await tester.binding.setSurfaceSize(const Size(343, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    tester.platformDispatcher.textScaleFactorTestValue = 1.3;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: true),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    return bridge;
  }

  testWidgets('five accessible destinations select exactly one Prism page', (
    tester,
  ) async {
    final bridge = await open(tester);
    const roots = {
      'instances': 'shell_instances_screen',
      'hardware': 'shell_hardware_screen',
      'distros': 'shell_distros_screen',
      'config': 'shell_settings_screen',
      'workstation': 'workstation_scroll_view',
    };
    for (final target in roots.keys) {
      await tester.tap(workspaceTarget('dock_item_$target'));
      await tester.pumpAndSettle();
      final labels = <String>{};
      for (final tab in roots.entries) {
        final item = workspaceTarget('dock_item_${tab.key}');
        final data = tester.getSemantics(item).getSemanticsData();
        expect(data.flagsCollection.isButton, isTrue);
        expect(data.hasAction(ui.SemanticsAction.tap), isTrue);
        expect(data.label.trim(), isNotEmpty);
        expect(labels.add(data.label), isTrue);
        final selected = tab.key == target;
        expect(
          data.flagsCollection.isSelected,
          selected ? ui.Tristate.isTrue : ui.Tristate.isFalse,
        );
        expect(
          workspaceTarget(tab.value),
          selected ? findsOneWidget : findsNothing,
        );
        final bounds = tester.getRect(item);
        expect(bounds.width, greaterThanOrEqualTo(48));
        expect(bounds.height, greaterThanOrEqualTo(48));
      }
    }
    expect(bridge.legacyRouteCalls, isEmpty);
    expect(bridge.startInstanceCalls, isEmpty);
    expect(bridge.openTerminalCalls, isEmpty);
  });

  testWidgets('resizing Theme Studio preserves the selected mode and parent', (
    tester,
  ) async {
    final bridge = await open(tester);
    await tester.tap(workspaceTarget('dock_item_config'));
    await tester.pumpAndSettle();
    await tester.tap(workspaceTarget('settings_open_theme_studio_btn'));
    await tester.pumpAndSettle();
    await tester.tap(workspaceTarget('studio_mode_light'));
    await tester.pumpAndSettle();
    expect(bridge.currentSnapshot.theme.isDark, isFalse);

    for (final size in [const Size(900, 520), const Size(343, 800)]) {
      await tester.binding.setSurfaceSize(size);
      await tester.pumpAndSettle();
      expect(workspaceTarget('workstation_theme_studio_screen'), findsOneWidget);
      expect(workspaceTarget('studio_tab_presets'), findsOneWidget);
      expect(bridge.currentSnapshot.theme.isDark, isFalse);
    }
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(workspaceTarget('workstation_theme_studio_screen'), findsNothing);
    expect(workspaceTarget('shell_settings_screen'), findsOneWidget);
    expect(bridge.legacyRouteCalls, isEmpty);
    expect(tester.takeException(), isNull);
  });
}
