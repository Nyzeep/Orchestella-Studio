import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_feature_lens.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_surface_card.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/primary_instance_deck.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Finder key(String id) => workspaceTarget(id);
  Finder startingWith(String prefix) => find.byWidgetPredicate((widget) {
    final key = widget.key;
    return key is ValueKey<String> && key.value.startsWith(prefix);
  }, skipOffstage: false);

  Future<void> show(
    WidgetTester tester,
    FakeWorkspaceBridgeService bridge, {
    OrchestellaGlassHostController? controller,
  }) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(
      OrchestellaFlutterApp(
        bridgeService: bridge,
        glassHostController: controller,
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets(
    '100 instances stay searchable with bounded initial card counts',
    (tester) async {
      final sample = buildSampleSnapshot(
        reduceMotion: true,
        glassTier: GlassTierValue.solid,
      );
      final instances = [
        sample.instances.first,
        for (var i = 1; i < 100; i++)
          InstanceSummary.decode(sample.instances[1].encode())
            ..id = 'lab-$i'
            ..name = 'Linux lab $i',
      ];
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: copySnapshot(sample, instances: instances),
      );
      await show(tester, bridge);
      final shortcuts = startingWith('switch_instance_').evaluate().length;
      await tester.binding.setSurfaceSize(const Size(360, 800));
      await tester.pumpAndSettle();
      expect(
        tester.getCenter(key('workstation_all_instances_btn')).dy,
        closeTo(tester.getCenter(key('recent_expand_btn')).dy, .5),
      );
      await tester.tap(key('workstation_all_instances_btn'));
      await tester.pumpAndSettle();
      expect(
        tester.getCenter(key('instance_primary_inst-ubuntu')).dy,
        closeTo(tester.getCenter(key('instance_stop_btn_inst-ubuntu')).dy, .5),
      );
      final cards = startingWith('instance_card_').evaluate().length;
      debugPrint('100 instances: $shortcuts shortcuts, $cards mounted cards');
      expect(shortcuts, 2);
      expect(cards, inInclusiveRange(1, 10));
      expect(key('instance_card_lab-99'), findsNothing);
      await tester.enterText(key('instances_search_field'), 'lab 99');
      await tester.pumpAndSettle();
      expect(key('instance_card_lab-99'), findsOneWidget);
      await tester.tap(key('instance_primary_lab-99'));
      await tester.pumpAndSettle();
      expect(bridge.startInstanceCalls, ['lab-99']);
    },
  );

  testWidgets('telemetry does not rebuild the app theme or session controls', (
    tester,
  ) async {
    final sample = buildSampleSnapshot(reduceMotion: true);
    final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
    await show(tester, bridge);
    final app = tester.widget<prism.PrismApp>(find.byType(prism.PrismApp));
    final deck = tester.widget<PrimaryInstanceDeck>(
      find.byType(PrimaryInstanceDeck),
    );
    bridge.pushHostSnapshot(
      buildSampleSnapshot(
        version: 2,
        reduceMotion: true,
        telemetryKnown: false,
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('未采样'), findsNWidgets(3));
    expect(
      tester.widget<prism.PrismApp>(find.byType(prism.PrismApp)),
      same(app),
    );
    expect(
      tester.widget<PrimaryInstanceDeck>(find.byType(PrimaryInstanceDeck)),
      same(deck),
    );
    bridge.pushHostSnapshot(
      buildSampleSnapshot(
        version: 3,
        isDark: false,
        reduceMotion: true,
        primaryStatus: InstanceStatus.stopped,
      ),
    );
    await tester.pumpAndSettle();
    expect(
      tester
          .widget<prism.PrismApp>(find.byType(prism.PrismApp))
          .theme!
          .brightness,
      Brightness.light,
    );
    expect(find.text('启动实例'), findsOneWidget);
  });

  testWidgets('session state and controls stay inside the same face', (
    tester,
  ) async {
    await show(
      tester,
      FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      ),
    );
    for (final width in [412.0, 320.0]) {
      await tester.binding.setSurfaceSize(Size(width, 850));
      await tester.pumpAndSettle();
      final face = find.descendant(
        of: find.byType(PrimaryInstanceDeck),
        matching: find.byType(OpticalSurfaceCard),
      );
      final bounds = tester.getRect(face).deflate(6);
      for (final id in [
        'primary_status_pill',
        'primary_cta_btn',
        'primary_utility_grip',
      ]) {
        final control = find.descendant(of: face, matching: key(id));
        expect(control, findsOneWidget, reason: id);
        final rect = tester.getRect(control);
        expect(bounds.contains(rect.topLeft), isTrue, reason: id);
        expect(bounds.contains(rect.bottomRight), isTrue, reason: id);
      }
    }
  });

  testWidgets('navigation captures a narrow strip and tracks window changes', (
    tester,
  ) async {
    final controller = OrchestellaGlassHostController();
    addTearDown(controller.dispose);
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: true),
    );
    await show(tester, bridge, controller: controller);
    void checkRegion() {
      final capture = prism.LiquidGlassHost.debugLastCapture!;
      final dock = tester.getRect(key('floating_glass_dock_pane'));
      expect(
        capture.panes.any((pane) {
          final size = pane.pane.size;
          return (size.width - dock.width).abs() < 2 &&
              (size.height - dock.height).abs() < 2;
        }),
        isTrue,
        reason: 'expected dock $dock in ${capture.panes.map((p) => p.pane)}',
      );
      expect(capture.panes.length, lessThanOrEqualTo(4));
    }

    checkRegion();
    await tester.binding.setSurfaceSize(const Size(960, 540));
    await tester.pumpAndSettle();
    checkRegion();
  });

  testWidgets('narrow navigation fits five targets and wide lists reflow', (
    tester,
  ) async {
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: true),
    );
    await show(tester, bridge);
    await tester.binding.setSurfaceSize(const Size(320, 680));
    await tester.pumpAndSettle();
    expect(key('dock_scroll_strip'), findsNothing);
    var edge = 0.0;
    for (final tab in [
      'workstation',
      'instances',
      'hardware',
      'distros',
      'config',
    ]) {
      final target = tester.getRect(key('dock_item_$tab'));
      expect(target.width, greaterThanOrEqualTo(48));
      expect(target.height, greaterThanOrEqualTo(48));
      expect(target.left, greaterThanOrEqualTo(edge - .01));
      expect(target.right, lessThanOrEqualTo(320));
      edge = target.right;
    }
    await tester.tap(key('dock_item_instances'));
    await tester.pumpAndSettle();
    final a = key('instance_card_inst-ubuntu');
    final b = key('instance_card_inst-debian');
    expect(tester.getTopLeft(b).dy, greaterThan(tester.getTopLeft(a).dy));
    await tester.binding.setSurfaceSize(const Size(960, 620));
    await tester.pumpAndSettle();
    expect(tester.getTopLeft(b).dy, tester.getTopLeft(a).dy);
    expect(tester.getTopLeft(b).dx, greaterThan(tester.getTopRight(a).dx));
    await tester.tap(key('instance_detail_btn_inst-debian'));
    await tester.pumpAndSettle();
    expect(key('instance_detail_inst-debian'), findsOneWidget);
  });

  testWidgets('status filters share a row with stable tappable slots', (
    tester,
  ) async {
    await show(
      tester,
      FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.disconnected,
        ),
      ),
    );
    await tester.binding.setSurfaceSize(const Size(320, 720));
    await tester.tap(key('dock_item_instances'));
    await tester.pumpAndSettle();
    // The two grouped toolbars can use glass. Never allocate a per-row
    // backdrop texture in the unbounded lazily built catalog.
    final rows = startingWith('instance_card_');
    expect(rows, findsWidgets);
    expect(
      find.descendant(of: rows, matching: find.byType(OpticalFeatureLens)),
      findsNothing,
    );
    final targets = [
      for (final id in ['all', 'running', 'stopped', 'abnormal'])
        key('instances_filter_$id'),
    ];
    final slots = targets.map(tester.getRect).toList();
    for (final slot in slots) {
      expect(slot.width, greaterThanOrEqualTo(48));
      expect(slot.height, greaterThanOrEqualTo(48));
      expect(slot.center.dy, slots.first.center.dy);
    }
    for (final index in [1, 3, 0, 2]) {
      await tester.tap(targets[index]);
      await tester.pump(const Duration(milliseconds: 70));
      expect(targets.map(tester.getRect), orderedEquals(slots));
    }
    await tester.pumpAndSettle();
    expect(key('instance_card_inst-debian'), findsOneWidget);
    expect(key('instance_card_inst-ubuntu'), findsNothing);
  });

  testWidgets('interrupted dock travel follows the last tap with no shader', (
    tester,
  ) async {
    final controller = OrchestellaGlassHostController(
      forceShaderUnavailable: true,
    );
    addTearDown(controller.dispose);
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(
        primaryStatus: InstanceStatus.stopped,
      ),
    );
    await show(tester, bridge, controller: controller);
    final dock = find.byType(prism.FloatingNavigationBar);
    expect(dock, findsOneWidget);
    for (final (tab, ms) in [
      ('config', 65),
      ('instances', 130),
      ('distros', 195),
      ('hardware', 40),
      ('config', 40),
    ]) {
      await tester.tap(key('dock_item_$tab'));
      await tester.pump();
      await tester.pump(Duration(milliseconds: ms));
      expect(
        tester.widget<Semantics>(key('dock_item_$tab')).properties.selected,
        isTrue,
      );
      expect(
        find.descendant(of: dock, matching: find.byType(prism.LiquidGlass)),
        findsNothing,
      );
    }
    await tester.pumpAndSettle();
    expect(tester.widget<prism.FloatingNavigationBar>(dock).selectedIndex, 4);
    expect(key('shell_settings_screen'), findsOneWidget);
    expect(
      tester
          .widget<prism.LiquidGlassHost>(find.byType(prism.LiquidGlassHost))
          .enabled,
      isFalse,
    );
    expect(bridge.legacyRouteCalls, isEmpty);
  });

  testWidgets(
    'a programmatic scroll keeps capture and a tab change clears the scroll state',
    (tester) async {
      final controller = OrchestellaGlassHostController();
      addTearDown(controller.dispose);
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      await show(tester, bridge, controller: controller);
      await tester.tap(key('dock_item_distros'));
      await tester.pumpAndSettle();
      await tester.pump(const Duration(milliseconds: 250));
      await tester.pumpAndSettle();
      final state = tester.state<ScrollableState>(
        find
            .descendant(
              of: key('distros_scroll_view'),
              matching: find.byType(Scrollable),
            )
            .first,
      );
      bool capturing() => tester
          .widget<prism.LiquidGlassHost>(find.byType(prism.LiquidGlassHost))
          .enabled;
      expect(capturing(), isTrue);
      final scroll = state.position.animateTo(
        state.position.maxScrollExtent,
        duration: const Duration(milliseconds: 600),
        curve: Curves.linear,
      );
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 300));
      expect(controller.hotScrollActive, isTrue);
      expect(capturing(), isTrue);
      await tester.tap(key('dock_item_workstation'));
      await tester.pumpAndSettle();
      await scroll;
      await tester.pump(const Duration(milliseconds: 250));
      await tester.pumpAndSettle();
      expect(controller.hotScrollActive, isFalse);
      expect(capturing(), isTrue);
    },
  );
}
