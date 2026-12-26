import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/motion/optical_breathing_rim.dart';
import 'package:orchestella_flutter/ui/features/instances/instance_catalog.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

class _PageSizeBridge extends FakeWorkspaceBridgeService {
  _PageSizeBridge(this.pageSize)
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  final int pageSize;

  @override
  Future<HostHardwareInfoData> getHostHardwareInfo() async =>
      (await super.getHostHardwareInfo())..pageSizeBytes = pageSize;
}

class _PortBridge extends FakeWorkspaceBridgeService {
  _PortBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true)) {
    portForwards['inst-ubuntu']!.clear();
  }

  Completer<void>? delayAdd;

  @override
  Future<CommandResult> addPortForward(
    PortForwardMutationRequest request,
  ) async {
    final result = await super.addPortForward(request);
    await delayAdd?.future;
    if (result.status == CommandStatus.completed) {
      result.message = '转发规则已应用，尚未验证目标服务';
    }
    return result;
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group('Stage 2A: Instances, Instance Detail & Hardware / Connections', () {
    Future<void> tap(WidgetTester tester, Finder target) async {
      await tester.ensureVisible(target);
      await tester.tap(target);
      await tester.pumpAndSettle();
    }

    for (final page in {
      -1: '页大小未知',
      4096: '4 KB 页',
      16384: '16 KB 页',
    }.entries) {
      testWidgets('hardware renders host page-size probe ${page.key}', (
        tester,
      ) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        await tester.pumpWidget(
          OrchestellaFlutterApp(bridgeService: _PageSizeBridge(page.key)),
        );
        await tester.pumpAndSettle();
        await tap(tester, workspaceTarget('dock_item_hardware'));
        expect(find.textContaining('arm64-v8a · ${page.value}'), findsNothing);
        await tap(tester, workspaceTarget('hardware_host_info'));
        expect(
          find.textContaining('arm64-v8a · ${page.value}'),
          findsOneWidget,
        );
        expect(find.textContaining('0 KB 页'), findsNothing);
      });
    }

    Future<_PortBridge> openPorts(WidgetTester tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _PortBridge();
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tap(tester, workspaceTarget('dock_item_hardware'));
      await tap(tester, workspaceTarget('hardware_tab_ports'));
      return bridge;
    }

    Future<void> addRule(WidgetTester tester) async {
      await tester.enterText(workspaceTarget('hw_pf_host_input'), '2222');
      await tester.enterText(workspaceTarget('hw_pf_guest_input'), '22');
      await tap(tester, workspaceTarget('hw_pf_add_btn'));
    }

    testWidgets(
      'hardware ports replace the applied banner on last deletion and refresh',
      (tester) async {
        await openPorts(tester);
        await addRule(tester);
        expect(find.text('转发规则已应用，尚未验证目标服务'), findsOneWidget);
        await tap(tester, find.byTooltip('删除转发规则'));
        expect(find.text('当前实例暂无端口转发规则。'), findsOneWidget);
        expect(find.textContaining('转发规则已应用'), findsNothing);
        expect(find.text('端口转发规则已删除'), findsOneWidget);
        await tap(tester, workspaceTarget('hardware_refresh_btn'));
        expect(find.text('端口转发规则已删除'), findsNothing);
        expect(find.textContaining('转发规则已应用'), findsNothing);
      },
    );

    testWidgets(
      'hardware ports never carry an applied banner into a different target',
      (tester) async {
        final bridge = await openPorts(tester);
        await addRule(tester);
        await tap(tester, workspaceTarget('pf_pick_instance_inst-debian'));
        expect(find.textContaining('转发规则已应用'), findsNothing);
        expect(workspaceTarget('hw_pf_rule_pf-deb-2223'), findsOneWidget);
        expect(find.textContaining('已保存，启动会话后应用'), findsOneWidget);
        await tap(tester, workspaceTarget('pf_pick_instance_inst-ubuntu'));
        bridge.delayAdd = Completer<void>();
        await tester.enterText(workspaceTarget('hw_pf_host_input'), '2244');
        await tester.enterText(workspaceTarget('hw_pf_guest_input'), '22');
        await tap(tester, workspaceTarget('hw_pf_add_btn'));
        await tap(tester, workspaceTarget('pf_pick_instance_inst-debian'));
        bridge.delayAdd!.complete();
        await tester.pumpAndSettle();
        expect(find.textContaining('转发规则已应用'), findsNothing);
        expect(workspaceTarget('hw_pf_rule_pf-deb-2223'), findsOneWidget);
      },
    );

    for (final viaSheet in [true, false]) {
      testWidgets('Detail stays in Flutter, via session sheet: $viaSheet', (
        tester,
      ) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        Finder key(String name) => workspaceTarget(name);
        if (viaSheet) {
          await tester.tap(key('secondary_detail_btn'));
          await tester.pumpAndSettle();
          expect(key('detail_sheet_open_native_btn'), findsNothing);
          await tester.tap(key('detail_sheet_open_flutter_btn'));
        } else {
          await tester.tap(key('dock_item_instances'));
          await tester.pumpAndSettle();
          await tester.tap(key('instance_detail_btn_inst-ubuntu'));
        }
        await tester.pumpAndSettle();
        expect(key('instance_detail_legacy_btn'), findsNothing);
        await tester.tap(key('detail_tab_diagnostics'));
        await tester.pumpAndSettle();
        await tester.ensureVisible(key('detail_open_logs_btn'));
        await tester.tap(key('detail_open_logs_btn'));
        await tester.pumpAndSettle();
        expect(key('log_viewer_screen'), findsOneWidget);
        expect(bridge.legacyRouteCalls, isEmpty);
      });
    }

    testWidgets(
      'delete confirmation keeps its editor focused as the keyboard opens',
      (tester) async {
        tester.view.devicePixelRatio = 3;
        tester.view.physicalSize = const Size(1200, 2608);
        addTearDown(tester.view.reset);
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        Future<void> advance() async {
          await tester.pump();
          await tester.pump(const Duration(milliseconds: 650));
          await tester.pump();
        }

        await advance();
        await tester.tap(workspaceTarget('dock_item_instances'));
        await advance();
        final more = find.byKey(const ValueKey('instance_more_inst-debian'));
        await tester.ensureVisible(more);
        await tester.tap(more);
        await advance();
        await tester.tap(find.byKey(const ValueKey('menu_action_delete')));
        await advance();
        await advance();
        final field = find.byKey(const ValueKey('confirm_dialog_phrase_field'));
        await tester.tap(field);
        await tester.pump();
        tester.testTextInput.enterText('确认');
        await tester.pump();
        final focus = FocusManager.instance.primaryFocus!;
        for (final bottom in [120.0, 540.0, 1015.0, 880.0]) {
          tester.view.viewInsets = FakeViewPadding(bottom: bottom);
          await tester.pump(const Duration(milliseconds: 50));
          expect(FocusManager.instance.primaryFocus, same(focus));
          expect(tester.testTextInput.hasAnyClients, isTrue);
          expect(find.text('确认'), findsOneWidget);
        }
        expect(bridge.deleteInstanceCalls, isEmpty);
        tester.testTextInput.enterText('确认删除');
        await tester.pump();
        await tester.tap(
          find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
        );
        await advance();
        expect(bridge.deleteInstanceCalls, ['inst-debian']);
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
        await tester.tap(workspaceTarget('dock_item_instances'));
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

        await tester.tap(workspaceTarget('dock_item_instances'));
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
      'UML editing opens the selected terminal without exposing a service',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final snapshot = buildSampleSnapshot(reduceMotion: true);
        snapshot.instances.first.engineId = 'user_mode_kernel';
        final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        await tap(tester, workspaceTarget('dock_item_hardware'));
        await tap(tester, workspaceTarget('hardware_tab_tuning'));
        expect(find.text('在终端编辑'), findsOneWidget);
        await tap(tester, workspaceTarget('tuning_open_editor_inst-ubuntu'));
        expect(bridge.openTerminalCalls, ['inst-ubuntu']);
        expect(bridge.localEditorCalls, isEmpty);
      },
    );

    testWidgets(
      'HardwareScreen renders host telemetry, engine matrix, SSH CRUD, port-forward & LocalEditor bridge',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final snapshot = buildSampleSnapshot(reduceMotion: true);
        snapshot.instances.first.engineId = 'software_virtualization';
        final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(workspaceTarget('dock_item_hardware'));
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

    testWidgets(
      'duplicate instance names are disambiguated across hardware ports, tuning, and quotas',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final base = buildSampleSnapshot(reduceMotion: true);
        final qemuDebian = InstanceSummary(
          id: 'inst-deb-qemu',
          name: 'Debian 13',
          hostname: 'orchestella',
          distroId: 'debian',
          engineId: 'qemu',
          engineLabel: 'QEMU 模拟',
          status: InstanceStatus.running,
          cpuCores: 4,
          ramMb: 4096,
          diskGb: 8,
          canLaunch: false,
          canStop: true,
          canOpenTerminal: true,
          canOpenDesktop: false,
        );
        final umlDebian = InstanceSummary(
          id: 'inst-deb-uml',
          name: 'Debian 13',
          hostname: 'qauml',
          distroId: 'debian',
          engineId: 'uml',
          engineLabel: 'UML 用户态内核',
          status: InstanceStatus.stopped,
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canLaunch: true,
          canStop: false,
          canOpenTerminal: false,
          canOpenDesktop: false,
        );
        final sameHostSecond = InstanceSummary(
          id: 'inst-deb-uml2',
          name: 'Debian 13',
          hostname: 'orchestella',
          distroId: 'debian',
          engineId: 'uml',
          engineLabel: 'UML 用户态内核',
          status: InstanceStatus.stopped,
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canLaunch: true,
          canStop: false,
          canOpenTerminal: false,
          canOpenDesktop: false,
        );
        expect(
          disambiguatedInstanceLabel(qemuDebian, [qemuDebian, umlDebian]),
          'Debian 13 · orchestella',
        );
        expect(
          disambiguatedInstanceLabel(umlDebian, [qemuDebian, umlDebian]),
          'Debian 13 · qauml',
        );
        expect(
          disambiguatedInstanceLabel(qemuDebian, [qemuDebian, sameHostSecond]),
          'Debian 13 · orchestella · QEMU 模拟',
        );

        // Shared name + host + engine + shared 8-char ID prefix must still stay unique.
        final sameEnginePeerA = InstanceSummary(
          id: 'inst-deb-00001-alpha',
          name: 'Debian 13',
          hostname: 'orchestella',
          distroId: 'debian',
          engineId: 'qemu',
          engineLabel: 'QEMU 模拟',
          status: InstanceStatus.stopped,
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canLaunch: true,
          canStop: false,
          canOpenTerminal: false,
          canOpenDesktop: false,
        );
        final sameEnginePeerB = InstanceSummary(
          id: 'inst-deb-00002-bravo',
          name: 'Debian 13',
          hostname: 'orchestella',
          distroId: 'debian',
          engineId: 'qemu',
          engineLabel: 'QEMU 模拟',
          status: InstanceStatus.stopped,
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canLaunch: true,
          canStop: false,
          canOpenTerminal: false,
          canOpenDesktop: false,
        );
        final samePrefixAndSuffixA = InstanceSummary(
          id: 'inst-deb-midA-shared99',
          name: 'Debian 13',
          hostname: 'orchestella',
          distroId: 'debian',
          engineId: 'qemu',
          engineLabel: 'QEMU 模拟',
          status: InstanceStatus.stopped,
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canLaunch: true,
          canStop: false,
          canOpenTerminal: false,
          canOpenDesktop: false,
        );
        final samePrefixAndSuffixB = InstanceSummary(
          id: 'inst-deb-midB-shared99',
          name: 'Debian 13',
          hostname: 'orchestella',
          distroId: 'debian',
          engineId: 'qemu',
          engineLabel: 'QEMU 模拟',
          status: InstanceStatus.stopped,
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canLaunch: true,
          canStop: false,
          canOpenTerminal: false,
          canOpenDesktop: false,
        );
        final labelA = disambiguatedInstanceLabel(sameEnginePeerA, [
          sameEnginePeerA,
          sameEnginePeerB,
        ]);
        final labelB = disambiguatedInstanceLabel(sameEnginePeerB, [
          sameEnginePeerA,
          sameEnginePeerB,
        ]);
        expect(labelA, isNot(equals(labelB)));
        expect(labelA, contains('01-alpha'));
        expect(labelB, contains('02-bravo'));
        final fullA = disambiguatedInstanceLabel(samePrefixAndSuffixA, [
          samePrefixAndSuffixA,
          samePrefixAndSuffixB,
        ]);
        final fullB = disambiguatedInstanceLabel(samePrefixAndSuffixB, [
          samePrefixAndSuffixA,
          samePrefixAndSuffixB,
        ]);
        expect(fullA, isNot(equals(fullB)));
        expect(fullA, contains('inst-deb-midA-shared99'));
        expect(fullB, contains('inst-deb-midB-shared99'));

        final dupSnap = WorkspaceSnapshot(
          version: base.version,
          activeInstanceId: qemuDebian.id,
          instances: [qemuDebian, umlDebian],
          telemetry: base.telemetry,
          theme: base.theme,
          capabilities: base.capabilities,
          recommendationLabel: base.recommendationLabel,
          recommendationDetail: base.recommendationDetail,
        );
        final bridge = FakeWorkspaceBridgeService(initialSnapshot: dupSnap);
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Recent switcher shows disambiguated duplicate label.
        expect(find.text('Debian 13 · qauml'), findsOneWidget);

        // Hardware -> Host disk quota + Ports picker + Tuning cards disambiguate both.
        await tap(tester, workspaceTarget('dock_item_hardware'));
        await tap(tester, workspaceTarget('hardware_disk_quotas'));
        expect(find.textContaining('Debian 13 · orchestella'), findsWidgets);
        expect(find.textContaining('Debian 13 · qauml'), findsWidgets);

        await tap(tester, workspaceTarget('hardware_tab_ports'));
        expect(
          workspaceTarget('pf_pick_instance_inst-deb-qemu'),
          findsOneWidget,
        );
        expect(
          workspaceTarget('pf_pick_instance_inst-deb-uml'),
          findsOneWidget,
        );
        expect(find.text('Debian 13 · orchestella'), findsWidgets);
        expect(find.text('Debian 13 · qauml'), findsWidgets);

        await tap(tester, workspaceTarget('hardware_tab_tuning'));
        expect(find.text('Debian 13 · orchestella'), findsOneWidget);
        expect(find.text('Debian 13 · qauml'), findsOneWidget);

        // Settings -> Guest Features header disambiguates duplicate instance name.
        await tap(tester, workspaceTarget('dock_item_config'));
        await tap(tester, workspaceTarget('settings_nav_guest_features'));
        expect(find.text('Debian 13 · orchestella'), findsOneWidget);
        await tap(tester, workspaceTarget('guest_features_back_btn'));
      },
    );

    testWidgets(
      'long disambiguated hostnames do not overflow at 320dp width and 2.0x text scale',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(320, 640));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final base = buildSampleSnapshot(reduceMotion: true);
        final longA = InstanceSummary(
          id: 'inst-long-a',
          name: 'Debian 13',
          hostname: 'very-long-production-build-node-arm64-alpha',
          distroId: 'debian',
          engineId: 'qemu',
          engineLabel: 'QEMU 模拟',
          status: InstanceStatus.running,
          cpuCores: 4,
          ramMb: 4096,
          diskGb: 16,
          canLaunch: false,
          canStop: true,
          canOpenTerminal: true,
          canOpenDesktop: false,
        );
        final longB = InstanceSummary(
          id: 'inst-long-b',
          name: 'Debian 13',
          hostname: 'very-long-isolated-qa-kernel-node-arm64-beta',
          distroId: 'debian',
          engineId: 'uml',
          engineLabel: 'UML 用户态内核',
          status: InstanceStatus.stopped,
          cpuCores: 2,
          ramMb: 2048,
          diskGb: 8,
          canLaunch: true,
          canStop: false,
          canOpenTerminal: false,
          canOpenDesktop: false,
        );
        final snap = WorkspaceSnapshot(
          version: base.version,
          activeInstanceId: longA.id,
          instances: [longA, longB],
          telemetry: base.telemetry,
          theme: base.theme,
          capabilities: base.capabilities,
          recommendationLabel: base.recommendationLabel,
          recommendationDetail: base.recommendationDetail,
        );
        final bridge = FakeWorkspaceBridgeService(initialSnapshot: snap);
        await tester.pumpWidget(
          MediaQuery(
            data: const MediaQueryData(
              size: Size(320, 640),
              textScaler: TextScaler.linear(2.0),
            ),
            child: OrchestellaFlutterApp(bridgeService: bridge),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        await tap(tester, workspaceTarget('dock_item_hardware'));
        expect(tester.takeException(), isNull);
        await tap(tester, workspaceTarget('hardware_tab_ports'));
        expect(tester.takeException(), isNull);
        await tap(tester, workspaceTarget('hardware_tab_tuning'));
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'LAN UDP shows a dialable address and requires consent again after pause',
      (tester) async {
        final bridge = await openPorts(tester);
        await tap(tester, workspaceTarget('hw_pf_protocol_udp'));
        await tap(tester, workspaceTarget('hw_pf_bind_0.0.0.0'));
        expect(workspaceTarget('hw_pf_lan_warning'), findsOneWidget);

        await tester.enterText(workspaceTarget('hw_pf_host_input'), '5353');
        await tester.enterText(workspaceTarget('hw_pf_guest_input'), '5353');
        await tester.enterText(workspaceTarget('hw_pf_desc_input'), 'mDNS UDP');
        await tap(tester, workspaceTarget('hw_pf_add_btn'));

        expect(find.textContaining('手机 UDP 端口 5353'), findsOneWidget);
        expect(find.textContaining('切换网络或重启实例会关闭访问'), findsOneWidget);
        await tap(tester, workspaceTarget('confirm_dialog_cancel_btn'));
        expect(bridge.portForwards['inst-ubuntu'], isEmpty);

        await tap(tester, workspaceTarget('hw_pf_add_btn'));
        await tap(tester, workspaceTarget('confirm_dialog_confirm_btn'));
        final added = bridge.portForwards['inst-ubuntu']!.single;
        expect(added.protocol, PortProtocolValue.udp);
        expect(added.bindAddress, '192.0.2.5');
        expect(added.lanExposed, isTrue);
        expect(find.text('192.0.2.5:5353 → 5353/UDP'), findsOneWidget);
        expect(find.textContaining('局域网可访问'), findsOneWidget);
        expect(workspaceTarget('hw_pf_lan_warning'), findsNothing);

        final toggle = workspaceTarget('hw_pf_toggle_${added.id}');
        await tap(tester, toggle);
        expect(bridge.portForwards['inst-ubuntu']!.single.enabled, isFalse);
        expect(find.textContaining('局域网可访问'), findsNothing);
        expect(find.textContaining('0.0.0.0'), findsNothing);
        await tap(tester, toggle);
        await tap(tester, workspaceTarget('confirm_dialog_cancel_btn'));
        expect(bridge.portForwards['inst-ubuntu']!.single.enabled, isFalse);
        await tap(tester, toggle);
        await tap(tester, workspaceTarget('confirm_dialog_confirm_btn'));
        expect(bridge.portForwards['inst-ubuntu']!.single.enabled, isTrue);
        expect(find.text('192.0.2.5:5353 → 5353/UDP'), findsOneWidget);
      },
    );
  });
}
