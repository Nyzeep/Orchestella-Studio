import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/instance_switcher_section.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets(
    'slow save starts a finite accessible undo window in a narrow RTL card',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(320, 860));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final theme = OpticalThemeData.lightDefault();
      final recent = buildSampleSnapshot().instances.skip(1).toList();
      final write = Completer<void>();
      var cleared = false;
      var undos = 0;
      await tester.pumpWidget(
        MaterialApp(
          theme: theme.toMaterialTheme(),
          home: Directionality(
            textDirection: TextDirection.rtl,
            child: MediaQuery(
              data: const MediaQueryData(
                accessibleNavigation: true,
                size: Size(320, 860),
                textScaler: TextScaler.linear(2),
              ),
              child: OpticalTheme(
                data: theme,
                reduceMotion: true,
                child: Scaffold(
                  body: SingleChildScrollView(
                    padding: const EdgeInsets.symmetric(horizontal: 16),
                    child: StatefulBuilder(
                      builder: (context, update) => InstanceSwitcherSection(
                        instances: cleared ? const [] : recent,
                        hasOtherInstances: true,
                        onSelectInstance: (_) {},
                        onOpenAllInstances: () {},
                        onCreateInstance: () {},
                        onClearRecent: () async {
                          update(() => cleared = true);
                          await write.future;
                          return () async {
                            undos++;
                            update(() => cleared = false);
                            return true;
                          };
                        },
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      );

      Finder key(String id) => find.byKey(ValueKey(id));
      final undo = key('recent_clear_undo_btn');
      await tester.tap(key('recent_clear_btn'));
      await tester.pumpAndSettle();
      await tester.tap(key('recent_clear_confirm_btn'));
      await tester.pumpAndSettle();
      await tester.pump(const Duration(seconds: 17));
      expect(undo, findsNothing);
      write.complete();
      await tester.pumpAndSettle();
      await tester.pump(const Duration(seconds: 12));
      expect(undo.hitTestable(), findsOneWidget);
      expect(tester.getSize(undo).shortestSide, greaterThanOrEqualTo(48));
      expect(
        tester
            .getRect(undo)
            .overlaps(tester.getRect(key('workstation_all_instances_btn'))),
        isFalse,
      );
      await tester.pump(const Duration(seconds: 4));
      expect(undo, findsNothing);
      expect(find.text('暂无最近记录'), findsOneWidget);
      expect(undos, 0);
      expect(tester.takeException(), isNull);
    },
  );
}
