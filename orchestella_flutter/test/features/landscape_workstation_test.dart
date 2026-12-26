import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_surface_card.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/floating_glass_dock.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/primary_instance_deck.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

final _dock = workspaceTarget('floating_glass_dock_pane');
Finder _key(String id) => workspaceTarget(id);

Future<GlobalKey> _show(
  WidgetTester t, {
  bool left = true,
  bool dark = true,
  bool lowRam = false,
  bool highContrast = false,
  bool reduceTransparency = false,
  bool poorContrast = false,
  bool sampled = true,
  double scale = 1,
  GlassTierValue tier = GlassTierValue.full,
  OrchestellaGlassHostController? controller,
}) async {
  t.view.devicePixelRatio = 1;
  t.view.physicalSize = const Size(800, 360);
  t.view.padding = t.view.viewPadding = FakeViewPadding(
    left: left ? 30 : 0,
    right: left ? 0 : 30,
    top: 30,
    bottom: 4,
  );
  t.platformDispatcher.textScaleFactorTestValue = scale;
  addTearDown(t.view.reset);
  addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
  final snapshot = buildSampleSnapshot(
    primaryStatus: InstanceStatus.stopped,
    telemetryKnown: sampled,
    isDark: dark,
    glassTier: tier,
    lowRamDevice: lowRam,
    highContrast: highContrast,
    reduceTransparency: reduceTransparency,
  );
  if (poorContrast) {
    snapshot.theme =
        buildThemeTokens(
            isDark: false,
            surfaceOpacityPercent: 60,
            terminalScrimAlpha: 0x52,
            glassTier: GlassTierValue.light,
          )
          ..textDimArgb = 0xFF6F687B
          ..backgroundArgb = 0xFF404050;
  }
  snapshot.instances[0]
    ..name = 'Debian 13'
    ..hostname = 'vm-uml-debian'
    ..distroId = 'debian'
    ..engineLabel = 'UML 独立内核';
  snapshot.instances[1]
    ..name = 'Debian 13'
    ..statusDetail = '内容可换行，磁盘尚未就绪。请在详情中检查上次操作的状态后重试。';
  if (!left) snapshot.telemetry.ramKnown = false;
  final boundary = GlobalKey();
  await t.pumpWidget(
    RepaintBoundary(
      key: boundary,
      child: OrchestellaFlutterApp(
        bridgeService: FakeWorkspaceBridgeService(initialSnapshot: snapshot),
        glassHostController: controller,
      ),
    ),
  );
  await t.pumpAndSettle();
  return boundary;
}

Future<void> _capture(WidgetTester t, GlobalKey key, String name) async {
  final base = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
  if (base == null) return;
  await t.runAsync(() async {
    final layer =
        key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final image = await layer.toImage(pixelRatio: 3);
    final data = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    final dir = Directory('$base/landscape')..createSync(recursive: true);
    File('${dir.path}/$name.png').writeAsBytesSync(data!.buffer.asUint8List());
  });
}

void _level(Rect first, Rect next) {
  expect(next.top, closeTo(first.top, .1));
  expect(next.bottom, closeTo(first.bottom, .1));
  expect(first.right, lessThan(next.left));
}

Future<void> _select(WidgetTester t, String tab) async {
  final target = _key('dock_item_$tab');
  await t.tap(target);
  await t.pumpAndSettle();
  expect(t.widget<Semantics>(target).properties.selected, isTrue);
  expect(t.takeException(), isNull);
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  for (final left in [true, false]) {
    testWidgets('level session, meters and labeled dock, left cutout=$left', (
      t,
    ) async {
      final boundary = await _show(t, left: left, dark: left);
      final session = t.getRect(find.byType(PrimaryInstanceDeck));
      expect(t.widget<Text>(_key('primary_instance_name')).data, 'Debian 13');
      expect(
        t.widget<Text>(_key('primary_engine')).data,
        'vm-uml-debian · UML 独立内核',
      );
      for (final slot in ['cpu', 'ram', 'storage']) {
        final gauge = _key('telemetry_${slot}_slot');
        _level(session, t.getRect(gauge));
        _level(
          session,
          t.getRect(
            find.descendant(
              of: gauge,
              matching: find.byType(OpticalSurfaceCard),
            ),
          ),
        );
        expect(gauge.hitTestable(), findsOneWidget);
      }
      final bar = t.getRect(_dock);
      expect(bar.center.dx, closeTo(left ? 415 : 385, .01));
      expect(bar.width, lessThanOrEqualTo(560));
      expect(bar.bottom, lessThanOrEqualTo(356));
      expect(t.getRect(_key('primary_cta_btn')).bottom, lessThan(bar.top));
      final history = t.getRect(_key('workstation_history_section'));
      expect(history.left, session.left);
      expect(history.top, lessThan(bar.top - 16));
      expect(history.bottom, lessThanOrEqualTo(bar.top - 8));
      for (final id in [
        'switch_instance_inst-debian',
        'switch_instance_inst-alpine',
        'recent_clear_btn',
        'workstation_all_instances_btn',
      ]) {
        expect(t.getRect(_key(id)).bottom, lessThanOrEqualTo(bar.top - 8));
        expect(_key(id).hitTestable(), findsOneWidget);
      }
      expect(
        t.getRect(_key('resource_kind_tabs')).top,
        greaterThanOrEqualTo(bar.bottom),
      );
      expect(
        t.widget<RawScrollbar>(find.byType(RawScrollbar)).thumbVisibility,
        isTrue,
      );
      for (final tab in kWorkstationDockItems) {
        final item = _key('dock_item_${tab.keyId}');
        expect(t.getSize(item).shortestSide, greaterThanOrEqualTo(48));
        expect(
          find.descendant(of: item, matching: find.text(tab.label)),
          findsOneWidget,
        );
      }
      expect(t.getRect(_key('workstation_scroll_view')).overlaps(bar), isTrue);
      expect(
        prism.LiquidGlassHost.debugLastCapture!.panes.any(
          (p) =>
              (p.pane.width - bar.width).abs() < 2 &&
              (p.pane.height - bar.height).abs() < 2,
        ),
        isTrue,
      );
      debugPrint('session $session dock $bar history $history');
      await _capture(t, boundary, left ? 'home-dark' : 'home-light');
      final scroll = Scrollable.of(
        t.element(_key('workstation_history_section')),
      ).position;
      scroll.jumpTo(80);
      await t.pumpAndSettle();
      expect(t.getRect(_key('resource_kind_tabs')).overlaps(bar), isTrue);
      if (left) {
        scroll.jumpTo(130);
        await t.pumpAndSettle();
        expect(t.getRect(_key('resource_bars')).overlaps(bar), isTrue);
        await _capture(t, boundary, 'home-scroll');
      }
      scroll.jumpTo(0);
      await t.pumpAndSettle();
      await t.tap(_key('telemetry_ram_slot'));
      await t.pumpAndSettle();
      expect(_key('resource_overview').hitTestable(), findsOneWidget);
      await t.tap(_key('resource_overview'));
      await t.pumpAndSettle();
      _level(
        t.getRect(find.byType(PrimaryInstanceDeck)),
        t.getRect(_key('telemetry_ram_slot')),
      );
    });
  }

  testWidgets(
    'five scroll tails clear glass and paired controls stay aligned',
    (t) async {
      final boundary = await _show(t);
      Rect card(String key) => t.getRect(
        find
            .ancestor(of: _key(key), matching: find.byType(OpticalSurfaceCard))
            .first,
      );
      Future<void> bottom(String screen, String tail) async {
        final viewport = _key(screen);
        final scroller = find
            .descendant(of: viewport, matching: find.byType(Scrollable))
            .first;
        final position = t.state<ScrollableState>(scroller).position;
        expect(t.getRect(viewport).overlaps(t.getRect(_dock)), isTrue);
        for (var i = 0; i < 2; i++) {
          position.jumpTo(position.maxScrollExtent);
          await t.pumpAndSettle();
        }
        final rect = t.getRect(_key(tail));
        expect(
          rect.bottom,
          lessThanOrEqualTo(t.getRect(_dock).top - 8),
          reason: tail,
        );
        expect(rect.bottom, greaterThan(30), reason: tail);
      }

      await bottom('workstation_scroll_view', 'workstation_recommendation');
      await _select(t, 'instances');
      await _capture(t, boundary, 'instances');
      expect(
        t.getRect(_key('instances_filter_all')).center.dy,
        closeTo(t.getRect(_key('instances_search_field')).center.dy, 1),
      );
      _level(
        t.getRect(_key('instance_card_inst-ubuntu')),
        t.getRect(_key('instance_card_inst-debian')),
      );
      _level(
        t.getRect(_key('instance_primary_inst-ubuntu')),
        t.getRect(_key('instance_primary_inst-debian')),
      );
      await bottom('instances_scroll_view', 'instance_card_inst-alpine');
      expect(
        _key('instance_primary_inst-alpine').hitTestable(),
        findsOneWidget,
      );
      await _select(t, 'hardware');
      await _capture(t, boundary, 'hardware');
      _level(card('hardware_ram_available'), card('engine_matrix_uml_fast'));
      await t.tap(_key('engine_matrix_uml_fast'));
      await t.pumpAndSettle();
      _level(card('hardware_ram_available'), card('engine_matrix_uml_fast'));
      await bottom('hardware_scroll_view', 'hardware_disk_quotas');
      await _select(t, 'distros');
      await _capture(t, boundary, 'distros');
      _level(
        t.getRect(_key('distro_card_ubuntu')),
        t.getRect(_key('distro_card_debian')),
      );
      await bottom('distros_scroll_view', 'distro_card_kali');
      await _select(t, 'config');
      _level(card('settings_nav_system'), card('settings_nav_logs'));
      _level(card('settings_nav_connections'), card('settings_nav_about'));
      await bottom('settings_hub_scroll_view', 'settings_server_base_card');
      await _capture(t, boundary, 'settings-end');
    },
  );

  for (final scale in [1.0, 2.0]) {
    testWidgets('search remains reachable with a 231 dp IME at ${scale}x', (
      t,
    ) async {
      await _show(t, left: scale == 1, scale: scale);
      await _select(t, 'instances');
      final field = _key('instances_search_field');
      await t.ensureVisible(field);
      await t.pumpAndSettle();
      await t.tap(field);
      t.view.viewInsets = const FakeViewPadding(bottom: 231);
      await t.pumpAndSettle();
      await t.enterText(field, 'deb');
      await t.pumpAndSettle();
      final rect = t.getRect(field);
      expect(rect.top, greaterThanOrEqualTo(30));
      expect(rect.bottom, lessThanOrEqualTo(129));
      expect(_key('dock_item_config').hitTestable(), findsNothing);
      expect(_key('instances_clear_search_btn').hitTestable(), findsOneWidget);
      await t.tap(_key('instances_clear_search_btn'));
      await t.pumpAndSettle();
      expect(t.widget<TextField>(field).focusNode!.hasFocus, isTrue);
      t.view.resetViewInsets();
      await t.pumpAndSettle();
      expect(_key('dock_item_config').hitTestable(), findsOneWidget);
    });
  }

  testWidgets('unavailable charts do not leave an empty page', (t) async {
    await _show(t, sampled: false);
    expect(_key('resource_bars'), findsNothing);
    expect(find.text('未采样'), findsNWidgets(3));
    final history = t.getRect(_key('workstation_history_section'));
    expect(
      t.getRect(_key('workstation_recommendation')).top - history.bottom,
      lessThanOrEqualTo(16),
    );
  });

  testWidgets('short IME leaves catalog and connection fields reachable', (
    t,
  ) async {
    await _show(t);
    for (final (tab, input) in [
      ('distros', 'distros_search_field'),
      ('hardware', 'ssh_label_input'),
    ]) {
      await _select(t, tab);
      if (tab == 'hardware') {
        await t.tap(_key('hardware_tab_ssh'));
        await t.pumpAndSettle();
      }
      final field = _key(input);
      await t.ensureVisible(field);
      await t.pumpAndSettle();
      await t.tap(field);
      t.view.viewInsets = const FakeViewPadding(bottom: 231);
      await t.pumpAndSettle();
      await t.enterText(field, 'lab');
      await t.pumpAndSettle();
      expect(t.getRect(field).top, greaterThanOrEqualTo(30), reason: input);
      expect(t.getRect(field).bottom, lessThanOrEqualTo(129), reason: input);
      expect(field.hitTestable(), findsOneWidget);
      t.view.resetViewInsets();
      await t.pumpAndSettle();
    }
  });

  for (final tier in OpticalGlassTier.values) {
    testWidgets('moving color crosses selected and idle compact cells: $tier', (
      t,
    ) async {
      final controller = OrchestellaGlassHostController(requestedTier: tier);
      final scroll = ScrollController();
      final key = GlobalKey();
      addTearDown(controller.dispose);
      addTearDown(scroll.dispose);
      await t.pumpWidget(
        RepaintBoundary(
          key: key,
          child: OpticalTheme(
            data: OpticalThemeData.darkDefault(),
            child: MaterialApp(
              home: OrchestellaGlassHost(
                controller: controller,
                autoAttachFrameMetrics: false,
                backdrop: ListView(
                  controller: scroll,
                  itemExtent: 200,
                  children: [
                    for (var i = 0; i < 6; i++)
                      ColoredBox(
                        color: i.isEven
                            ? const Color(0xffd82828)
                            : const Color(0xff2828d8),
                      ),
                  ],
                ),
                overlay: Center(
                  child: FloatingGlassDock(
                    compact: true,
                    activeKey: 'workstation',
                    onSelect: (_) {},
                  ),
                ),
              ),
            ),
          ),
        ),
      );
      await t.pumpAndSettle();
      // Sample within the selected fill and one unselected slot, clear of
      // text and the rim. Only the underlying scroll position changes.
      Future<List<int>?> channels() => t.runAsync(() async {
        final layer =
            key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
        final image = await layer.toImage();
        final bytes = await image.toByteData();
        final values = <int>[];
        for (final tab in ['workstation', 'instances']) {
          final rect = t.getRect(_key('dock_item_$tab'));
          final index =
              (rect.center.dx.floor() + (rect.top.ceil() + 8) * image.width) *
              4;
          values.add(bytes!.getUint8(index) - bytes.getUint8(index + 2));
        }
        image.dispose();
        return values;
      });
      final blue = (await channels())!;
      scroll.jumpTo(200);
      await t.pumpAndSettle();
      final red = (await channels())!;
      debugPrint('$tier selected/idle red minus blue $blue → $red');
      for (var i = 0; i < red.length; i++) {
        expect(
          red[i] - blue[i],
          tier == OpticalGlassTier.solid ? 0 : greaterThan(12),
        );
      }
    });
  }

  for (final mode in [
    'lowRam',
    'contrast',
    'opaque',
    'budget',
    'poorContrast',
  ]) {
    testWidgets('compact dock respects $mode fallback', (t) async {
      final controller = OrchestellaGlassHostController(
        initialFrameBudgetDowngraded: mode == 'budget',
      );
      addTearDown(controller.dispose);
      await _show(
        t,
        controller: controller,
        lowRam: mode == 'lowRam',
        highContrast: mode == 'contrast',
        reduceTransparency: mode == 'opaque',
        poorContrast: mode == 'poorContrast',
      );
      expect(
        find.descendant(of: _dock, matching: find.byType(prism.LiquidGlass)),
        findsNothing,
      );
      expect(
        find.descendant(
          of: _dock,
          matching: _key(mode == 'budget' ? 'optical_satin' : 'optical_solid'),
        ),
        findsOneWidget,
      );
      expect(
        t.getRect(_key('workstation_scroll_view')).overlaps(t.getRect(_dock)),
        isFalse,
      );
      for (final tab in ['instances', 'distros', 'hardware', 'config']) {
        await _select(t, tab);
        final id = tab == 'config' ? 'settings_hub' : tab;
        expect(
          t.getRect(_key('${id}_scroll_view')).overlaps(t.getRect(_dock)),
          isFalse,
        );
      }
    });
  }
}
