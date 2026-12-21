import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart' show FilledButton;
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/services/secondary_page_service.dart';
import 'package:orchestella_flutter/ui/core/glass/prism_controls.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

class _ConnectionsBridge extends FakeWorkspaceBridgeService {
  _ConnectionsBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  final writes = <PortForwardMutationRequest>[];
  final quotas = <InstanceHardwareUpdateRequest>[];
  int? safeRam;

  @override
  Future<HostHardwareInfoData> getHostHardwareInfo() async {
    final host = await super.getHostHardwareInfo();
    host.maxSafeRamMb = safeRam ?? host.maxSafeRamMb;
    return host;
  }

  @override
  Future<CommandResult> addPortForward(
    PortForwardMutationRequest request,
  ) async {
    writes.add(request);
    if (request.hostPort == 3632) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: currentSnapshot.version,
        retryable: false,
        errorCode: 'RESERVED_HOST_PORT',
      );
    }
    return super.addPortForward(request);
  }

  @override
  Future<CommandResult> updateInstanceHardware(
    InstanceHardwareUpdateRequest request,
  ) {
    quotas.add(request);
    return super.updateInstanceHardware(request);
  }
}

// Render the replacement pages in both themes. Inspect pixels in memory so
// the checks do not depend on an Android screenshot directory or a device.
Future<double> _luminance(
  WidgetTester tester,
  GlobalKey key,
  Finder area,
) async {
  final rect = tester.getRect(area);
  final boundary =
      key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
  final sample = rect.intersect(Offset.zero & boundary.size);
  expect(sample.width, greaterThan(32));
  expect(sample.height, greaterThan(24));
  final result = await tester.runAsync(() async {
    final image = await boundary.toImage();
    try {
      final bytes = (await image.toByteData(
        format: ui.ImageByteFormat.rawRgba,
      ))!;
      final levels = <int>[];
      for (int y = sample.top.ceil(); y < sample.bottom.floor(); y += 2) {
        for (int x = sample.left.ceil(); x < sample.right.floor(); x += 2) {
          final i = 4 * (y * image.width + x);
          levels.add(
            (bytes.getUint8(i) +
                    2 * bytes.getUint8(i + 1) +
                    bytes.getUint8(i + 2)) ~/
                4,
          );
        }
      }
      levels.sort();
      expect(
        levels.last - levels.first,
        greaterThan(60),
        reason: 'blank $area',
      );
      return levels[levels.length ~/ 2].toDouble();
    } finally {
      image.dispose();
    }
  });
  return result!;
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<void> tap(WidgetTester tester, String key) async {
    final target = workspaceTarget(key);
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> show(
    WidgetTester tester,
    FakeWorkspaceBridgeService bridge,
    GlobalKey key,
  ) async {
    await tester.binding.setSurfaceSize(const Size(360, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(
      RepaintBoundary(
        key: key,
        child: OrchestellaFlutterApp(bridgeService: bridge),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets(
    'SSH edits keep the original binding and cancellation keeps the saved profile',
    (tester) async {
      final bridge = _ConnectionsBridge();
      final saved = bridge.sshProfiles.single;
      saved.authMode = 'AGENT_NONE';
      saved.instanceId = 'inst-debian';
      final calls = <MethodCall>[];
      final messenger = tester.binding.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(secondaryPages, (call) async {
        calls.add(call);
        throw PlatformException(code: 'NO_HANDLER');
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(secondaryPages, null),
      );
      await show(tester, bridge, GlobalKey());
      await tap(tester, 'dock_item_hardware');
      await tap(tester, 'hardware_tab_ssh');
      await tap(tester, 'ssh_open_${saved.id}');
      expect(calls.single.method, 'ssh.open');
      expect(calls.single.arguments, saved.id);
      expect(find.textContaining('无法打开 SSH 客户端'), findsOneWidget);
      await tap(tester, 'ssh_edit_${saved.id}');
      await tester.enterText(workspaceTarget('ssh_port_input'), '65536');
      await tap(tester, 'ssh_save_btn');
      expect(bridge.sshProfiles.single.port, 2222);
      await tester.enterText(workspaceTarget('ssh_port_input'), '65535');
      await tap(tester, 'ssh_save_btn');
      final updated = bridge.sshProfiles.single;
      expect(updated.id, saved.id);
      expect(updated.port, 65535);
      expect(updated.instanceId, 'inst-debian');
      expect(updated.authMode, 'AGENT_NONE');
      await tap(tester, 'ssh_delete_${saved.id}');
      await tap(tester, 'confirm_dialog_cancel_btn');
      expect(bridge.sshProfiles, hasLength(1));
    },
  );

  testWidgets(
    'port errors follow their fields and editing cannot cross instances',
    (tester) async {
      final bridge = _ConnectionsBridge();
      await show(tester, bridge, GlobalKey());
      await tap(tester, 'dock_item_hardware');
      await tap(tester, 'hardware_tab_ports');
      await tap(tester, 'hw_pf_edit_pf-ssh-2222');
      String input(String id) => tester
          .widget<EditableText>(
            find.descendant(
              of: workspaceTarget(id),
              matching: find.byType(EditableText),
            ),
          )
          .controller
          .text;
      expect(input('hw_pf_host_input'), '2222');
      expect(input('hw_pf_guest_input'), '22');
      expect(input('hw_pf_desc_input'), 'OpenSSH 服务');
      await tester.enterText(workspaceTarget('hw_pf_host_input'), '3632');
      await tap(tester, 'hw_pf_add_btn');
      expect(bridge.writes.single.ruleId, 'pf-ssh-2222');
      expect(find.text('编译通道保留端口'), findsOneWidget);
      await tester.enterText(workspaceTarget('hw_pf_host_input'), '8080');
      await tester.enterText(workspaceTarget('hw_pf_guest_input'), '0');
      await tap(tester, 'hw_pf_add_btn');
      expect(find.text('编译通道保留端口'), findsNothing);
      expect(find.text('范围 1–65535'), findsOneWidget);
      await tester.enterText(workspaceTarget('hw_pf_guest_input'), '22');
      await tap(tester, 'hw_pf_add_btn');
      expect(find.text('端口已占用'), findsOneWidget);
      expect(find.text('范围 1–65535'), findsNothing);
      await tap(tester, 'hw_pf_cancel_edit');
      expect(input('hw_pf_host_input'), isEmpty);
      expect(find.text('端口已占用'), findsNothing);
      await tap(tester, 'hw_pf_edit_pf-ssh-2222');
      await tap(tester, 'pf_pick_instance_inst-debian');
      expect(input('hw_pf_desc_input'), isEmpty);
      expect(workspaceTarget('hw_pf_cancel_edit'), findsNothing);
      expect(bridge.portForwards['inst-ubuntu'], hasLength(2));
      expect(bridge.portForwards['inst-debian'], hasLength(1));
      expect(bridge.writes.every((r) => r.instanceId == 'inst-ubuntu'), isTrue);
    },
  );

  testWidgets(
    'quota changes honour the probe and never use a different instance reply',
    (tester) async {
      final bridge = _ConnectionsBridge();
      final messenger = tester.binding.defaultBinaryMessenger;
      var current = false;
      messenger.setMockMethodCallHandler(secondaryPages, (call) async {
        expect(call.method, 'hardware.gpu');
        expect(call.arguments, 'inst-debian');
        return {
          'id': current ? 'inst-debian' : 'inst-ubuntu',
          'title': '测试图形后端',
          'available': true,
          'detail': '仅检测到宿主能力',
        };
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(secondaryPages, null),
      );
      await show(tester, bridge, GlobalKey());
      await tap(tester, 'dock_item_instances');
      await tap(tester, 'instance_detail_btn_inst-debian');
      await tap(tester, 'detail_tab_hardware');
      PreferenceSwitch gpu() =>
          tester.widget(workspaceTarget('detail_hw_gpu_switch'));
      expect(gpu().onChanged, isNull);
      expect(find.text('测试图形后端'), findsNothing);
      current = true;
      await tap(tester, 'detail_tab_overview');
      await tap(tester, 'detail_tab_hardware');
      expect(gpu().onChanged, isNotNull);
      expect(find.text('仅检测到宿主能力'), findsOneWidget);
      final before = gpu().value;
      await tap(tester, 'detail_hw_gpu_switch');
      expect(gpu().value, !before);
      final sliders = tester
          .widgetList<IntensitySlider>(find.byType(IntensitySlider))
          .toList();
      expect(bridge.quotas, isEmpty);
      sliders.first.onChanged!(99);
      sliders[1].onChanged!(1000);
      sliders.last.onChanged!(0);
      await tester.pumpAndSettle();
      final clamped = tester
          .widgetList<IntensitySlider>(find.byType(IntensitySlider))
          .toList();
      expect(clamped.first.value, 8);
      expect(clamped[1].value, 1024);
      expect(clamped.last.value, sliders.last.min);
      sliders.first.onChanged!(4);
      sliders[1].onChanged!(2048);
      sliders.last.onChanged!(sliders.last.value + 1);
      await tester.pumpAndSettle();
      await tap(tester, 'detail_hw_save_btn');
      final request = bridge.quotas.single;
      expect(request.instanceId, 'inst-debian');
      expect(request.cpuCores, 4);
      expect(request.ramMb, 2048);
      expect(request.diskGb, sliders.last.value.toInt() + 1);
      expect(request.gpuAccelerationEnabled, !before);
    },
  );

  testWidgets('out-of-budget RAM keeps save disabled until corrected', (
    tester,
  ) async {
    final bridge = _ConnectionsBridge()..safeRam = 768;
    await show(tester, bridge, GlobalKey());
    await tap(tester, 'dock_item_instances');
    await tap(tester, 'instance_detail_btn_inst-debian');
    await tap(tester, 'detail_tab_hardware');
    FilledButton save() => tester.widget(workspaceTarget('detail_hw_save_btn'));
    expect(save().onPressed, isNull);
    final ram = tester
        .widgetList<IntensitySlider>(find.byType(IntensitySlider))
        .elementAt(1);
    expect(ram.max, 768);
    ram.onChanged!(512);
    await tester.pumpAndSettle();
    expect(save().onPressed, isNotNull);
    expect(bridge.quotas, isEmpty);
  });

  testWidgets(
    'empty state is replaced by a persisted list and returns after refresh',
    (tester) async {
      final bridge = _ConnectionsBridge();
      final rules = bridge.portForwards['inst-ubuntu']!;
      final sample = rules.first;
      rules.clear();
      await show(tester, bridge, GlobalKey());
      await tap(tester, 'dock_item_hardware');
      await tap(tester, 'hardware_tab_ports');
      final empty = find.text('当前实例暂无端口转发规则。');
      expect(empty, findsOneWidget);
      for (int i = 0; i < 64; i++) {
        rules.add(
          PortForwardRuleData.decode(sample.encode())
            ..id = 'sample-$i'
            ..hostPort = 9000 + i,
        );
      }
      await tap(tester, 'hardware_refresh_btn');
      expect(empty, findsNothing);
      expect(workspaceTarget('hw_pf_rule_sample-63'), findsOneWidget);
      rules.clear();
      await tap(tester, 'hardware_refresh_btn');
      expect(empty, findsOneWidget);
      expect(workspaceTarget('hw_pf_rule_sample-0'), findsNothing);
    },
  );

  for (final dark in [false, true]) {
    testWidgets(
      'terminal preferences restore from current values, dark=$dark',
      (tester) async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            isDark: dark,
            reduceMotion: true,
          ),
        );
        final key = GlobalKey();
        await show(tester, bridge, key);
        await tap(tester, 'dock_item_config');
        await tap(tester, 'settings_nav_system');
        const defaults = {
          'keep_screen': false,
          'canvas_renderer': true,
          'bell_haptic': true,
          'bell_flash': true,
        };
        for (final entry in defaults.entries) {
          final name = 'settings_switch_${entry.key}';
          final row = workspaceTarget(name);
          await tester.ensureVisible(row);
          await tester.pumpAndSettle();
          expect(tester.getSize(row).height, greaterThanOrEqualTo(48));
          expect(tester.widget<PreferenceSwitch>(row).value, entry.value);
          if (entry.key == 'canvas_renderer') {
            final level = await _luminance(tester, key, row);
            expect(level, dark ? lessThan(128) : greaterThan(128));
          }
          await tap(tester, name);
          expect(tester.widget<PreferenceSwitch>(row).value, !entry.value);
          if (entry.key == 'bell_haptic') {
            expect(bridge.appSettings.terminalBellFlash, isTrue);
          }
        }
        expect(bridge.appSettings.terminalCanvasRenderer, isFalse);
        expect(bridge.appSettings.terminalKeepScreenOn, isTrue);
        expect(bridge.appSettings.terminalBellHaptic, isFalse);
        expect(bridge.appSettings.terminalBellFlash, isFalse);
        await tap(tester, 'settings_sub_back_btn');
        bridge.appSettings
          ..terminalBellHaptic = true
          ..terminalKeepScreenOn = false;
        await tap(tester, 'settings_nav_system');
        for (final name in defaults.keys) {
          final row = workspaceTarget('settings_switch_$name');
          expect(
            tester.widget<PreferenceSwitch>(row).value,
            name == 'bell_haptic',
          );
        }
        expect(bridge.legacyRouteCalls, isEmpty);
      },
    );

    testWidgets(
      'SSH, ports and quota render with independent tabs, dark=$dark',
      (tester) async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            isDark: dark,
            reduceMotion: true,
          ),
        );
        final key = GlobalKey();
        await show(tester, bridge, key);
        Future<void> verifyPaint(String id) async {
          final target = workspaceTarget(id);
          await tester.ensureVisible(target);
          await tester.pumpAndSettle();
          final level = await _luminance(tester, key, target);
          expect(level, dark ? lessThan(128) : greaterThan(128));
        }

        await tap(tester, 'dock_item_hardware');
        await tap(tester, 'hardware_tab_ssh');
        await verifyPaint('ssh_profile_ssh-ubuntu-local');
        await tap(tester, 'hardware_tab_ports');
        await verifyPaint('hw_pf_rule_pf-ssh-2222');
        expect(find.text('当前实例暂无端口转发规则。'), findsNothing);
        await tap(tester, 'dock_item_instances');
        await tap(tester, 'instance_detail_btn_inst-debian');
        await tap(tester, 'detail_tab_hardware');
        await tap(tester, 'detail_tab_hardware');
        final serviceTab = find.text('服务与端口').evaluate().isNotEmpty
            ? '服务与端口'
            : 'SSH 与端口';
        for (final tab in ['概览', '配额', serviceTab, '诊断']) {
          final data = find.semantics
              .byLabel(tab)
              .evaluate()
              .single
              .getSemanticsData();
          expect(data.flagsCollection.isButton, isTrue);
          expect(data.hasAction(ui.SemanticsAction.tap), isTrue);
          expect(
            data.flagsCollection.isSelected,
            tab == '配额' ? ui.Tristate.isTrue : ui.Tristate.isFalse,
          );
        }
        await verifyPaint('detail_hw_gpu_switch');
        final sliders = tester
            .widgetList<IntensitySlider>(find.byType(IntensitySlider))
            .toList();
        expect(sliders, hasLength(3));
        expect(sliders.first.min, 1);
        expect(sliders.first.max, 8);
        expect(sliders.first.divisions, 7);
        expect(sliders[1].min, 512);
        expect(sliders[1].max, 10240);
        expect((sliders[1].max - sliders[1].min) / sliders[1].divisions, 256);
        expect(sliders[2].min, sliders[2].value);
        expect(sliders[2].max, 64);
        await tester.binding.handlePopRoute();
        await tester.pumpAndSettle();
        expect(workspaceTarget('shell_instances_screen'), findsOneWidget);
        await tap(tester, 'instance_detail_btn_inst-debian');
        await tap(tester, 'detail_tab_network');
        await tap(tester, 'instance_detail_back_btn');
        expect(workspaceTarget('shell_instances_screen'), findsOneWidget);
        expect(bridge.legacyRouteCalls, isEmpty);
        expect(tester.takeException(), isNull);
      },
    );
  }
}
