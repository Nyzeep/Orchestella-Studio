import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/gestures.dart'
    show kMiddleMouseButton, kPrimaryMouseButton, kSecondaryMouseButton;
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/backdrop/workbench_backdrop.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/overlays/optical_overlays.dart';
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

class _MixedCatalog extends FakeWorkspaceBridgeService {
  _MixedCatalog()
    : super(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
          reduceMotion: true,
        ),
      );

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async {
    final entries = await super.listDistroCatalog();
    // Force a secondary notice on one side without depending on the live
    // distro policy or a particular release going out of support.
    entries[1]
      ..supportsUml = false
      ..supportsQemu = false
      ..localAssetReady = false
      ..localAssetSummary = '额外镜像说明，请核对配置。';
    return entries;
  }
}

Future<GlobalKey> _show(
  WidgetTester t, {
  bool left = true,
  bool dark = true,
  bool lowRam = false,
  bool highContrast = false,
  bool reduceTransparency = false,
  bool poorContrast = false,
  bool sampled = true,
  bool reduceMotion = false,
  String hostname = 'vm-uml-debian',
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
    reduceMotion: reduceMotion,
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
    ..hostname = hostname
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

Future<void> _openKeyboard(WidgetTester t, Finder field) async {
  await t.ensureVisible(field);
  await t.pumpAndSettle();
  await t.tap(field);
  await t.pump();
  const editing = TextEditingValue(
    text: '确认',
    selection: TextSelection.collapsed(offset: 1),
    composing: TextRange(start: 0, end: 2),
  );
  t.testTextInput.updateEditingValue(editing);
  await t.pump();
  final focus = FocusManager.instance.primaryFocus!;
  final editor = find.descendant(
    of: field,
    matching: find.byType(EditableText),
  );
  final original = t.state<EditableTextState>(editor);
  final padding = t.view.padding;
  t.view.padding = FakeViewPadding(
    left: padding.left,
    top: 30,
    right: padding.right,
  );
  for (final bottom in [90.0, 231.0, 160.0, 0.0, 231.0]) {
    t.view.viewInsets = FakeViewPadding(bottom: bottom);
    await t.pumpAndSettle();
    final rect = t.getRect(field);
    debugPrint('IME=$bottom field=$rect');
    expect(t.takeException(), isNull);
    expect(t.state<EditableTextState>(editor), same(original));
    expect(FocusManager.instance.primaryFocus, same(focus));
    expect(t.testTextInput.hasAnyClients, isTrue);
    expect(original.widget.controller.value, editing);
    expect(rect.height, greaterThanOrEqualTo(48));
    expect(rect.top, greaterThanOrEqualTo(30));
    expect(rect.bottom, lessThanOrEqualTo(360 - bottom));
    expect(rect.left, greaterThanOrEqualTo(padding.left));
    expect(rect.right, lessThanOrEqualTo(800 - padding.right));
    expect(field.hitTestable(), findsOneWidget);
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  for (final left in [true, false]) {
    testWidgets('first Tab lights a visible 2x action, left=$left', (t) async {
      final boundary = await _show(t, left: left, scale: 2);
      await _select(t, 'distros');
      await _select(t, 'workstation');
      await t.tap(_key('secondary_detail_btn'));
      await t.pumpAndSettle();
      for (final state in [
        AppLifecycleState.inactive,
        AppLifecycleState.hidden,
        AppLifecycleState.paused,
        AppLifecycleState.hidden,
        AppLifecycleState.inactive,
        AppLifecycleState.resumed,
      ]) {
        t.binding.handleAppLifecycleStateChanged(state);
      }
      await t.pumpAndSettle();
      await t.tap(_key('detail_sheet_close_btn'));
      await t.pumpAndSettle();
      t.view.padding = t.view.viewPadding = FakeViewPadding(
        left: left ? 0 : 30,
        right: left ? 30 : 0,
        top: 30,
        bottom: 4,
      );
      await t.pumpAndSettle();
      final theme = _key('workstation_theme_studio_btn');
      final surface = find.descendant(
        of: theme,
        matching: find.byType(prism.CardSurface),
      );
      final initial = t.widget<prism.CardSurface>(surface).side;
      if (left) {
        FocusManager.instance.primaryFocus?.unfocus();
        await t.pumpAndSettle();
      }
      await t.sendKeyEvent(LogicalKeyboardKey.tab);
      await t.pumpAndSettle();
      final focus = FocusManager.instance.primaryFocus;
      await _capture(t, boundary, 'tab-$left');
      expect(
        find.descendant(
          of: theme,
          matching: find.byElementPredicate((e) => e == focus?.context),
        ),
        findsOneWidget,
      );
      expect(t.widget<prism.CardSurface>(surface).side, isNot(initial));
      expect(theme.hitTestable(), findsOneWidget);
      await t.sendKeyEvent(LogicalKeyboardKey.tab);
      await t.pumpAndSettle();
      expect(
        find.descendant(
          of: _key('workstation_refresh_btn'),
          matching: find.byElementPredicate(
            (e) => e == FocusManager.instance.primaryFocus?.context,
          ),
        ),
        findsOneWidget,
      );
    });

    testWidgets('2x telemetry clears the floating dock, left=$left', (t) async {
      final boundary = await _show(
        t,
        left: left,
        scale: 2,
        hostname: left ? 'vm' : 'vm-uml-debian',
      );
      final viewport = t.getRect(_key('workstation_scroll_view'));
      final dock = t.getRect(_dock);
      final ram = _key('telemetry_ram_slot');
      final card = t.getRect(ram);
      await _capture(t, boundary, 'meters-$left');
      expect(card.intersect(viewport).overlaps(dock), isFalse);
      final heading = find.text('系统遥测');
      expect(t.getTopLeft(heading).dy, greaterThanOrEqualTo(viewport.bottom));
      await Scrollable.ensureVisible(t.element(heading), alignment: .03);
      await t.pumpAndSettle();
      expect(ram.hitTestable(), findsOneWidget);
      for (final kind in ['cpu', 'ram', 'storage']) {
        final gauge = t.getRect(_key('telemetry_${kind}_slot'));
        expect(gauge.top, greaterThanOrEqualTo(viewport.top));
        expect(gauge.bottom, lessThanOrEqualTo(dock.top));
      }
      await _capture(t, boundary, 'meters-revealed-$left');
      expect(t.takeException(), isNull);
    });

    testWidgets('edge-to-edge backdrop, safe controls, left=$left', (t) async {
      await _show(t, left: left, dark: left);
      expect(
        t.getRect(find.byType(OpticalWorkbenchBackdrop)),
        Offset.zero & t.view.physicalSize,
      );
      final style = SystemChrome.latestStyle!;
      expect(style.statusBarColor, Colors.transparent);
      expect(style.systemNavigationBarColor, Colors.transparent);
      expect(style.systemStatusBarContrastEnforced, isFalse);
      expect(style.systemNavigationBarContrastEnforced, isFalse);
      expect(
        style.statusBarIconBrightness,
        left ? Brightness.light : Brightness.dark,
      );
      final theme = OpticalTheme.of(t.element(_dock));
      final scaffold = t.widget<Scaffold>(find.byType(Scaffold).first);
      expect(theme.fieldStart, theme.background);
      expect(scaffold.backgroundColor, theme.background);
      if (left) expect(theme.fieldStart.computeLuminance(), greaterThan(.001));
      final gradient =
          (t.widget<AnimatedContainer>(_key('optical_tonal_light')).decoration!
                      as BoxDecoration)
                  .gradient!
              as LinearGradient;
      expect(gradient.stops, const [0, .83, 1]);
      expect(gradient.colors.first, scaffold.backgroundColor);
      for (final target in [
        _key('workstation_tools_btn'),
        _key('primary_cta_btn'),
        for (final tab in kWorkstationDockItems) _key('dock_item_${tab.keyId}'),
      ]) {
        final rect = t.getRect(target);
        expect(rect.left, greaterThanOrEqualTo(t.view.padding.left));
        expect(rect.right, lessThanOrEqualTo(800 - t.view.padding.right));
        expect(rect.top, greaterThanOrEqualTo(30));
        expect(rect.bottom, lessThanOrEqualTo(356));
        expect(target.hitTestable(), findsOneWidget);
      }
    });

    testWidgets('phone lens drags, cancels and settles, left=$left', (t) async {
      await _show(t, left: left, scale: left ? 1 : 2);
      final first = _key('dock_item_workstation');
      final last = _key('dock_item_config');
      final lens = find.descendant(
        of: _dock,
        matching: find.byWidgetPredicate(
          (w) => w is prism.LiquidGlass && w.style.refraction < 0,
        ),
      );
      for (final size in const [
        Size(800, 360),
        Size(900, 442), // 408 dp safe height, previously also a rail.
        Size(900, 474),
        Size(960, 510),
      ]) {
        t.view.physicalSize = size;
        await t.pumpAndSettle();
        expect(find.byType(prism.NavigationDock), findsOneWidget);
        final from = t.getCenter(first);
        final to = t.getCenter(last);
        expect(to.dy, closeTo(from.dy, .1));
        expect(to.dx, greaterThan(from.dx));
        expect(from.dy, greaterThan(size.height - 100));
        for (final tab in kWorkstationDockItems) {
          final item = _key('dock_item_${tab.keyId}');
          expect(t.getSize(item).shortestSide, greaterThanOrEqualTo(48));
          expect(item.hitTestable(), findsOneWidget);
        }
        expect(lens, findsNothing);
        final finger = await t.startGesture(from);
        await finger.moveTo(Offset.lerp(from, to, .25)!);
        await t.pump();
        await finger.moveTo(Offset.lerp(from, to, .6)!);
        await t.pump(const Duration(milliseconds: 140));
        expect(t.getCenter(lens).dx, greaterThan(from.dx + 80));
        expect(_key('shell_settings_screen'), findsNothing);
        await finger.cancel();
        await t.pumpAndSettle();
        expect(lens, findsNothing);
        expect(t.widget<Semantics>(first).properties.selected, isTrue);
        await t.dragFrom(from, to - from);
        await t.pumpAndSettle();
        expect(_key('shell_settings_screen'), findsOneWidget);
        expect(t.widget<Semantics>(last).properties.selected, isTrue);
        await _select(t, 'workstation');
      }
    });
  }

  testWidgets('reduced motion retains stationary phone navigation', (t) async {
    await _show(t, reduceMotion: true, scale: 2);
    expect(find.byType(prism.NavigationDock), findsNothing);
    for (final item in kWorkstationDockItems) {
      expect(
        t.getSize(_key('dock_item_${item.keyId}')).shortestSide,
        greaterThanOrEqualTo(48),
      );
      await _select(t, item.keyId);
    }
  });

  testWidgets('2x split windows keep the meter scroll area above the lens', (
    t,
  ) async {
    await _show(t, scale: 2);
    for (final width in [486.0, 461.0, 442.0, 366.0]) {
      t.view.physicalSize = Size(width, 320);
      await t.pumpAndSettle();
      final scroll = t.getRect(_key('workstation_scroll_view'));
      final bar = t.getRect(find.byType(prism.FloatingNavigationBar));
      expect(scroll.bottom, lessThanOrEqualTo(bar.top), reason: 'w=$width');
      expect(t.takeException(), isNull);
    }
  });

  testWidgets('landscape keyboard selects each focused destination', (t) async {
    await _show(t);
    final home = _key('dock_item_workstation');
    Focus.of(t.element(home)).requestFocus();
    await t.pumpAndSettle();
    for (final (key, tab) in [
      (LogicalKeyboardKey.enter, 'instances'),
      (LogicalKeyboardKey.space, 'hardware'),
    ]) {
      await t.sendKeyEvent(LogicalKeyboardKey.arrowRight);
      await t.pumpAndSettle();
      final item = _key('dock_item_$tab');
      expect(Focus.of(t.element(item)).hasFocus, isTrue);
      await t.sendKeyEvent(key);
      await t.pumpAndSettle();
      expect(t.widget<Semantics>(item).properties.selected, isTrue);
    }
  });

  testWidgets('fallback dock ignores non-primary mouse drags', (t) async {
    await _show(t, tier: GlassTierValue.light);
    expect(find.byType(prism.NavigationDock), findsNothing);
    final home = _key('dock_item_workstation');
    final settings = _key('dock_item_config');
    final start = t.getCenter(home);
    final end = t.getCenter(settings);
    for (final button in [kSecondaryMouseButton, kMiddleMouseButton]) {
      final drag = await t.startGesture(
        start,
        kind: ui.PointerDeviceKind.mouse,
        buttons: button,
      );
      await drag.moveTo(end);
      await t.pump();
      expect(t.widget<Semantics>(home).properties.selected, isTrue);
      await drag.up();
      await t.pumpAndSettle();
      expect(_key('shell_settings_screen'), findsNothing);
    }
    await t.dragFrom(
      start,
      end - start,
      kind: ui.PointerDeviceKind.mouse,
      buttons: kPrimaryMouseButton,
    );
    await t.pumpAndSettle();
    expect(_key('shell_settings_screen'), findsOneWidget);
    expect(t.widget<Semantics>(settings).properties.selected, isTrue);
  });

  testWidgets('frosted phone dock can drag without a refractive lens', (
    t,
  ) async {
    await _show(t, tier: GlassTierValue.light);
    final first = _key('dock_item_workstation');
    final last = _key('dock_item_config');
    final from = t.getCenter(first);
    final to = t.getCenter(last);
    final drag = await t.startGesture(from);
    await drag.moveTo(to);
    await t.pump();
    expect(_key('shell_settings_screen'), findsNothing);
    await drag.cancel();
    await t.pumpAndSettle();
    expect(t.widget<Semantics>(first).properties.selected, isTrue);
    await t.dragFrom(from, to - from);
    await t.pumpAndSettle();
    expect(_key('shell_settings_screen'), findsOneWidget);
  });

  testWidgets(
    'catalog actions share the lower edge with uneven copy and reflow on rotation',
    (t) async {
      final bridge = _MixedCatalog();
      final boundary = GlobalKey();
      t.view.devicePixelRatio = 1;
      addTearDown(t.view.reset);
      addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
      t.view.physicalSize = const Size(800, 360);
      t.view.padding = t.view.viewPadding = const FakeViewPadding(
        left: 30,
        top: 30,
      );
      await t.pumpWidget(
        RepaintBoundary(
          key: boundary,
          child: OrchestellaFlutterApp(bridgeService: bridge),
        ),
      );
      await t.pumpAndSettle();
      await _select(t, 'distros');
      final a = _key('distro_card_ubuntu');
      final b = _key('distro_card_debian');
      final first = _key('distro_install_ubuntu');
      final second = _key('distro_install_debian');
      for (final (width, height, scale, paired) in [
        (800.0, 360.0, 1.0, true),
        (360.0, 800.0, 1.0, false),
        (320.0, 680.0, 2.0, false),
        (800.0, 360.0, 1.0, true),
      ]) {
        t.view.physicalSize = Size(width, height);
        t.view.padding = t.view.viewPadding = FakeViewPadding(
          top: 30,
          left: paired ? 30 : 0,
        );
        t.platformDispatcher.textScaleFactorTestValue = scale;
        await t.pumpAndSettle();
        final list = find
            .descendant(
              of: _key('distros_scroll_view'),
              matching: find.byType(Scrollable),
            )
            .first;
        final position = t.state<ScrollableState>(list).position;
        position.jumpTo(position.minScrollExtent);
        await t.pumpAndSettle();
        await t.scrollUntilVisible(second, 120, scrollable: list);
        await Scrollable.ensureVisible(t.element(second), alignment: .45);
        await t.pumpAndSettle();
        expect(t.takeException(), isNull);
        final tip = find.text('额外镜像说明，请核对配置。');
        expect(tip, findsOneWidget);
        final action = t.getRect(second);
        expect(t.getBottomRight(tip).dy, lessThanOrEqualTo(action.top));
        expect(action.shortestSide, greaterThanOrEqualTo(48));
        expect(action.bottom, lessThanOrEqualTo(t.getRect(_dock).top));
        expect(second.hitTestable(), findsOneWidget);
        expect(
          find.descendant(of: b, matching: find.byTooltip('镜像详情')),
          findsOneWidget,
        );
        debugPrint(
          'catalog ${width}x$height scale=$scale first=${t.getRect(first)} second=$action',
        );
        if (paired) {
          _level(t.getRect(a), t.getRect(b));
          _level(t.getRect(first), action);
          expect(first.hitTestable(), findsOneWidget);
          expect(t.getRect(b).bottom - action.bottom, closeTo(9, .1));
        } else {
          expect(t.getRect(a).bottom, lessThan(t.getRect(b).top));
        }
      }
      await _capture(t, boundary, 'catalog-actions');
      expect(bridge.nativeInstallRequests, isEmpty);
    },
  );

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
      final bar = t.getRect(find.byType(prism.FloatingNavigationBar));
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
      final status = find
          .ancestor(
            of: find.textContaining('磁盘尚未就绪'),
            matching: find.byType(Wrap),
          )
          .first;
      expect(
        t.getRect(_key('instance_primary_inst-debian')).top -
            t.getRect(status).bottom,
        closeTo(7, .1),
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
    final dark = scale == 1;
    testWidgets(
      'short IME preserves phrase, cursor and confirmation at ${scale}x',
      (t) async {
        final boundary = await _show(t, left: dark, dark: dark, scale: scale);
        final results = <String?>[];
        const hint = '输入「确认删除」以确认';
        // Exercise the actual dialog route without binding a deletion command.
        OpticalConfirmDialog.show(
          t.element(_key('workstation_tools_btn')),
          title: '永久删除实例',
          message: '将永久删除「测试环境」及其根文件系统卷，无法撤销。',
          destructive: true,
          requiredPhrase: '确认删除',
          confirmLabel: '确认删除',
          phraseHint: hint,
        ).then(results.add);
        await t.pumpAndSettle();
        final field = _key('confirm_dialog_phrase_field');
        await _openKeyboard(t, field);
        expect(results, isEmpty);
        await _capture(t, boundary, 'phrase-$scale');
        Future<void> reveal(Finder target) async {
          await t.ensureVisible(target);
          await t.pumpAndSettle();
          final rect = t.getRect(target);
          expect(rect.top, greaterThanOrEqualTo(30));
          expect(rect.bottom, lessThanOrEqualTo(129));
          expect(target.hitTestable(), findsOneWidget);
        }

        await reveal(find.text('永久删除实例'));
        await reveal(find.text(hint));
        final confirm = _key('confirm_dialog_confirm_btn');
        final cancel = _key('confirm_dialog_cancel_btn');
        await reveal(confirm);
        expect(t.getSize(confirm).shortestSide, greaterThanOrEqualTo(48));
        await t.tap(confirm);
        await t.pumpAndSettle();
        expect(results, isEmpty);
        final mismatch = find.text('请输入精确口令「确认删除」');
        expect(mismatch.hitTestable(), findsOneWidget);
        expect(t.getBottomRight(mismatch).dy, lessThanOrEqualTo(129));
        for (final target in [field, confirm, cancel]) {
          expect(t.getTopLeft(target).dy, greaterThanOrEqualTo(32));
          expect(target.hitTestable(), findsOneWidget);
        }
        await _capture(t, boundary, 'mismatch-$scale');
        await reveal(mismatch);
        await reveal(field);
        await t.enterText(field, ' 确认删除 ');
        await t.pumpAndSettle();
        expect(find.textContaining('请输入精确口令'), findsNothing);
        expect(results, isEmpty);
        // A scroll starting on the destructive button is not a confirmation.
        await reveal(confirm);
        final before = t.getRect(confirm);
        expect(before.overlaps(t.getRect(cancel)), isFalse);
        expect(before.overlaps(t.getRect(field)), isFalse);
        await t.drag(confirm, const Offset(0, 60));
        await t.pumpAndSettle();
        expect(results, isEmpty);
        expect(t.getRect(confirm).top, greaterThan(before.top));
        final action = dark ? cancel : confirm;
        await reveal(action);
        expect(t.getSize(action).shortestSide, greaterThanOrEqualTo(48));
        await t.tap(action);
        await t.pumpAndSettle();
        expect(results, [dark ? null : '确认删除']);
      },
    );

    testWidgets(
      'short IME preserves detail port note and cursor at ${scale}x',
      (t) async {
        final boundary = await _show(t, left: !dark, dark: dark, scale: scale);
        await _select(t, 'instances');
        final details = _key('instance_detail_btn_inst-debian');
        await t.scrollUntilVisible(
          details,
          160,
          scrollable: find
              .descendant(
                of: _key('instances_scroll_view'),
                matching: find.byType(Scrollable),
              )
              .first,
        );
        await Scrollable.ensureVisible(t.element(details), alignment: .5);
        await t.pumpAndSettle();
        await t.tap(details);
        await t.pumpAndSettle();
        await t.tap(_key('detail_tab_network'));
        await t.pumpAndSettle();
        final field = _key('detail_pf_desc_input');
        await _openKeyboard(t, field);
        expect(
          t.getTopLeft(find.text('用途备注（可选）')).dy,
          greaterThanOrEqualTo(30),
        );
        await _capture(t, boundary, 'port-note-$scale');
        expect(_key('instance_detail_back_btn').hitTestable(), findsNothing);
        await t.ensureVisible(_key('detail_pf_add_btn'));
        await t.pumpAndSettle();
        expect(_key('detail_pf_add_btn').hitTestable(), findsOneWidget);
        await t.ensureVisible(_key('instance_detail_back_btn'));
        await t.pumpAndSettle();
        expect(_key('instance_detail_back_btn').hitTestable(), findsOneWidget);
        await t.ensureVisible(field);
        await t.pumpAndSettle();
        expect(field.hitTestable(), findsOneWidget);
        t.view.resetViewInsets();
        await t.pumpAndSettle();
        expect(t.widget<TextField>(field).controller!.text, '确认');
        await t.tap(_key('instance_detail_back_btn'));
        await t.pumpAndSettle();
        expect(_key('shell_instances_screen'), findsOneWidget);
      },
    );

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
              ((rect.left + rect.width * .25).floor() +
                  (rect.top.ceil() + 12) * image.width) *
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
      final from = t.getCenter(_key('dock_item_workstation'));
      final to = t.getCenter(_key('dock_item_config'));
      await t.dragFrom(from, to - from);
      await t.pumpAndSettle();
      expect(_key('shell_settings_screen'), findsOneWidget);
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

  testWidgets(
    'portrait and low-RAM keep continuous backdrop without OLED drift',
    (t) async {
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = const Size(412, 915);
      t.view.padding = t.view.viewPadding = const FakeViewPadding(
        top: 32,
        bottom: 24,
      );
      addTearDown(t.view.reset);

      for (final (pureBlack, lowRam) in [
        (false, false),
        (false, true),
        (true, false),
      ]) {
        final snapshot = buildSampleSnapshot(
          isDark: true,
          pureBlack: pureBlack,
          lowRamDevice: lowRam,
          reduceMotion: true,
        );
        await t.pumpWidget(
          OrchestellaFlutterApp(
            key: ValueKey((pureBlack, lowRam)),
            bridgeService: FakeWorkspaceBridgeService(
              initialSnapshot: snapshot,
            ),
          ),
        );
        await t.pumpAndSettle();
        final theme = OpticalTheme.of(t.element(_dock));
        final scaffold = t.widget<Scaffold>(find.byType(Scaffold).first);
        expect(
          t.getRect(find.byType(OpticalWorkbenchBackdrop)),
          Offset.zero & t.view.physicalSize,
        );
        expect(theme.fieldStart, theme.background);
        expect(scaffold.backgroundColor, theme.background);
        if (pureBlack) {
          expect(_key('optical_tonal_light'), findsNothing);
          expect(theme.background, const Color(0xFF000000));
        } else {
          final gradient =
              (t
                              .widget<AnimatedContainer>(
                                _key('optical_tonal_light'),
                              )
                              .decoration!
                          as BoxDecoration)
                      .gradient!
                  as LinearGradient;
          expect(gradient.stops, const [0, .83, 1]);
          expect(gradient.colors.first, theme.background);
          expect(theme.background.computeLuminance(), greaterThan(0.001));
          if (lowRam) {
            expect(
              find.descendant(of: _dock, matching: _key('optical_solid')),
              findsOneWidget,
            );
          }
        }
      }
    },
  );
}
