import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_dial.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/primary_instance_deck.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/telemetry_meter_strip.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

Finder key(String id) => workspaceTarget(id);

Future<void> capture(WidgetTester t, GlobalKey boundary, String name) async {
  final base = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
  if (base == null) return;
  await t.runAsync(() async {
    final render =
        boundary.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final image = await render.toImage(pixelRatio: 2);
    final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    final dir = Directory('$base/editorial')..createSync(recursive: true);
    File('${dir.path}/$name.png').writeAsBytesSync(bytes!.buffer.asUint8List());
  });
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets(
    'phone, landscape and rail use the same session and destinations',
    (t) async {
      t.view.devicePixelRatio = 1;
      addTearDown(t.view.resetDevicePixelRatio);
      addTearDown(t.view.resetPhysicalSize);
      final sample = buildSampleSnapshot(
        themeId: 'everforest',
        reduceMotion: true,
      );
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: copySnapshot(
          sample,
          instances: [
            ...sample.instances,
            for (int i = 3; i < 100; i++)
              InstanceSummary.decode(sample.instances[1].encode())
                ..id = 'lab-$i'
                ..name = 'Linux lab $i',
          ],
        ),
      );
      final boundary = GlobalKey();
      t.view.physicalSize = const Size(360, 800);
      await t.pumpWidget(
        RepaintBoundary(
          key: boundary,
          child: OrchestellaFlutterApp(bridgeService: bridge),
        ),
      );
      await t.pumpAndSettle();
      for (final size in const [
        Size(360, 800),
        Size(412, 892),
        Size(640, 360),
        Size(1080, 650),
      ]) {
        t.view.physicalSize = size;
        await t.pumpAndSettle();
        expect(t.takeException(), isNull);
        expect(key('primary_cta_btn').hitTestable(), findsOneWidget);
        final cta = t.getRect(key('primary_cta_btn'));
        final utilities = t.getRect(key('primary_utility_grip'));
        final cpu = t.getRect(key('telemetry_cpu_slot'));
        final ram = t.getRect(key('telemetry_ram_slot'));
        final disk = t.getRect(key('telemetry_storage_slot'));
        expect(cta.overlaps(utilities), isFalse);

        expect(find.byType(OpticalDial), findsNWidgets(2));
        for (var i = 0; i < 8; i++) {
          final core = key('cpu_core_$i');
          final cell = t.getSize(core);
          expect(cell.width, cell.height);
          final decoration =
              t.widget<DecoratedBox>(core).decoration as BoxDecoration;
          expect(decoration.boxShadow != null, i < 4);
        }
        expect(key('cpu_core_8'), findsNothing);
        expect(find.text('CPU 分配'), findsOneWidget);
        expect(find.textContaining('更新于'), findsNothing);
        expect(find.textContaining('每 3 秒'), findsNothing);
        expect(find.textContaining('vCPU'), findsNothing);
        expect(find.textContaining('桌面入口未开放'), findsNothing);
        expect(find.textContaining(' GB'), findsNothing);
        expect(find.text('4 / 8 核'), findsNothing);
        expect(
          find.byKey(const ValueKey('host_storage_distribution')),
          findsNothing,
        );
        expect(key('resource_matrix'), findsOneWidget);
        expect(key('resource_bars'), findsOneWidget);
        if (cpu.top == ram.top) {
          expect(cpu.right, lessThan(ram.left));
          expect(ram.right, lessThan(disk.left));
          expect(cpu.width, closeTo(disk.width, .1));
        } else {
          expect(cpu.bottom, lessThan(ram.top));
          expect(ram.bottom, lessThan(disk.top));
        }
        if (size.width <= 412) {
          expect(cta.width, closeTo(utilities.width, .01));
          expect(cta.center.dy, closeTo(utilities.center.dy, .01));
          expect(utilities.height, cta.height);
          expect(cta.height, 48);
          expect(
            t.getRect(key('primary_distro_badge')).right,
            lessThan(t.getRect(key('primary_instance_name')).left),
          );
        }
        if (size.width >= 640) {
          expect(
            t.getRect(key('workstation_history_section')).top,
            greaterThan(disk.bottom),
          );
          expect(
            t.getRect(key('workstation_history_section')).width,
            greaterThan(cta.width * 2),
          );
        }
        for (final id in [
          'primary_cta_btn',
          'secondary_stop_btn',
          'secondary_detail_btn',
          'recent_clear_btn',
          'recent_expand_btn',
          'workstation_all_instances_btn',
        ]) {
          expect(
            t.getSize(key(id)).shortestSide,
            greaterThanOrEqualTo(48),
            reason: id,
          );
        }
        await capture(t, boundary, 'session-${size.width.toInt()}');
      }
      t.view.physicalSize = const Size(412, 892);
      await t.pumpAndSettle();
      for (final target in ['instances', 'hardware', 'distros', 'config']) {
        await t.tap(key('dock_item_$target'));
        await t.pumpAndSettle();
        expect(t.takeException(), isNull);
        await capture(t, boundary, '$target-412');
      }
    },
  );

  testWidgets(
    'light, idle, unsampled, high contrast and empty sessions stay actionable',
    (t) async {
      t.view.devicePixelRatio = 1;
      addTearDown(t.view.resetDevicePixelRatio);
      addTearDown(t.view.resetPhysicalSize);
      addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
      for (final name in ['light', 'dark', 'unsampled', 'empty', 'contrast']) {
        final small = name == 'unsampled';
        t.view.physicalSize = small
            ? const Size(320, 680)
            : const Size(412, 892);
        t.platformDispatcher.textScaleFactorTestValue = small ? 2 : 1;
        final sample = buildSampleSnapshot(
          themeId: name == 'light' ? 'mascot-light' : 'mascot-dark',
          isDark: name != 'light',
          highContrast: name == 'contrast',
          telemetryKnown: !small,
          primaryStatus: small
              ? InstanceStatus.stopped
              : InstanceStatus.running,
          reduceMotion: true,
        );
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: name == 'empty'
              ? copySnapshot(sample, instances: [])
              : sample,
        );
        final boundary = GlobalKey();
        await t.pumpWidget(
          RepaintBoundary(
            key: boundary,
            child: OrchestellaFlutterApp(bridgeService: bridge),
          ),
        );
        await t.pumpAndSettle();
        expect(t.takeException(), isNull);
        expect(
          key(name == 'empty' ? 'empty_create_instance_btn' : 'primary_cta_btn')
              .hitTestable(),
          findsOneWidget,
        );
        await capture(t, boundary, 'session-$name');
        if (small) {
          expect(find.text('未采样'), findsNWidgets(3));
          expect(find.byType(OpticalMeter), findsNothing);
          await t.tap(key('primary_cta_btn'));
          await t.pumpAndSettle();
          expect(bridge.startInstanceCalls, ['inst-ubuntu']);
        }
      }
    },
  );

  testWidgets(
    'at uncapped 200% RTL the card and allocation row keep real labels',
    (t) async {
      final sample = buildSampleSnapshot(reduceMotion: true);
      final theme = OpticalThemeData.darkDefault();
      final boundary = GlobalKey();
      await t.binding.setSurfaceSize(const Size(320, 1200));
      addTearDown(() => t.binding.setSurfaceSize(null));
      await t.pumpWidget(
        MaterialApp(
          theme: theme.toMaterialTheme(),
          home: MediaQuery(
            data: const MediaQueryData(textScaler: TextScaler.linear(2)),
            child: Directionality(
              textDirection: TextDirection.rtl,
              child: OpticalTheme(
                data: theme,
                reduceMotion: true,
                child: Scaffold(
                  body: RepaintBoundary(
                    key: boundary,
                    child: SingleChildScrollView(
                      padding: const EdgeInsets.all(16),
                      child: Column(
                        spacing: 12,
                        children: [
                          PrimaryInstanceDeck(
                            instance: sample.instances.first,
                            isTrulyRunning: true,
                            desktopEntryAllowed: false,
                            hostConnected: true,
                            commandFeedback: const CommandFeedback.idle(),
                            reduceMotion: true,
                            onPrimaryAction: () {},
                            onStopAction: () {},
                            onDesktopAction: () {},
                            onInspectDetails: () {},
                            onCreateInstance: () {},
                          ),
                          TelemetryMeterStrip(telemetry: sample.telemetry),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      );
      await t.pumpAndSettle();
      expect(t.takeException(), isNull);
      expect(find.text('4 / 8 核'), findsNothing);
      expect(find.byType(OpticalDial), findsNWidgets(2));
      expect(key('cpu_core_7'), findsOneWidget);
      expect(
        t.getRect(key('telemetry_cpu_slot')).bottom,
        lessThan(t.getRect(key('telemetry_ram_slot')).top),
      );
      expect(
        t.getRect(key('secondary_stop_btn')).right,
        lessThanOrEqualTo(t.getRect(key('secondary_detail_btn')).left),
      );
      await capture(t, boundary, 'uncapped-rtl');
    },
  );

  testWidgets(
    'telemetry labels stay centered on a single line at 800x360 2.0x landscape',
    (t) async {
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = const Size(800, 360);
      const insets = FakeViewPadding(left: 30, top: 30);
      t.view.padding = insets;
      t.view.viewPadding = insets;
      t.platformDispatcher.textScaleFactorTestValue = 2.0;
      addTearDown(t.view.resetDevicePixelRatio);
      addTearDown(t.view.resetPhysicalSize);
      addTearDown(t.view.resetPadding);
      addTearDown(t.view.resetViewPadding);
      addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);

      final sample = buildSampleSnapshot(
        themeId: 'everforest',
        reduceMotion: true,
      );
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
      await t.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await t.pumpAndSettle();

      final cpu = t.getRect(key('telemetry_cpu_slot'));
      final ram = t.getRect(key('telemetry_ram_slot'));
      final disk = t.getRect(key('telemetry_storage_slot'));
      expect(cpu.top, ram.top);
      expect(ram.top, disk.top);
      expect(cpu.right, lessThan(ram.left));
      expect(ram.right, lessThan(disk.left));

      for (final (slot, label) in const [
        ('telemetry_cpu_slot', 'CPU 分配'),
        ('telemetry_ram_slot', '内存已用'),
        ('telemetry_storage_slot', '存储已用'),
      ]) {
        final finder = find.descendant(
          of: key(slot),
          matching: find.text(label),
        );
        expect(finder, findsOneWidget);
        expect(t.widget<Text>(finder).textAlign, TextAlign.center);
        final rp = t.renderObject<RenderParagraph>(finder);
        final painter = TextPainter(
          text: rp.text,
          textDirection: rp.textDirection,
          textScaler: rp.textScaler,
          textAlign: rp.textAlign,
        )..layout(maxWidth: rp.size.width);
        expect(
          painter.computeLineMetrics().length,
          1,
          reason: '$label wrapped at 800x360 cutout=30 2.0x (w=${rp.size.width})',
        );
        painter.dispose();
      }
      expect(t.takeException(), isNull);
    },
  );
}
