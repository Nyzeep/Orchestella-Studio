import 'package:flutter/rendering.dart' show RenderParagraph;
import 'package:flutter/semantics.dart' show OrdinalSortKey;
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/features/shared/storage_distribution.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

const _gib = 1 << 30;
const _mib = 1 << 20;
const _allShippedIds = [
  'debian',
  'ubuntu',
  'alpine',
  'arch',
  'fedora',
  'almalinux',
  'rocky',
  'opensuse',
];

class _CatalogFixtureBridge extends FakeWorkspaceBridgeService {
  _CatalogFixtureBridge(this.ids, {super.initialSnapshot});

  final List<String> ids;

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async => [
    for (final id in ids)
      DistroCatalogEntryData(
        id: id,
        displayName: id,
        version: id == 'opensuse' ? '15.6' : '24.04',
        architecture: 'arm64',
        category: 'server_lts',
        rootfsFileName: '$id.tar.xz',
        rootfsSizeBytes: 128 * _mib,
        sha256Prefix: '12345678',
        supportsUml: id == 'debian' || id == 'ubuntu' || id == 'alpine',
        supportsQemu: id != 'alpine',
        recommendedEngine: id == 'alpine' ? 'uml' : 'qemu',
        localAssetReady: id == 'debian',
        localAssetSummary: id == 'debian' ? '镜像已校验，避免重复下载。' : '尚无匹配缓存。',
        creatable: true,
        refusalReason: null,
        umlCandidateVersion: id == 'fedora' ? '45' : null,
      ),
  ];
}

class _DetailFixtureBridge extends FakeWorkspaceBridgeService {
  _DetailFixtureBridge({
    required this.engineId,
    required this.rootVolumeFormat,
    required this.diskPhysicalBytes,
    required this.diskCapacityBytes,
    bool canResetState = false,
    InstanceStatus status = InstanceStatus.stopped,
    super.initialSnapshot,
  }) : _canResetState = canResetState,
       _status = status;

  final String engineId;
  final String rootVolumeFormat;
  final int diskPhysicalBytes;
  final int diskCapacityBytes;
  final bool _canResetState;
  final InstanceStatus _status;

  @override
  Future<InstanceDetailData?> getInstanceDetail(String instanceId) async {
    final base = await super.getInstanceDetail(instanceId);
    if (base == null) return null;
    final summary = InstanceSummary.decode(base.summary.encode())
      ..engineId = engineId
      ..engineLabel = engineId == 'user_mode_kernel' ? 'UML · full' : 'QEMU'
      ..diskGb = diskCapacityBytes > 0 ? diskCapacityBytes ~/ _gib : 1
      ..status = _status
      ..canLaunch = _status == InstanceStatus.stopped;
    return InstanceDetailData(
      summary: summary,
      defaultUser: base.defaultUser,
      rootVolumePath: base.rootVolumePath,
      rootVolumeFormat: rootVolumeFormat,
      diskPhysicalBytes: diskPhysicalBytes,
      diskCapacityBytes: diskCapacityBytes,
      gpuAccelerationEnabled: false,
      ipAddress: base.ipAddress,
      sshCommand: base.sshCommand,
      capabilitySummary: base.capabilitySummary,
      displayTransportLabel: base.displayTransportLabel,
      recoveryGuidance: base.recoveryGuidance,
      crashSummary: base.crashSummary,
      canModifyHardware: _status == InstanceStatus.stopped,
      hardwareLockReason: null,
      canClone: _status == InstanceStatus.stopped,
      canResetState: _canResetState,
      canDelete: _status == InstanceStatus.stopped,
      canExportBackup: _status == InstanceStatus.stopped,
      exportBlockReason: null,
      portForwardCount: base.portForwardCount,
    );
  }
}

Future<void> _openWizard(WidgetTester tester, _CatalogFixtureBridge bridge) async {
  await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
  await tester.pumpAndSettle();
  final tab = workspaceTarget('dock_item_distros');
  await tester.ensureVisible(tab);
  await tester.tap(tab);
  await tester.pumpAndSettle();
  final open = find.byKey(const ValueKey('distros_open_wizard_btn'));
  await tester.ensureVisible(open);
  await tester.tap(open);
  await tester.pumpAndSettle();
}

Future<void> _openDetail(WidgetTester tester, _DetailFixtureBridge bridge) async {
  await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
  await tester.pumpAndSettle();
  final tab = workspaceTarget('dock_item_instances');
  await tester.ensureVisible(tab);
  await tester.tap(tab);
  await tester.pumpAndSettle();
  final btn = workspaceTarget('instance_detail_btn_inst-debian');
  // Large text can put the second card beyond the sliver cache. Scroll the
  // catalog itself until it builds the row, then clear the pinned search bar.
  if (btn.evaluate().isEmpty) {
    final list = find.descendant(
      of: workspaceTarget('instances_scroll_view'),
      matching: find.byWidgetPredicate(
        (w) => w is Scrollable && w.axisDirection == AxisDirection.down,
      ),
    );
    await tester.scrollUntilVisible(btn, 160, scrollable: list, maxScrolls: 12);
  }
  await Scrollable.ensureVisible(tester.element(btn), alignment: .5);
  await tester.pumpAndSettle();
  expect(btn.hitTestable(), findsOneWidget);
  await tester.tap(btn);
  await tester.pumpAndSettle();
  expect(workspaceTarget('instance_detail_inst-debian'), findsOneWidget);
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  test('capacityText formats binary IEC units honestly', () {
    expect(capacityText(0), '0 B');
    expect(capacityText(-1), '0 B');
    expect(capacityText(512), '<1 MiB');
    expect(capacityText(_mib), '1 MiB');
    expect(capacityText(512 * _mib), '512 MiB');
    expect(capacityText(3 * _gib), '3.0 GiB');
    expect(capacityText(3 * _gib, gibDecimals: 2), '3.00 GiB');
    // R12 Debian sparse rootfs: 5,797,680 * 512 bytes = 2.7645 GiB.
    expect(capacityText(5797680 * 512), '2.8 GiB');
    expect(capacityText(5797680 * 512, gibDecimals: 2), '2.76 GiB');
  });

  testWidgets(
    'wide landscape 8-distro wizard stays balanced at bottom with rocky expanded',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(860, 390));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _CatalogFixtureBridge(
        _allShippedIds,
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      await _openWizard(tester, bridge);

      Finder card(String id) => find.byKey(ValueKey('wizard_distro_$id'));

      // Balanced two-column placement within each group (even -> left, odd -> right).
      expect(
        tester.getCenter(card('ubuntu')).dx,
        greaterThan(tester.getCenter(card('debian')).dx),
      );
      expect(
        tester.getTopLeft(card('alpine')).dy,
        greaterThan(tester.getTopLeft(card('debian')).dy),
      );
      expect(
        tester.getCenter(card('alpine')).dx,
        closeTo(tester.getCenter(card('debian')).dx, 1.0),
      );

      // Semantics sort keys preserve logical reading order within a group.
      final semDebian = tester.getSemantics(card('debian'));
      final semUbuntu = tester.getSemantics(card('ubuntu'));
      final semAlpine = tester.getSemantics(card('alpine'));
      expect(semDebian.label, contains('debian'));
      expect(semUbuntu.label, contains('ubuntu'));
      expect(semAlpine.label, contains('alpine'));
      for (final (id, order) in [('debian', 0.0), ('ubuntu', 1.0), ('alpine', 2.0)]) {
        expect(
          find.ancestor(
            of: card(id),
            matching: find.byWidgetPredicate(
              (w) =>
                  w is Semantics &&
                  w.properties.sortKey is OrdinalSortKey &&
                  (w.properties.sortKey! as OrdinalSortKey).order == order,
            ),
          ),
          findsWidgets,
          reason: '$id should carry OrdinalSortKey($order)',
        );
      }

      // Scroll to bottom and expand rocky (right column of bottom group).
      final scroll = tester.state<ScrollableState>(
        find.descendant(
          of: find.byKey(const ValueKey('wizard_distro_scroll')),
          matching: find.byType(Scrollable),
        ),
      );
      scroll.position.jumpTo(scroll.position.maxScrollExtent);
      await tester.pumpAndSettle();
      final bottomOffset = scroll.position.pixels;

      // Collapsed bottom group diff: left (almalinux + opensuse) vs right (rocky).
      final leftBottomCollapsed = tester.getBottomLeft(card('opensuse')).dy;
      final rightBottomCollapsed = tester.getBottomLeft(card('rocky')).dy;
      expect((leftBottomCollapsed - rightBottomCollapsed).abs(), lessThanOrEqualTo(90));

      // Expand rocky and re-check both column edges + selection state.
      await tester.tap(card('rocky'));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('wizard_selected_summary')), findsOneWidget);
      expect(scroll.position.pixels, greaterThan(0));
      expect((scroll.position.pixels - bottomOffset).abs(), lessThanOrEqualTo(200));
      final leftBottomExpanded = tester.getBottomLeft(card('opensuse')).dy;
      final rightBottomExpanded = tester.getBottomLeft(card('rocky')).dy;
      expect((leftBottomExpanded - rightBottomExpanded).abs(), lessThanOrEqualTo(110));

      // Collapse rocky again: selection highlight stays, summary hides, no jump to top.
      await tester.tap(card('rocky'));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('wizard_selected_summary')), findsNothing);
      expect(
        tester.getSemantics(card('rocky')),
        isSemantics(
          isButton: true,
          hasSelectedState: true,
          isSelected: true,
          hasExpandedState: true,
          isExpanded: false,
        ),
      );
      expect(scroll.position.pixels, greaterThan(0));
      expect(tester.getSize(card('rocky')).height, greaterThanOrEqualTo(48));
      expect(
        tester.getSize(find.byKey(const ValueKey('wizard_native_install'))).height,
        greaterThanOrEqualTo(48),
      );
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'wide landscape handles 1 group (3 items) and skewed 2 groups (4+1)',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(860, 390));
      addTearDown(() => tester.binding.setSurfaceSize(null));

      // 1 group, 3 items -> 2 columns.
      await _openWizard(
        tester,
        _CatalogFixtureBridge(
          const ['debian', 'ubuntu', 'alpine'],
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        ),
      );
      expect(
        tester.getCenter(find.byKey(const ValueKey('wizard_distro_ubuntu'))).dx,
        greaterThan(
          tester.getCenter(find.byKey(const ValueKey('wizard_distro_debian'))).dx,
        ),
      );
      expect(tester.takeException(), isNull);

      // Skewed 2 groups (3 primary + 1 community? Add custom 'other' to make 4+1).
      await tester.pumpWidget(const SizedBox.shrink());
      await _openWizard(
        tester,
        _CatalogFixtureBridge(
          const ['debian', 'ubuntu', 'alpine', 'unknown_os', 'arch'],
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        ),
      );
      expect(find.byKey(const ValueKey('wizard_distro_arch')), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'instance detail distinguishes virtual quota, host st_blocks, and guest df in GiB/MiB',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 920));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = _DetailFixtureBridge(
        engineId: 'user_mode_kernel',
        rootVolumeFormat: '稀疏原始盘（显式声明）',
        diskPhysicalBytes: 5797680 * 512, // 2.7645 GiB
        diskCapacityBytes: 6 * _gib,
        canResetState: true,
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      await _openDetail(tester, bridge);

      expect(find.text('根卷宿主占用'), findsOneWidget);
      expect(find.text('46%'), findsOneWidget);
      expect(find.textContaining('46%'), findsOneWidget);
      expect(find.text('宿主已分配  2.76 GiB'), findsOneWidget);
      expect(find.text('未分配配额  3.24 GiB'), findsOneWidget);
      expect(find.text('2.76 GiB / 6.00 GiB'), findsOneWidget);
      expect(find.textContaining('宿主已分配'), findsWidgets);
      expect(find.textContaining('未分配配额'), findsWidgets);
      expect(find.text('虚拟逻辑容量'), findsOneWidget);
      expect(find.text('6.00 GiB（只增不减上限）'), findsOneWidget);
      expect(find.text('宿主已分配空间'), findsOneWidget);
      expect(find.textContaining('按宿主 st_blocks（512 B 块）统计'), findsOneWidget);
      expect(find.text('来宾内部可用空间'), findsOneWidget);
      expect(find.text('未在宿主端采集，请在来宾终端运行 df -h / 查看'), findsOneWidget);
      final guestFreeParagraph = tester.renderObject<RenderParagraph>(
        find.text('来宾内部可用空间'),
      );
      expect(
        guestFreeParagraph.text.toPlainText(),
        '来宾内部可用空间',
      );
      final fullWidth = guestFreeParagraph.size.width;
      final singleLineBoxes = guestFreeParagraph.getBoxesForSelection(
        const TextSelection(baseOffset: 0, extentOffset: 8),
      );
      expect(
        singleLineBoxes.map((b) => b.top.round()).toSet().length,
        1,
        reason: '来宾内部可用空间 should fit on a single line (width=$fullWidth)',
      );
      expect(find.textContaining(' GB'), findsNothing);
      expect(find.textContaining(' MB'), findsNothing);
      expect(find.byType(StorageDistribution), findsOneWidget);

      // Reset button touch target >= 48dp.
      expect(
        tester.getSize(find.byKey(const ValueKey('detail_reset_state_btn'))).height,
        greaterThanOrEqualTo(48),
      );

      // Hardware quota tab uses MiB / GiB and labels virtual logical capacity.
      await tester.tap(workspaceTarget('detail_tab_hardware'));
      await tester.pumpAndSettle();
      expect(find.text('根卷虚拟逻辑容量（只增不减）'), findsOneWidget);
      expect(find.textContaining('MiB（安全上限'), findsOneWidget);
      expect(find.textContaining('GiB（当前 6 GiB）'), findsOneWidget);
      expect(find.textContaining(' GB'), findsNothing);
      expect(find.textContaining(' MB'), findsNothing);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'instance detail handles unknown -1 host bytes, non-sparse volume, and over-quota honestly',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 920));
      addTearDown(() => tester.binding.setSurfaceSize(null));

      // Case 1: unknown -1 host allocated bytes.
      await _openDetail(
        tester,
        _DetailFixtureBridge(
          engineId: 'user_mode_kernel',
          rootVolumeFormat: '稀疏原始盘（显式声明）',
          diskPhysicalBytes: -1,
          diskCapacityBytes: 6 * _gib,
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        ),
      );
      expect(find.text('—'), findsOneWidget);
      expect(find.text('宿主已分配未知 · 虚拟容量 6.00 GiB'), findsOneWidget);
      expect(find.text('未知（宿主读取失败或溢出）'), findsOneWidget);
      expect(find.text('0%'), findsNothing);
      expect(find.text('100%'), findsNothing);
      expect(find.byType(StorageDistribution), findsNothing);
      expect(tester.takeException(), isNull);

      // Case 2: non-sparse QEMU image uses Files.size wording, not st_blocks.
      await tester.pumpWidget(const SizedBox.shrink());
      await _openDetail(
        tester,
        _DetailFixtureBridge(
          engineId: 'qemu',
          rootVolumeFormat: 'RAW 镜像（QEMU）',
          diskPhysicalBytes: 2 * _gib,
          diskCapacityBytes: 8 * _gib,
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        ),
      );
      expect(find.textContaining('按宿主文件大小统计'), findsOneWidget);
      expect(find.textContaining('st_blocks'), findsNothing);
      expect(tester.takeException(), isNull);

      // Case 3: host allocated > virtual logical capacity.
      await tester.pumpWidget(const SizedBox.shrink());
      await _openDetail(
        tester,
        _DetailFixtureBridge(
          engineId: 'qemu',
          rootVolumeFormat: 'RAW 镜像（QEMU）',
          diskPhysicalBytes: 7 * _gib,
          diskCapacityBytes: 6 * _gib,
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        ),
      );
      expect(find.text('>100%'), findsOneWidget);
      expect(find.text('宿主已分配空间超过虚拟逻辑容量，请检查根卷文件状态。'), findsOneWidget);
      expect(find.byType(StorageDistribution), findsNothing);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'wizard and instance detail stay clean across dark, light, HC, AMOLED, reduced motion and font scales',
    (tester) async {
      addTearDown(() => tester.binding.setSurfaceSize(null));
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);

      final configs = [
        (
          name: 'dark-landscape-1.0x',
          size: const Size(860, 390),
          scale: 1.0,
          snapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            reduceMotion: true,
          ),
        ),
        (
          name: 'light-portrait-1.5x',
          size: const Size(360, 800),
          scale: 1.5,
          snapshot: buildSampleSnapshot(
            themeId: 'mascot-light',
            isDark: false,
            reduceMotion: true,
          ),
        ),
        (
          name: 'high-contrast-2.0x',
          size: const Size(320, 640),
          scale: 2.0,
          snapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            highContrast: true,
            reduceMotion: true,
          ),
        ),
        (
          name: 'amoled-portrait-1.5x',
          size: const Size(390, 844),
          scale: 1.5,
          snapshot: buildSampleSnapshot(
            themeId: 'constructivist-workstation',
            isDark: true,
            pureBlack: true,
            reduceMotion: true,
          ),
        ),
      ];

      for (final c in configs) {
        await tester.binding.setSurfaceSize(c.size);
        tester.platformDispatcher.textScaleFactorTestValue = c.scale;

        // Wizard screen + reduced-motion verification.
        await tester.pumpWidget(const SizedBox.shrink());
        await _openWizard(
          tester,
          _CatalogFixtureBridge(_allShippedIds, initialSnapshot: c.snapshot),
        );
        final rotations = tester.widgetList<AnimatedRotation>(
          find.byType(AnimatedRotation),
        );
        expect(rotations, isNotEmpty, reason: c.name);
        for (final r in rotations) {
          expect(r.duration, Duration.zero, reason: c.name);
        }
        expect(find.byType(AnimatedSize), findsNothing, reason: c.name);
        expect(tester.takeException(), isNull, reason: 'wizard ${c.name}');

        // Instance detail screen.
        await tester.pumpWidget(const SizedBox.shrink());
        await _openDetail(
          tester,
          _DetailFixtureBridge(
            engineId: 'user_mode_kernel',
            rootVolumeFormat: '稀疏原始盘（显式声明）',
            diskPhysicalBytes: 5797680 * 512,
            diskCapacityBytes: 6 * _gib,
            canResetState: true,
            initialSnapshot: c.snapshot,
          ),
        );
        expect(tester.takeException(), isNull, reason: 'detail ${c.name}');
      }
    },
  );
}
