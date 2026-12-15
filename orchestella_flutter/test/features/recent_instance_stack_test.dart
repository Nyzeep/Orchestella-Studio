import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/instance_switcher_section.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Finder key(String value) => find.byKey(ValueKey(value));
  Finder getToggle() => key('recent_expand_btn');
  Finder row(int n) => key('switch_instance_lab-$n');

  List<InstanceSummary> entries(int count) {
    final source = buildSampleSnapshot();
    return [
      for (var i = 1; i <= count; i++)
        InstanceSummary.decode(source.instances[i.isOdd ? 1 : 2].encode())
          ..id = 'lab-$i'
          ..name = i.isOdd ? 'Debian · 研发环境 $i' : 'Alpine · 编译工具 $i',
    ];
  }

  Future<void> render(
    WidgetTester tester,
    List<InstanceSummary> shortcuts, {
    bool motionOff = false,
    bool rtl = false,
    double width = 412,
    double scale = 1,
    ValueChanged<String>? onTap,
  }) async {
    await tester.binding.setSurfaceSize(Size(width, 1200));
    final theme = OpticalThemeData.darkDefault();
    await tester.pumpWidget(
      MaterialApp(
        theme: theme.toMaterialTheme(),
        home: MediaQuery(
          data: MediaQueryData(textScaler: TextScaler.linear(scale)),
          child: Directionality(
            textDirection: rtl ? TextDirection.rtl : TextDirection.ltr,
            child: OpticalTheme(
              data: theme,
              reduceMotion: motionOff,
              child: Scaffold(
                body: SingleChildScrollView(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  child: InstanceSwitcherSection(
                    instances: shortcuts,
                    onSelectInstance: onTap ?? (_) {},
                    onOpenAllInstances: () {},
                    onCreateInstance: () {},
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('empty history centers both actions in its card', (tester) async {
    addTearDown(() => tester.binding.setSurfaceSize(null));
    for (final rtl in [false, true]) {
      await render(tester, [], width: 360, rtl: rtl);
      final card = tester.getRect(find.byType(InstanceSwitcherSection));
      for (final id in [
        'workstation_new_instance_btn',
        'workstation_all_instances_btn',
      ]) {
        final action = tester.getRect(key(id));
        expect(action.center.dy, closeTo(card.center.dy, .5));
        expect(action.height, greaterThanOrEqualTo(48));
      }
    }
  });

  testWidgets(
    'small groups stay direct and shrinking history resets expansion',
    (tester) async {
      addTearDown(() => tester.binding.setSurfaceSize(null));
      for (var n = 0; n <= 2; n++) {
        await render(tester, entries(n));
        expect(getToggle(), findsNothing);
        expect(
          key('workstation_new_instance_btn'),
          n == 0 ? findsOneWidget : findsNothing,
        );
        for (var i = 1; i <= n; i++) {
          expect(row(i), findsOneWidget);
        }
      }
      await render(tester, entries(3));
      expect(find.text('展开 1 项'), findsOneWidget);
      await tester.tap(getToggle());
      await tester.pumpAndSettle();
      expect(row(3).hitTestable(), findsOneWidget);
      await render(tester, entries(2));
      await render(tester, entries(6));
      expect(row(3), findsNothing);
    },
  );

  testWidgets(
    'rapid reversals keep folded rows inert, reduced motion settles immediately',
    (tester) async {
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final list = entries(6);
      await render(tester, list);
      final compact = tester
          .getSize(find.byType(InstanceSwitcherSection))
          .height;
      for (final ms in [65, 25, 87, 52, 91]) {
        await tester.tap(getToggle());
        await tester.pump();
        await tester.pump(Duration(milliseconds: ms));
        expect(row(6).hitTestable(), findsNothing);
      }
      await tester.pumpAndSettle();
      expect(row(6).hitTestable(), findsOneWidget);
      expect(
        tester.getSize(find.byType(InstanceSwitcherSection)).height,
        greaterThan(compact),
      );
      await tester.tap(getToggle());
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 60));
      expect(row(3).hitTestable(), findsNothing);
      await tester.pumpAndSettle();
      expect(row(3), findsNothing);
      expect(
        tester.getSize(find.byType(InstanceSwitcherSection)).height,
        compact,
      );
      await render(tester, list, motionOff: true);
      await tester.tap(getToggle());
      await tester.pump();
      expect(row(6).hitTestable(), findsOneWidget);
      await tester.tap(getToggle());
      await tester.pump();
      expect(row(3), findsNothing);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'keyboard expansion, large RTL names and separate 48 dp targets',
    (tester) async {
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final list = entries(6);
      list[0].name = '超长名字 · ' * 40;
      list[0].engineLabel = 'Generic engine label ' * 30;
      final selected = <String>[];
      await render(
        tester,
        list,
        width: 320,
        scale: 2,
        motionOff: true,
        rtl: true,
        onTap: selected.add,
      );
      expect(tester.takeException(), isNull);
      final toggleRect = tester.getRect(getToggle());
      expect(toggleRect.size.shortestSide, greaterThanOrEqualTo(48));
      expect(
        toggleRect.overlaps(
          tester.getRect(key('workstation_all_instances_btn')),
        ),
        isFalse,
      );
      await tester.sendKeyEvent(LogicalKeyboardKey.tab);
      await tester.pump();
      await tester.sendKeyEvent(LogicalKeyboardKey.enter);
      await tester.pumpAndSettle();
      expect(find.text('收起'), findsOneWidget);
      for (var i = 1; i <= 6; i++) {
        expect(tester.getSize(row(i)).height, greaterThanOrEqualTo(48));
      }
      await tester.ensureVisible(row(6));
      await tester.pumpAndSettle();
      await tester.tap(row(6));
      expect(selected, ['lab-6']);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    '100 instances: six bounded shortcuts, selection resets, catalog still reachable',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final boundary = GlobalKey();
      final sample = buildSampleSnapshot(reduceMotion: true);
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: copySnapshot(
          sample,
          instances: [sample.instances.first, ...entries(99)],
        ),
      );
      await tester.pumpWidget(
        RepaintBoundary(
          key: boundary,
          child: OrchestellaFlutterApp(bridgeService: bridge),
        ),
      );
      await tester.pumpAndSettle();
      Future<void> capture(String state) async {
        final base = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
        if (base == null) return;
        await tester.runAsync(() async {
          final box =
              boundary.currentContext!.findRenderObject()!
                  as RenderRepaintBoundary;
          final img = await box.toImage(pixelRatio: 2);
          final bytes = await img.toByteData(format: ui.ImageByteFormat.png);
          img.dispose();
          if (bytes == null) throw StateError('No image');
          final dir = Directory(base)..createSync(recursive: true);
          File('${dir.path}/recent_$state.png')
              .writeAsBytesSync(bytes.buffer.asUint8List());
        });
      }

      expect(row(1), findsOneWidget);
      expect(row(2), findsOneWidget);
      expect(row(3), findsNothing);
      await capture('closed');
      await tester.tap(getToggle());
      await tester.pumpAndSettle();
      expect(row(6), findsOneWidget);
      expect(row(7), findsNothing);
      await Scrollable.ensureVisible(tester.element(row(6)), alignment: .68);
      await tester.pumpAndSettle();
      await capture('open');
      await tester.tap(row(6));
      await tester.pumpAndSettle();
      expect(bridge.selectInstanceCalls, ['lab-6']);
      expect(bridge.currentSnapshot.activeInstanceId, 'lab-6');
      expect(row(6), findsNothing);
      expect(row(3), findsNothing);
      expect(key('switch_instance_inst-ubuntu'), findsOneWidget);
      await tester.tap(key('workstation_all_instances_btn'));
      await tester.pumpAndSettle();
      expect(key('shell_instances_screen'), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );
}
