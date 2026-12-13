import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/workstation_transitions.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<WorkstationViewModel> launch(
    WidgetTester tester, {
    bool still = false,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(412, 892);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: still),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 750));
    return tester
        .widget<WorkstationScreen>(find.byType(WorkstationScreen))
        .viewModel;
  }

  double entrance(WidgetTester tester) {
    final fade = find
        .descendant(
          of: find.byType(WorkstationTabs),
          matching: find.byType(prism.LiquidGlassFade),
        )
        .first;
    return tester.widget<prism.LiquidGlassFade>(fade).opacity.value;
  }

  testWidgets(
    '80ms retarget keeps the app, dock and atlas stable without outgoing pages',
    (tester) async {
      final vm = await launch(tester);
      final app = tester.widget<prism.PrismApp>(find.byType(prism.PrismApp));
      final atlas = tester.element(find.byType(prism.LiquidGlassHost));
      final dock = tester.element(workspaceTarget('workstation_floating_dock'));
      final home = tester.widget(workspaceTarget('workstation_scroll_view'));
      final config = workspaceTarget('shell_settings_screen');
      expect(
        find.byKey(
          const ValueKey('shell_settings_screen'),
          skipOffstage: false,
        ),
        findsNothing,
      );

      await tester.tap(workspaceTarget('dock_item_config'));
      await tester.pump();
      expect(vm.activeTab, 'config');
      final settings = tester.widget(config);
      expect(entrance(tester), lessThan(1));
      await tester.pump(const Duration(milliseconds: 80));
      final mid = entrance(tester);
      expect(mid, lessThan(1));
      await tester.tap(workspaceTarget('dock_item_workstation'));
      await tester.pump();
      expect(vm.activeTab, 'workstation');
      expect(entrance(tester), closeTo(mid, .001));
      expect(config, findsNothing);
      expect(
        tester.widget(workspaceTarget('workstation_scroll_view')),
        same(home),
      );

      for (final id in [
        'distros',
        'hardware',
        'config',
        'instances',
        'config',
      ]) {
        vm.selectTab(id);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 80));
        expect(vm.activeTab, id);
        final slots = tester.widgetList<Offstage>(
          find.byWidgetPredicate(
            (w) =>
                w is Offstage && w.key.toString().contains('workstation_slot_'),
            skipOffstage: false,
          ),
        );
        expect(slots.length, lessThanOrEqualTo(5));
        expect(slots.where((slot) => !slot.offstage), hasLength(1));
      }
      await tester.pump(const Duration(milliseconds: 200));
      expect(entrance(tester), 1);
      expect(tester.widget(config), same(settings));
      expect(
        tester.widget<prism.PrismApp>(find.byType(prism.PrismApp)),
        same(app),
      );
      expect(tester.element(find.byType(prism.LiquidGlassHost)), same(atlas));
      expect(
        tester.element(workspaceTarget('workstation_floating_dock')),
        same(dock),
      );
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'reduce motion settles immediately and search survives tabs and detail back',
    (tester) async {
      final vm = await launch(tester);
      vm.selectTab('instances');
      await tester.pump();
      expect(entrance(tester), lessThan(1));
      vm.setElasticMotionEnabled(false);
      await tester.pump();
      expect(entrance(tester), 1);
      final field = workspaceTarget('instances_search_field');
      await tester.enterText(field, 'Debian');
      await tester.pump();
      final editor = tester.widget<TextField>(field);
      vm.selectTab('config');
      await tester.pump();
      expect(entrance(tester), 1);
      expect(field, findsNothing);
      expect(editor.focusNode!.hasFocus, isFalse);
      vm.selectTab('instances');
      await tester.pump();
      expect(
        tester.widget<TextField>(field).controller,
        same(editor.controller),
      );
      vm.openInstanceDetail('inst-debian');
      await tester.pumpAndSettle();
      expect(field, findsNothing);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(field).controller!.text, 'Debian');
      expect(vm.hasOpenSubpage, isFalse);
    },
  );

  testWidgets(
    'back only closes the visible route, not the resource detail beneath it',
    (tester) async {
      final vm = await launch(tester, still: true);
      await tester.tap(workspaceTarget('telemetry_ram_slot'));
      await tester.pumpAndSettle();
      expect(workspaceTarget('resource_overview'), findsOneWidget);
      vm.openThemeStudio();
      await tester.pumpAndSettle();
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(vm.hasOpenSubpage, isFalse);
      expect(workspaceTarget('resource_overview'), findsOneWidget);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(workspaceTarget('resource_overview'), findsNothing);
    },
  );
}
