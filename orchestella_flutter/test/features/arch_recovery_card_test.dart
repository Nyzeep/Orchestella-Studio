import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/instances/arch_recovery_card.dart';

import '../helpers/test_font_loader.dart';

const _instId = '393afc86-6632-446d-b54b-31937c5b39b3';
const _opId = '11111111' '11111111' '11111111' '11111111';

Widget _wrap(Widget child) => MaterialApp(
  home: OpticalTheme(
    data: OpticalThemeData.darkDefault(),
    reduceMotion: true,
    child: Scaffold(
      body: SingleChildScrollView(
        padding: const EdgeInsets.all(16),
        child: child,
      ),
    ),
  ),
);

Map<String, Object?> _baseSnapshot({
  required String category,
  String stage = 'FAILED',
  bool dbLock = false,
  int verified = 0,
  int planned = 100,
  int plannedCached = 12,
  int partials = 3,
  int? freeKib = 9500000,
  int? reqKib = 698572,
  String remainingWork = 'resume download safely',
  String? refusalReason,
  String nextStep = '可先清理残片或继续下载升级',
  List<String> actions = const ['cleanup', 'resume'],
  bool? lastActionSucceeded,
  String? lastActionSummary,
  String sessionGeneration = 'gen-1',
  String? operationId = _opId,
  String phaseClass = 'download',
  String recoveryAction = 'RETRY_DOWNLOAD',
  bool installStarted = false,
  bool installEverStarted = false,
  int? cacheDirKib = 524288,
  String? refreshedAtUtc = '2026-12-26T06:00:00Z',
  bool inFlight = false,
  String? activeAction,
  bool staleSnapshot = false,
  bool cancellable = true,
}) => {
  'instanceId': _instId,
  'inspectionId': 'read-1',
  'sessionGeneration': sessionGeneration,
  'qaOnly': true,
  'category': category,
  'stateValid': true,
  'operationId': operationId,
  'stage': stage,
  'phaseClass': phaseClass,
  'installStarted': installStarted,
  'installEverStarted': installEverStarted,
  'dbLockPresent': dbLock,
  'verifiedPackages': verified,
  'plannedPackages': planned,
  'plannedCachedPackages': plannedCached,
  'partialFiles': partials,
  'freeSpaceKib': freeKib,
  'requiredSpaceKib': reqKib,
  'cacheDirKib': cacheDirKib,
  'recoveryAction': recoveryAction,
  'remainingWork': remainingWork,
  'refusalReason': refusalReason,
  'nextStep': nextStep,
  'allowedActions': actions,
  'lastActionSucceeded': lastActionSucceeded,
  'lastActionSummary': lastActionSummary,
  'refreshedAtUtc': refreshedAtUtc,
  'inFlight': inFlight,
  'activeAction': activeAction,
  'staleSnapshot': staleSnapshot,
  'cancellable': cancellable,
};

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets('an external active lock polls read-only and exposes lost ownership', (tester) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    var active = true;
    messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
      expect(call.method, 'inspect');
      return _baseSnapshot(
        category: active ? 'RUNNING' : 'INSTALL_STATE_UNKNOWN',
        stage: 'SYNC',
        inFlight: active,
        activeAction: active ? 'resume' : null,
        dbLock: true,
        actions: const [],
        refusalReason: active ? null : '升级进程已失联，数据库锁仍在。禁止重试或删除 db.lck。',
        nextStep: '等待并重新检查',
      );
    });
    addTearDown(() => messenger.setMockMethodCallHandler(archRecoveryChannel, null));
    await tester.pumpWidget(_wrap(const ArchRecoveryCard(
      instanceId: _instId, instanceName: 'Arch', isRunning: true,
    )));
    await tester.pumpAndSettle();
    expect(find.text('正在同步仓库'), findsOneWidget);
    expect(find.textContaining('安装状态不明'), findsNothing);
    active = false;
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(find.textContaining('失联'), findsOneWidget);
    expect(find.byKey(const ValueKey('arch_recovery_resume_btn')), findsNothing);
    expect(find.byKey(const ValueKey('arch_recovery_cleanup_btn')), findsNothing);
  });

  testWidgets('installation supersedes stale download and folds diagnostics', (tester) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(archRecoveryChannel, (_) async => _baseSnapshot(
      category: 'DOWNLOAD_RESUMABLE',
      stage: 'INSTALL_UPGRADE',
      verified: 100,
      plannedCached: 1,
      partials: 5,
      installStarted: true,
      activeAction: 'resume',
      inFlight: true,
      staleSnapshot: true,
    ));
    addTearDown(() => messenger.setMockMethodCallHandler(archRecoveryChannel, null));
    await tester.pumpWidget(_wrap(const ArchRecoveryCard(
      instanceId: _instId, instanceName: 'Arch', isRunning: true,
    )));
    await tester.pumpAndSettle();
    expect(find.textContaining('下载可继续'), findsNothing);
    expect(find.text('正在安装 · 不可取消'), findsOneWidget);
    expect(find.textContaining('已验签 100 / 计划 100 包'), findsOneWidget);
    expect(find.textContaining('强杀'), findsOneWidget);
    expect(find.textContaining('缓存'), findsNothing);
    expect(find.textContaining('上次确认'), findsNothing);
    expect(find.text('继续下载与升级'), findsNothing);
    await tester.tap(find.text('展开详情'));
    await tester.pumpAndSettle();
    expect(find.textContaining('残片 5'), findsOneWidget);
    expect(find.textContaining('INSTALL_UPGRADE'), findsOneWidget);
    expect(find.textContaining('上次刷新'), findsOneWidget);
  });

  testWidgets('native progress after re-entry polls through completion across viewports', (tester) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    var done = false;
    messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
      expect(call.method, 'inspect');
      return _baseSnapshot(
        category: done ? 'COMPLETED' : 'DOWNLOAD_RESUMABLE',
        stage: done ? 'FINALIZED' : 'INSTALL_UPGRADE',
        verified: 100,
        installEverStarted: true,
        staleSnapshot: !done,
        inFlight: !done,
        activeAction: done ? null : 'resume',
        actions: const [],
      );
    });
    addTearDown(() => messenger.setMockMethodCallHandler(archRecoveryChannel, null));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    for (final width in [320, 360, 412, 680, 820]) {
      await tester.binding.setSurfaceSize(Size(width.toDouble(), width == 680 ? 320 : 900));
      for (final scale in [1.0, 1.3, 2.0]) {
        tester.platformDispatcher.textScaleFactorTestValue = scale;
        await tester.pumpWidget(_wrap(const ArchRecoveryCard(
          instanceId: _instId, instanceName: 'Arch', isRunning: true,
        )));
        await tester.pumpAndSettle();
        expect(find.text('正在安装 · 不可取消'), findsOneWidget);
        expect(find.textContaining('可安全中止'), findsNothing);
        expect(tester.getSize(find.byKey(const ValueKey('arch_recovery_details_btn'))).height,
            greaterThanOrEqualTo(48));
        expect(tester.takeException(), isNull);
      }
    }
    done = true;
    await tester.pump(const Duration(seconds: 2));
    await tester.pumpAndSettle();
    expect(find.text('升级已完成'), findsOneWidget);
  });

  testWidgets('stale snapshots cannot authorize a new action', (tester) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(archRecoveryChannel, (_) async => _baseSnapshot(
      category: 'DOWNLOAD_RESUMABLE', staleSnapshot: true,
    ));
    addTearDown(() => messenger.setMockMethodCallHandler(archRecoveryChannel, null));
    await tester.pumpWidget(_wrap(const ArchRecoveryCard(
      instanceId: _instId, instanceName: 'Arch', isRunning: true,
    )));
    await tester.pumpAndSettle();
    expect(find.text('继续下载与升级'), findsNothing);
    expect(find.text('仅清理残片'), findsNothing);
  });

  testWidgets('background retires the confirmation and requires the refreshed receipt', (tester) async {
    final calls = <MethodCall>[];
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
      calls.add(call);
      return _baseSnapshot(category: 'DOWNLOAD_RESUMABLE')
        ..['inspectionId'] = 'read-${calls.length}';
    });
    addTearDown(() => messenger.setMockMethodCallHandler(archRecoveryChannel, null));
    await tester.pumpWidget(_wrap(const ArchRecoveryCard(
      instanceId: _instId, instanceName: 'Arch', isRunning: true,
    )));
    await tester.pumpAndSettle();
    await tester.tap(find.text('继续下载与升级'));
    await tester.pumpAndSettle();
    expect(find.text('确认继续'), findsOneWidget);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    expect(find.text('确认继续'), findsNothing);
    expect(find.textContaining('原确认已过期'), findsOneWidget);
    expect(calls.map((c) => c.method), ['inspect', 'inspect']);
    await tester.tap(find.text('继续下载与升级'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('确认继续'));
    await tester.pumpAndSettle();
    expect(calls.last.method, 'resume');
    expect(calls.last.arguments['inspectionId'], 'read-2');
  });

  testWidgets('hides cleanly when channel is absent on non-QA builds', (
    tester,
  ) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    final pending = Completer<void>();
    messenger.setMockMethodCallHandler(archRecoveryChannel, (_) async {
      await pending.future;
      throw MissingPluginException('Arch QA channel unavailable');
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(archRecoveryChannel, null),
    );
    await tester.pumpWidget(
      _wrap(
        const ArchRecoveryCard(
          instanceId: _instId,
          instanceName: 'Arch Linux rolling',
          isRunning: true,
        ),
      ),
    );
    expect(find.byKey(const ValueKey('arch_recovery_card')), findsNothing);
    await tester.pump(const Duration(seconds: 1));
    expect(find.textContaining('QA 专用'), findsNothing);
    pending.complete();
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('arch_recovery_card')), findsNothing);
  });

  testWidgets(
    'renders all five categories with verified progress, space, refusal and next step',
    (tester) async {
      final messenger = tester.binding.defaultBinaryMessenger;
      addTearDown(
        () => messenger.setMockMethodCallHandler(archRecoveryChannel, null),
      );
      final cases = [
        (
          'DOWNLOAD_RESUMABLE',
          '下载可继续（同事务安全续跑）',
          null,
          ['cleanup', 'resume'],
        ),
        (
          'INSTALL_STATE_UNKNOWN',
          '安装状态不明（已阻止自动重试）',
          '检测到 db.lck，禁止自动重试',
          <String>[],
        ),
        (
          'BACKUP_RESTORABLE',
          '整盘冷备已核验，可停机恢复',
          '已进入安装阶段，禁止重跑 pacman -Su',
          <String>[],
        ),
        (
          'METADATA_ONLY',
          '仅有配置与元数据记录，整盘冷备未核实',
          '需要整盘冷备',
          ['verify_backup'],
        ),
        ('COMPLETED', '升级已完成', null, <String>[]),
        (
          'UNSUPPORTED',
          '当前不支持受控恢复',
          '未装载 QA 升级恢复脚本',
          <String>[],
        ),
      ];
      for (final item in cases) {
        messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
          expect(call.method, 'inspect');
          return _baseSnapshot(
            category: item.$1,
            stage: item.$1 == 'COMPLETED' ? 'FINALIZED' : 'FAILED',
            refusalReason: item.$3,
            actions: item.$4,
          );
        });
        await tester.pumpWidget(
          _wrap(
            ArchRecoveryCard(
              key: ValueKey('case_${item.$1}'),
              instanceId: _instId,
              instanceName: 'Arch Linux rolling',
              isRunning: true,
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(find.text(item.$2), findsOneWidget);
        expect(
          find.byKey(const ValueKey('arch_recovery_verify_backup_btn')),
          item.$4.contains('verify_backup') ? findsOneWidget : findsNothing,
        );
        expect(find.byKey(const ValueKey('arch_recovery_qa_badge')), findsOneWidget);
        expect(find.textContaining('已验签 0 / 计划 100 包'), findsOneWidget);
        expect(find.textContaining('可用空间：'), findsNothing);
        expect(find.byKey(const ValueKey('arch_recovery_next_step')),
            item.$1 == 'COMPLETED' ? findsNothing : findsOneWidget);
        if (item.$3 != null) {
          expect(
            find.byKey(const ValueKey('arch_recovery_refusal_banner')),
            findsOneWidget,
          );
        }
        expect(
          find.byKey(const ValueKey('arch_recovery_resume_btn')),
          item.$4.contains('resume') ? findsOneWidget : findsNothing,
        );
      }
    },
  );

  testWidgets(
    'requires confirmation before mutating, cancels cleanly, and blocks double-tap/resume duplication',
    (tester) async {
      final calls = <MethodCall>[];
      final resumeGate = Completer<Map<String, Object?>>();
      final messenger = tester.binding.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
        calls.add(call);
        if (call.method == 'inspect') {
          return _baseSnapshot(category: 'DOWNLOAD_RESUMABLE');
        }
        if (call.method == 'resume') {
          return resumeGate.future;
        }
        return _baseSnapshot(category: 'DOWNLOAD_RESUMABLE');
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(archRecoveryChannel, null),
      );

      await tester.pumpWidget(
        _wrap(
          const ArchRecoveryCard(
            instanceId: _instId,
            instanceName: 'Arch Linux rolling',
            isRunning: true,
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(calls.map((c) => c.method), ['inspect']);

      // 1. Tap resume -> cancel dialog -> zero mutation sent (reversible before commit).
      await tester.tap(find.byKey(const ValueKey('arch_recovery_resume_btn')));
      await tester.pumpAndSettle();
      expect(find.text('按同一事务继续下载与升级'), findsOneWidget);
      await tester.tap(find.text('取消'));
      await tester.pumpAndSettle();
      expect(calls.map((c) => c.method), ['inspect']);

      // 2. Confirm resume -> in-flight guard blocks extra taps & lifecycle resume.
      await tester.tap(find.byKey(const ValueKey('arch_recovery_resume_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('确认继续'));
      await tester.pump();
      expect(calls.map((c) => c.method), ['inspect', 'resume']);
      expect(calls.last.arguments['expectedOperationId'], _opId);
      expect(calls.last.arguments['inspectionId'], 'read-1');

      // Simulate app resume and repeated taps while in-flight: must NOT duplicate.
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(find.byKey(const ValueKey('arch_recovery_resume_btn')), findsNothing);
      await tester.pump();
      expect(calls.map((c) => c.method), ['inspect', 'resume']);

      // Complete resume -> displays real reuse summary and completed state.
      resumeGate.complete(
        _baseSnapshot(
          category: 'COMPLETED',
          stage: 'FINALIZED',
          verified: 100,
          plannedCached: 100,
          partials: 0,
          actions: const ['verify_backup'],
          lastActionSucceeded: true,
          lastActionSummary: '同事务续跑完成：复用完整包 12 个、新下载 88 个、验签 100 个，已进入终态。',
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('升级已完成'), findsOneWidget);
      expect(find.textContaining('复用完整包 12 个'), findsOneWidget);
      expect(find.byKey(const ValueKey('arch_recovery_resume_btn')), findsNothing);
    },
  );

  testWidgets('re-entry or rotation while action is in-flight does not duplicate submission', (
    tester,
  ) async {
    final calls = <MethodCall>[];
    final resumeGate = Completer<Map<String, Object?>>();
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
      calls.add(call);
      if (call.method == 'inspect') {
        return _baseSnapshot(category: 'DOWNLOAD_RESUMABLE');
      }
      if (call.method == 'resume') {
        return resumeGate.future;
      }
      return _baseSnapshot(category: 'DOWNLOAD_RESUMABLE');
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(archRecoveryChannel, null),
    );

    await tester.pumpWidget(
      _wrap(
        const ArchRecoveryCard(
          key: ValueKey('mount_1'),
          instanceId: _instId,
          instanceName: 'Arch Linux rolling',
          isRunning: true,
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const ValueKey('arch_recovery_resume_btn')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('确认继续'));
    await tester.pump();
    expect(calls.map((c) => c.method), ['inspect', 'resume']);

    // Simulate leaving and re-entering (or widget rebuild under a new key on rotation).
    await tester.pumpWidget(
      _wrap(
        const ArchRecoveryCard(
          key: ValueKey('mount_2'),
          instanceId: _instId,
          instanceName: 'Arch Linux rolling',
          isRunning: true,
        ),
      ),
    );
    await tester.pump();
    expect(calls.map((c) => c.method), ['inspect', 'resume']);
    expect(find.byKey(const ValueKey('arch_recovery_busy_text')), findsOneWidget);

    resumeGate.complete(_baseSnapshot(category: 'COMPLETED', stage: 'FINALIZED', actions: const []));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('arch_recovery_busy_text')), findsNothing);
    expect(find.text('升级已完成'), findsOneWidget);
    expect(calls.where((call) => call.method == 'resume'), hasLength(1));
  });

  testWidgets(
    'localizes raw English remainingWork, marks stale counts during resume, avoids fake percentages, and separates cancel vs non-cancellable install',
    (tester) async {
      final resumeGate = Completer<Map<String, Object?>>();
      final messenger = tester.binding.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
        if (call.method == 'inspect') {
          return _baseSnapshot(
            category: 'DOWNLOAD_RESUMABLE',
            stage: 'DOWNLOAD',
            verified: 0,
            planned: 100,
            plannedCached: 1,
            partials: 5,
            remainingWork:
                'abrupt pre-install exit verified unmodified; clean owned partials and resume download safely',
            refreshedAtUtc: '2026-12-26T06:00:00Z',
          );
        }
        return resumeGate.future;
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(archRecoveryChannel, null),
      );

      await tester.pumpWidget(
        _wrap(
          const ArchRecoveryCard(
            key: ValueKey('honesty_1'),
            instanceId: _instId,
            instanceName: 'Arch Linux rolling',
            isRunning: true,
          ),
        ),
      );
      await tester.pumpAndSettle();

      // Raw English remainingWork must never leak into the UI.
      await tester.tap(find.text('展开详情'));
      await tester.pumpAndSettle();
      expect(find.textContaining('abrupt pre-install exit'), findsNothing);
      expect(find.textContaining('clean owned partials'), findsNothing);
      expect(find.byKey(const ValueKey('arch_recovery_remaining_work')), findsOneWidget);
      expect(find.textContaining('已验签 0 / 计划 100 包'), findsOneWidget);
      expect(find.textContaining('缓存占用'), findsOneWidget);
      expect(find.byKey(const ValueKey('arch_recovery_last_refresh')), findsOneWidget);
      expect(find.textContaining('可用空间：'), findsOneWidget);
      expect(find.textContaining('%'), findsNothing);

      // Confirm dialog separates abortable download vs non-cancellable install.
      await tester.tap(find.byKey(const ValueKey('arch_recovery_resume_btn')));
      await tester.pumpAndSettle();
      expect(find.textContaining('可安全中止阶段'), findsOneWidget);
      expect(find.textContaining('不可取消阶段'), findsOneWidget);
      await tester.tap(find.text('确认继续'));
      await tester.pump();

      // During in-flight resume, prior numbers are explicitly marked 上次确认.
      await tester.pumpAndSettle();
      expect(find.textContaining('上次确认：'), findsOneWidget);
      expect(find.textContaining('下载可继续'), findsNothing);
      expect(find.textContaining('%'), findsNothing);

      resumeGate.complete(
        _baseSnapshot(
          category: 'COMPLETED',
          stage: 'FINALIZED',
          verified: 100,
          planned: 100,
          plannedCached: 100,
          partials: 0,
          actions: const [],
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('升级已完成'), findsOneWidget);
    },
  );

  testWidgets(
    'reads progressing stages during a pending resume and rejects foreign receipts',
    (tester) async {
      final gate = Completer<Map<String, Object?>>();
      final messenger = tester.binding.defaultBinaryMessenger;
      var reads = 0;
      var starts = 0;
      messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
        if (call.method == 'resume') {
          starts++;
          return gate.future;
        }
        if (++reads == 1) return _baseSnapshot(category: 'DOWNLOAD_RESUMABLE');
        expect(call.arguments['expectedOperationId'], _opId);
        expect(call.arguments['sessionGeneration'], 'gen-1');
        return _baseSnapshot(
          category: 'DOWNLOAD_RESUMABLE',
          stage: reads == 2 ? 'DOWNLOAD' : reads == 3 ? 'VERIFY' : 'INSTALL_UPGRADE',
          verified: reads == 2 ? 0 : 100,
          sessionGeneration: reads == 4 ? 'gen-2' : 'gen-1',
          operationId: reads == 5 ? 'other' : _opId,
          installStarted: reads >= 4,
          inFlight: true,
          activeAction: 'resume',
          actions: const [],
        );
      });
      addTearDown(() => messenger.setMockMethodCallHandler(archRecoveryChannel, null));
      await tester.pumpWidget(_wrap(const ArchRecoveryCard(
        instanceId: _instId, instanceName: 'Arch', isRunning: true,
      )));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('arch_recovery_resume_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('确认继续'));
      await tester.pumpAndSettle();
      for (final stage in ['正在下载', '正在验签', '正在验签', '正在验签', '正在安装 · 不可取消']) {
        await tester.pump(const Duration(seconds: 2));
        await tester.pump();
        expect(find.text(stage), findsOneWidget);
        expect(find.textContaining('可安全中止'), findsNothing);
      }
      expect(find.textContaining('下载可继续'), findsNothing);
      expect(starts, 1);
      gate.complete(_baseSnapshot(category: 'COMPLETED', stage: 'FINALIZED', actions: const []));
      await tester.pumpAndSettle();
      await tester.pump(const Duration(seconds: 3));
      expect(reads, 6);
    },
  );

  testWidgets(
    'interrupted install requires backup and rejects stale sessionGeneration or operationId replies',
    (tester) async {
      final resumeGate = Completer<Map<String, Object?>>();
      final messenger = tester.binding.defaultBinaryMessenger;
      var inspectCount = 0;
      messenger.setMockMethodCallHandler(archRecoveryChannel, (call) async {
        if (call.method == 'inspect') {
          inspectCount++;
          if (inspectCount == 1) {
            return _baseSnapshot(
              category: 'METADATA_ONLY',
              stage: 'INSTALL_UPGRADE',
              phaseClass: 'transaction',
              installStarted: true,
              installEverStarted: true,
              cancellable: false,
              planned: 0,
              remainingWork: 'completely unknown custom english text',
              recoveryAction: 'RESTORE_BACKUP',
              actions: const ['verify_backup'],
            );
          }
          return _baseSnapshot(
            category: 'DOWNLOAD_RESUMABLE',
            sessionGeneration: 'gen-2',
            operationId: _opId,
          );
        }
        return resumeGate.future;
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(archRecoveryChannel, null),
      );

      await tester.pumpWidget(
        _wrap(
          const ArchRecoveryCard(
            key: ValueKey('non_cancel_1'),
            instanceId: _instId,
            instanceName: 'Arch Linux rolling',
            isRunning: true,
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.textContaining('整盘冷备未核实'), findsOneWidget);
      expect(find.textContaining('custom english'), findsNothing);
      expect(find.text('继续下载与升级'), findsNothing);
      expect(find.textContaining('%'), findsNothing);

      // Re-mount with a new inspection returning gen-2, then simulate a mismatched opId response.
      await tester.pumpWidget(
        _wrap(
          const ArchRecoveryCard(
            key: ValueKey('gen_2_mount'),
            instanceId: _instId,
            instanceName: 'Arch Linux rolling',
            isRunning: true,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('arch_recovery_resume_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('确认继续'));
      await tester.pump();
      resumeGate.complete(
        _baseSnapshot(
          category: 'COMPLETED',
          stage: 'FINALIZED',
          sessionGeneration: 'gen-2',
          operationId: '22222222' '22222222' '22222222' '22222222',
          actions: const [],
        ),
      );
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('arch_recovery_error_banner')), findsOneWidget);
      expect(find.textContaining('拒绝套用旧数据'), findsOneWidget);
    },
  );
}
