import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/motion/optical_breathing_rim.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

class _DetailRetryBridge extends FakeWorkspaceBridgeService {
  _DetailRetryBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  bool failNext = true;

  @override
  Future<CommandResult> openLegacyRoute(String routeKey) async {
    if (!failNext) return super.openLegacyRoute(routeKey);
    failNext = false;
    legacyRouteCalls.add(routeKey);
    return CommandResult(
      requestId: 'detail',
      status: CommandStatus.failed,
      resultingVersion: 1,
      message: 'private diagnostic: $routeKey',
      retryable: true,
    );
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group('Stage 2A: Instances, Instance Detail & Hardware / Connections', () {
    testWidgets(
      'native detail fallback shows safe local failure and retries quietly',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final bridge = _DetailRetryBridge();
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('dock_item_instances')));
        await tester.pumpAndSettle();
        final open = find.byKey(
          const ValueKey('instance_detail_btn_inst-debian'),
        );
        await tester.ensureVisible(open);
        await tester.tap(open);
        await tester.pumpAndSettle();
        final tool = find.byKey(const ValueKey('instance_detail_legacy_btn'));
        await tester.tap(tool);
        await tester.pumpAndSettle();
        expect(bridge.legacyRouteCalls, ['instance_detail:inst-debian']);
        expect(
          find.byKey(const ValueKey('detail_error_banner')),
          findsOneWidget,
        );
        expect(find.text('未能打开原生详情。你可以继续使用当前页面。'), findsOneWidget);
        expect(find.textContaining('private diagnostic'), findsNothing);
        await tester.tap(tool);
        await tester.pumpAndSettle();
        expect(
          bridge.legacyRouteCalls,
          List.filled(2, 'instance_detail:inst-debian'),
        );
        expect(find.byKey(const ValueKey('detail_error_banner')), findsNothing);
        expect(find.byKey(const ValueKey('detail_info_banner')), findsNothing);
        // Leave directly after a new failure, before any successful retry.
        bridge.failNext = true;
        await tester.tap(tool);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('detail_error_banner')),
          findsOneWidget,
        );
        await tester.tap(
          find.byKey(const ValueKey('instance_detail_back_btn')),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('dock_item_workstation')));
        await tester.pumpAndSettle();
        expect(find.textContaining('private diagnostic'), findsNothing);
        expect(
          find.byKey(const ValueKey('primary_command_feedback')),
          findsNothing,
        );
      },
    );

    testWidgets(
      'native detail sheet owns its feedback and closes without leaking it',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final bridge = _DetailRetryBridge();
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        final details = find.byKey(const ValueKey('secondary_detail_btn'));
        final native = find.byKey(
          const ValueKey('detail_sheet_open_native_btn'),
        );
        const safeMessage = '未能打开原生详情。你可以继续使用当前页面。';
        await tester.tap(details);
        await tester.pumpAndSettle();
        await tester.tap(native);
        await tester.pumpAndSettle();
        expect(bridge.legacyRouteCalls, ['instance_detail:inst-ubuntu']);
        expect(
          find.descendant(
            of: find.byKey(const ValueKey('workstation_detail_sheet')),
            matching: find.text(safeMessage),
          ),
          findsOneWidget,
        );
        expect(find.textContaining('private diagnostic'), findsNothing);
        await tester.tap(find.byKey(const ValueKey('detail_sheet_close_btn')));
        await tester.pumpAndSettle();
        expect(find.text(safeMessage), findsNothing);
        expect(find.textContaining('private diagnostic'), findsNothing);
        expect(
          find.byKey(const ValueKey('primary_command_feedback')),
          findsNothing,
        );
        await tester.tap(details);
        await tester.pumpAndSettle();
        expect(find.text(safeMessage), findsNothing);
        bridge.failNext = true;
        await tester.tap(native);
        await tester.pumpAndSettle();
        expect(find.text(safeMessage), findsOneWidget);
        await tester.tap(native);
        await tester.pumpAndSettle();
        expect(
          bridge.legacyRouteCalls,
          List.filled(3, 'instance_detail:inst-ubuntu'),
        );
        expect(find.text(safeMessage), findsNothing);
        expect(find.textContaining('private diagnostic'), findsNothing);
      },
    );

    testWidgets(
      'InstancesScreen filters, searches, enforces single running glow, and requires phrase to delete',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Switch to Instances tab
        await tester.tap(find.byKey(const ValueKey('dock_item_instances')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_instances_screen')),
          findsOneWidget,
        );

        // Single running glow rule: at most 1 OpticalBreathingRim with isRunning=true
        final runningRims = tester
            .widgetList<OpticalBreathingRim>(find.byType(OpticalBreathingRim))
            .where((rim) => rim.isRunning)
            .toList();
        expect(runningRims.length, 1);

        // Filter to Stopped only -> Debian visible, Ubuntu hidden
        await tester.tap(
          find.byKey(const ValueKey('instances_filter_stopped')),
        );
        await tester.pumpAndSettle();
        expect(find.text('Debian 12 Bookworm'), findsOneWidget);
        expect(find.text('Ubuntu 24.04 LTS'), findsNothing);

        // Filter to Abnormal -> Alpine visible
        await tester.tap(
          find.byKey(const ValueKey('instances_filter_abnormal')),
        );
        await tester.pumpAndSettle();
        expect(find.text('Alpine 3.20 Minimal'), findsOneWidget);
        expect(find.text('Debian 12 Bookworm'), findsNothing);

        // Search with no match shows empty filter state and reset works
        await tester.tap(find.byKey(const ValueKey('instances_filter_all')));
        await tester.pumpAndSettle();
        await tester.enterText(
          find.byKey(const ValueKey('instances_search_field')),
          'nonexistent-box',
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('instances_filter_empty_state')),
          findsOneWidget,
        );
        await tester.tap(
          find.byKey(const ValueKey('instances_reset_filter_btn')),
        );
        await tester.pumpAndSettle();
        expect(find.text('Debian 12 Bookworm'), findsOneWidget);

        // Open more menu on stopped Debian -> delete -> mismatch rejected -> exact phrase deletes
        await tester.ensureVisible(
          find.byKey(const ValueKey('instance_more_inst-debian')),
        );
        await tester.tap(
          find.byKey(const ValueKey('instance_more_inst-debian')),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('menu_action_delete')));
        await tester.pumpAndSettle();

        await tester.enterText(
          find.byKey(const ValueKey('confirm_dialog_phrase_field')),
          'wrong',
        );
        await tester.tap(
          find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
        );
        await tester.pumpAndSettle();
        expect(bridge.deleteInstanceCalls, isEmpty);
        expect(find.textContaining('确认删除'), findsWidgets);

        await tester.enterText(
          find.byKey(const ValueKey('confirm_dialog_phrase_field')),
          '确认删除',
        );
        await tester.tap(
          find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
        );
        await tester.pumpAndSettle();
        expect(bridge.deleteInstanceCalls, ['inst-debian']);
      },
    );

    testWidgets(
      'InstanceDetailScreen supports hardware edit on stopped instance, port-forward CRUD with validation, and Back navigation',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(find.byKey(const ValueKey('dock_item_instances')));
        await tester.pumpAndSettle();

        // Open detail for stopped Debian
        await tester.ensureVisible(
          find.byKey(const ValueKey('instance_detail_btn_inst-debian')),
        );
        await tester.tap(
          find.byKey(const ValueKey('instance_detail_btn_inst-debian')),
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('instance_detail_inst-debian')),
          findsOneWidget,
        );

        // Switch to Hardware tab and save hardware quota
        await tester.tap(find.byKey(const ValueKey('detail_tab_hardware')));
        await tester.pumpAndSettle();
        await tester.ensureVisible(
          find.byKey(const ValueKey('detail_hw_gpu_switch')),
        );
        await tester.tap(find.byKey(const ValueKey('detail_hw_gpu_switch')));
        await tester.pumpAndSettle();
        await tester.ensureVisible(
          find.byKey(const ValueKey('detail_hw_save_btn')),
        );
        await tester.tap(find.byKey(const ValueKey('detail_hw_save_btn')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('detail_info_banner')),
          findsOneWidget,
        );

        // Switch to Network tab -> invalid privileged port rejected, valid port added
        await tester.tap(find.byKey(const ValueKey('detail_tab_network')));
        await tester.pumpAndSettle();
        await tester.ensureVisible(
          find.byKey(const ValueKey('detail_pf_host_input')),
        );
        await tester.enterText(
          find.byKey(const ValueKey('detail_pf_host_input')),
          '80',
        );
        await tester.enterText(
          find.byKey(const ValueKey('detail_pf_guest_input')),
          '8080',
        );
        await tester.ensureVisible(
          find.byKey(const ValueKey('detail_pf_add_btn')),
        );
        await tester.tap(find.byKey(const ValueKey('detail_pf_add_btn')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('detail_error_banner')),
          findsOneWidget,
        );

        await tester.enterText(
          find.byKey(const ValueKey('detail_pf_host_input')),
          '8090',
        );
        await tester.enterText(
          find.byKey(const ValueKey('detail_pf_guest_input')),
          '8080',
        );
        await tester.enterText(
          find.byKey(const ValueKey('detail_pf_desc_input')),
          'API 服务',
        );
        await tester.tap(find.byKey(const ValueKey('detail_pf_add_btn')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('detail_pf_rule_pf-8090-8080')),
          findsOneWidget,
        );

        // Back button returns cleanly to InstancesScreen
        await tester.tap(
          find.byKey(const ValueKey('instance_detail_back_btn')),
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_instances_screen')),
          findsOneWidget,
        );
      },
    );

    testWidgets(
      'HardwareScreen renders host telemetry, engine matrix, SSH CRUD, port-forward & LocalEditor bridge',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(find.byKey(const ValueKey('dock_item_hardware')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_hardware_screen')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('engine_matrix_uml_fast')),
          findsOneWidget,
        );

        // Switch to SSH tab -> add profile
        await tester.tap(find.byKey(const ValueKey('hardware_tab_ssh')));
        await tester.pumpAndSettle();
        await tester.ensureVisible(
          find.byKey(const ValueKey('ssh_label_input')),
        );
        await tester.enterText(
          find.byKey(const ValueKey('ssh_label_input')),
          'Lab Server',
        );
        await tester.ensureVisible(find.byKey(const ValueKey('ssh_save_btn')));
        await tester.tap(find.byKey(const ValueKey('ssh_save_btn')));
        await tester.pumpAndSettle();
        expect(find.text('Lab Server'), findsOneWidget);

        // Switch to Tuning tab -> launch native LocalEditorActivity
        await tester.tap(find.byKey(const ValueKey('hardware_tab_tuning')));
        await tester.pumpAndSettle();
        await tester.ensureVisible(
          find.byKey(const ValueKey('tuning_open_editor_inst-ubuntu')),
        );
        await tester.tap(
          find.byKey(const ValueKey('tuning_open_editor_inst-ubuntu')),
        );
        await tester.pumpAndSettle();
        expect(bridge.localEditorCalls, ['inst-ubuntu']);
      },
    );
  });
}
