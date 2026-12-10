import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group('Stage 2B: Distros Catalog & 4-Step Creation Wizard', () {
    testWidgets(
      'DistrosScreen filters offline assets, opens 4-step wizard, validates Step 3, handles failure retry & creates instance',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        )..failNextCreate = true;

        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Navigate to Distros tab
        await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_distros_screen')),
          findsOneWidget,
        );

        // Filter offline-ready -> Ubuntu/Debian/Alpine visible, Arch hidden
        await tester.tap(find.byKey(const ValueKey('distros_filter_offline')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('distro_card_ubuntu')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('distro_card_archlinux')),
          findsNothing,
        );

        // Tap Ubuntu install CTA -> enters 4-Step Wizard preselected to Ubuntu
        await tester.ensureVisible(
          find.byKey(const ValueKey('distro_install_ubuntu')),
        );
        await tester.tap(find.byKey(const ValueKey('distro_install_ubuntu')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('create_instance_wizard_screen')),
          findsOneWidget,
        );

        // Step 1 -> pick custom rootfs -> Step 2
        await tester.ensureVisible(
          find.byKey(const ValueKey('wizard_pick_custom_rootfs_btn')),
        );
        await tester.tap(
          find.byKey(const ValueKey('wizard_pick_custom_rootfs_btn')),
        );
        await tester.pumpAndSettle();
        expect(bridge.pickCustomRootfsCalls, 1);

        await tester.tap(find.byKey(const ValueKey('wizard_next_btn')));
        await tester.pumpAndSettle();

        // Step 2: select Balanced preset -> Step 3
        await tester.tap(find.byKey(const ValueKey('wizard_preset_4c')));
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('wizard_next_btn')));
        await tester.pumpAndSettle();

        // Step 3: invalid hostname rejected locally
        await tester.enterText(
          find.byKey(const ValueKey('wizard_hostname_field')),
          '-invalid-host',
        );
        await tester.tap(find.byKey(const ValueKey('wizard_next_btn')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('wizard_error_banner')),
          findsOneWidget,
        );

        // Fix hostname -> Step 4
        await tester.enterText(
          find.byKey(const ValueKey('wizard_hostname_field')),
          'ubuntu-phase2',
        );
        await tester.tap(find.byKey(const ValueKey('wizard_next_btn')));
        await tester.pumpAndSettle();
        expect(find.byKey(const ValueKey('wizard_submit_btn')), findsOneWidget);

        // First submit fails honestly with structured error & retry label
        await tester.tap(find.byKey(const ValueKey('wizard_submit_btn')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('wizard_error_banner')),
          findsOneWidget,
        );
        expect(find.text('重试创建实例'), findsOneWidget);

        // Retry succeeds -> auto-activates new instance & returns to workstation
        await tester.tap(find.byKey(const ValueKey('wizard_submit_btn')));
        await tester.pumpAndSettle();
        expect(bridge.createInstanceCalls.length, 2);
        expect(
          bridge.currentSnapshot.activeInstanceId,
          contains('inst-ubuntu'),
        );
        expect(
          find.byKey(const ValueKey('create_instance_wizard_screen')),
          findsNothing,
        );
      },
    );
  });
}
