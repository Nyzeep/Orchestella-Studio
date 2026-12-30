import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/data/services/workspace_bridge_service.dart';

import '../helpers/fake_workspace_bridge.dart';

class _FailingHost extends OrchestellaHostApi {
  @override
  Future<CommandResult> importInstanceArchive() async {
    throw PlatformException(
      code: 'IMPORT_CANCELLED',
      message: 'private.zip',
      details: 'content://example/1',
    );
  }
}

class _PowerBridge extends FakeWorkspaceBridgeService {
  _PowerBridge({InstanceStatus status = InstanceStatus.running})
    : super(
        initialSnapshot: buildSampleSnapshot(
          version: 10,
          primaryStatus: status,
        ),
      );

  final reply = Completer<CommandResult>();
  Completer<WorkspaceSnapshot>? delayed;
  late CommandRequest request;

  @override
  Future<WorkspaceSnapshot> refreshWorkspace() =>
      delayed?.future ?? super.refreshWorkspace();

  @override
  Future<CommandResult> startInstance(CommandRequest request) {
    this.request = request;
    return reply.future;
  }

  @override
  Future<CommandResult> stopInstance(CommandRequest request) {
    this.request = request;
    return reply.future;
  }

  CommandResult receipt(CommandStatus status) => CommandResult(
    requestId: request.requestId,
    status: status,
    resultingVersion: 11,
    retryable: true,
    errorCode: status == CommandStatus.failed ? 'STOP_FAILED' : null,
    message: status == CommandStatus.failed ? 'STOP_IO' : '已提交',
  );
}

class _RouteFeedbackBridge extends FakeWorkspaceBridgeService {
  _RouteFeedbackBridge()
    : super(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
        ),
      );
  CommandStatus routeStatus = CommandStatus.failed;

  @override
  Future<CommandResult> openLegacyRoute(String routeKey) async => CommandResult(
    requestId: 'route:$routeKey',
    status: routeStatus,
    resultingVersion: 1,
    errorCode: 'ROUTE_ERROR',
    message: 'host message for $routeKey',
    retryable: false,
  );
}

void main() {
  group('WorkspaceRepository Pigeon bridge contract', () {
    const id = 'inst-ubuntu';

    test('disposing before the read completes drops the late reply', () async {
      final bridge = _PowerBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();
      final pending = bridge.delayed = Completer<WorkspaceSnapshot>();
      final request = repo.refresh();
      repo.dispose();
      pending.completeError(TimeoutException('page closed'));
      await request;
      expect(repo.bridgeDisconnected, isFalse);
    });

    test('late refresh errors never override a newer host snapshot', () async {
      final bridge = _PowerBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      final delayed = bridge.delayed = Completer<WorkspaceSnapshot>();
      final read = repo.refresh();
      bridge.pushHostSnapshot(buildSampleSnapshot(version: 11));
      delayed.completeError(TimeoutException('old read'));
      await read;
      expect(repo.snapshot!.version, 11);
      expect(repo.bridgeDisconnected, isFalse);
      expect(repo.connectionError, isNull);
      expect(repo.loading, isFalse);
    });

    test('older errors cannot finish a newer read or hide its error', () async {
      final bridge = _PowerBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      final first = bridge.delayed = Completer<WorkspaceSnapshot>();
      final earlier = repo.refresh();
      final second = bridge.delayed = Completer<WorkspaceSnapshot>();
      final latest = repo.refresh();
      first.completeError(TimeoutException('old request'));
      await earlier;
      expect(repo.bridgeDisconnected, isFalse);
      expect(repo.loading, isTrue);
      bridge.pushHostSnapshot(buildSampleSnapshot(version: 9));
      expect(repo.snapshot!.version, 10);
      second.completeError(TimeoutException('current request'));
      await latest;
      expect(repo.bridgeDisconnected, isTrue);
      expect(repo.connectionError, isNotNull);
      expect(repo.loading, isFalse);
    });

    test('a superseded read cannot resurrect an old host session', () async {
      final bridge = _PowerBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      final pending = bridge.delayed = Completer<WorkspaceSnapshot>();
      final oldRead = repo.refresh();
      bridge.delayed = null;
      bridge.failNextSnapshot = true;
      await repo.refresh();
      expect(repo.bridgeDisconnected, isTrue);
      bridge.pushHostSnapshot(buildSampleSnapshot(version: 1));
      await repo.refresh();
      expect(repo.snapshot!.version, 1);
      pending.complete(buildSampleSnapshot(version: 11));
      await oldRead;
      expect(repo.snapshot!.version, 1);
    });

    for (final start in [true, false]) {
      test(
        'same-version completion waits for fresh state, start = $start',
        () async {
          final bridge = _PowerBridge(
            status: start ? InstanceStatus.stopped : InstanceStatus.running,
          );
          final repo = WorkspaceRepository(bridge: bridge);
          addTearDown(repo.dispose);
          await repo.initialize();
          final held = bridge.delayed = Completer<WorkspaceSnapshot>();
          final operation = start
              ? repo.startInstance(id)
              : repo.stopInstance(id);
          bridge.reply.complete(
            bridge.receipt(CommandStatus.completed)..resultingVersion = 10,
          );
          await Future<void>.delayed(Duration.zero);
          expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.pending);
          held.complete(
            buildSampleSnapshot(
              version: 11,
              primaryStatus: start
                  ? InstanceStatus.running
                  : InstanceStatus.stopped,
            ),
          );
          await operation;
          expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.success);
        },
      );
    }

    test('a completed restart needs its own event and a snapshot at the event floor', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(version: 8),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      final result = await repo.restartInstance(id);
      CommandResult completion(String request, int version) => CommandResult(
        requestId: request,
        resultingVersion: version,
        status: CommandStatus.completed,
        retryable: false,
      );
      bridge.pushCommandEvent(completion('stale', 9));
      bridge.pushHostSnapshot(buildSampleSnapshot(version: 9));
      expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.pending);
      bridge.pushCommandEvent(completion(result.requestId, 11));
      bridge.pushHostSnapshot(buildSampleSnapshot(version: 10));
      expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.pending);
      bridge.pushHostSnapshot(buildSampleSnapshot(version: 11));
      expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.success);
    });

    test('opening a terminal cannot replace an accepted stop or swallow a later failure', () async {
      final bridge = _PowerBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      final stop = repo.stopInstance(id);
      bridge.reply.complete(bridge.receipt(CommandStatus.accepted));
      await stop;
      await repo.openTerminal(id);
      bridge.pushCommandEvent(bridge.receipt(CommandStatus.failed));
      expect(repo.feedbackFor(id)?.message, 'STOP_IO');
      await repo.openTerminal(id);
      expect(repo.feedbackFor(id)?.message, 'STOP_IO');
    });

    test(
      'a transient read failure preserves a real error, a reset retires it',
      () async {
        final bridge = _PowerBridge();
        final repo = WorkspaceRepository(bridge: bridge);
        addTearDown(repo.dispose);
        await repo.initialize();
        final stop = repo.stopInstance(id);
        bridge.reply.complete(bridge.receipt(CommandStatus.accepted));
        await stop;
        bridge.pushCommandEvent(bridge.receipt(CommandStatus.failed));
        final failure = repo.feedbackFor(id);
        expect(failure?.message, 'STOP_IO');
        bridge.failNextSnapshot = true;
        await repo.refresh();
        expect(repo.bridgeDisconnected, isTrue);
        await repo.refresh();
        expect(repo.bridgeDisconnected, isFalse);
        expect(repo.feedbackFor(id), same(failure));
        bridge.failNextSnapshot = true;
        await repo.refresh();
        bridge.pushHostSnapshot(buildSampleSnapshot(version: 1));
        expect(repo.snapshot!.version, 10);
        await repo.refresh();
        expect(repo.snapshot!.version, 1);
        bridge.pushCommandEvent(bridge.receipt(CommandStatus.failed));
        expect(repo.feedbackFor(id), isNull);
      },
    );

    for (final early in [true, false]) {
      test(
        'confirmed shutdown beats STOP_FAILED, early snapshot = $early',
        () async {
          final bridge = _PowerBridge();
          final repo = WorkspaceRepository(bridge: bridge);
          addTearDown(repo.dispose);
          await repo.initialize();
          final stop = repo.stopInstance(id);
          void shutdown() => bridge.pushHostSnapshot(
            buildSampleSnapshot(
              version: 12,
              primaryStatus: InstanceStatus.stopped,
            ),
          );
          if (early) {
            shutdown();
            bridge.failNextSnapshot = true;
            bridge.pushCommandEvent(bridge.receipt(CommandStatus.failed));
          }
          bridge.reply.complete(bridge.receipt(CommandStatus.accepted));
          await stop;
          if (!early) shutdown();
          final success = repo.feedbackFor(id);
          expect(success?.phase, CommandFeedbackPhase.success);
          bridge.pushCommandEvent(bridge.receipt(CommandStatus.failed));
          expect(repo.feedbackFor(id), same(success));
          bridge.pushHostSnapshot(buildSampleSnapshot(version: 13));
          expect(repo.feedbackFor(id), isNull);
          bridge.pushCommandEvent(bridge.receipt(CommandStatus.failed));
          expect(repo.feedbackFor(id), isNull);
        },
      );
    }

    test('wrong request IDs and replies below the acceptance version cannot settle', () async {
      final bridge = _PowerBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      final stop = repo.stopInstance(id);
      bridge.reply.complete(
        bridge.receipt(CommandStatus.accepted)..resultingVersion = 14,
      );
      await stop;
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 13, primaryStatus: InstanceStatus.stopped),
      );
      expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.pending);
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 14, primaryStatus: InstanceStatus.stopped),
      );
      expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.success);
      bridge.startCompleter = Completer<CommandResult>()
        ..complete(bridge.receipt(CommandStatus.completed));
      expect((await repo.startInstance(id)).errorCode, 'RECEIPT_MISMATCH');
      expect(repo.feedbackFor(id)?.phase, CommandFeedbackPhase.failure);
    });

    test('unclaimed stop failures are discarded without publishing', () async {
      final bridge = FakeWorkspaceBridgeService();
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();
      for (var i = 0; i < 65; i++) {
        bridge.pushCommandEvent(
          CommandResult(
            requestId: 'stop-$i',
            status: CommandStatus.failed,
            resultingVersion: 1,
            errorCode: 'STOP_FAILED',
            message: '停止未确认 $i',
            retryable: false,
          ),
        );
      }
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.idle);
      expect(repo.feedbackRevision, 0);
      repo.dispose();
      expect(repo.feedbackFor('inst-ubuntu'), isNull);
    });

    test('transport exceptions never masquerade as archive receipts', () async {
      final bridge = PigeonWorkspaceBridgeService(hostApi: _FailingHost());
      final result = await bridge.importInstanceArchive();
      expect(result.errorCode, 'BRIDGE_DISCONNECTED');
      expect(result.message, isNot(contains('private.zip')));
      expect(result.message, isNot(contains('content://')));
      expect(
        workspaceFailureMessage('读取失败', TimeoutException('private.zip')),
        contains('BRIDGE_TIMEOUT'),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      final reply = await repo.importInstanceArchive();
      expect(reply.errorCode, 'ARCHIVE_UNKNOWN');
      expect(reply.retryable, isFalse);
    });

    test('detail route preserves pending workstation feedback; other route errors still publish', () async {
      final bridge = _RouteFeedbackBridge();
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();
      await repo.startInstance('inst-ubuntu');
      final pending = repo.commandFeedback;
      expect(pending.phase, CommandFeedbackPhase.pending);
      for (final status in [
        CommandStatus.failed,
        CommandStatus.rejected,
        CommandStatus.completed,
      ]) {
        bridge.routeStatus = status;
        final result = await repo.openLegacyRoute(
          'instance_detail:inst-debian',
        );
        expect(result.status, status);
        expect(repo.commandFeedback, same(pending));
      }
      bridge.routeStatus = CommandStatus.failed;
      await repo.openLegacyRoute('config');
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.failure);
      expect(repo.commandFeedback.message, 'host message for config');
    });

    test('drops stale snapshots with lower monotonic version', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(version: 10),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();
      expect(repo.snapshot?.version, 10);

      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 8, activeInstanceId: 'inst-debian'),
      );
      expect(repo.snapshot?.version, 10);
      expect(repo.snapshot?.activeInstanceId, 'inst-ubuntu');

      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 11, activeInstanceId: 'inst-debian'),
      );
      expect(repo.snapshot?.version, 11);
      expect(repo.snapshot?.activeInstanceId, 'inst-debian');
      repo.dispose();
    });

    test(
      'start request accepted never optimistically marks instance as running',
      () async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
          ),
        );
        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        final result = await repo.startInstance('inst-ubuntu');
        expect(result.status, CommandStatus.accepted);
        expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
        // Host moved to preparing, NOT running!
        expect(repo.snapshot!.instances.first.status, InstanceStatus.preparing);
        repo.dispose();
      },
    );

    test(
      'rapid double taps are deduplicated while command is in flight',
      () async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
          ),
        );
        final completer = Completer<CommandResult>();
        bridge.startCompleter = completer;

        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        final firstFuture = repo.startInstance('inst-ubuntu');
        final secondResult = await repo.startInstance('inst-ubuntu');

        expect(secondResult.status, CommandStatus.deduplicated);
        expect(secondResult.errorCode, 'COMMAND_IN_FLIGHT');
        expect(bridge.startInstanceCalls.length, 1);

        completer.complete(
          CommandResult(
            requestId: 'req-1-start-inst-ubuntu',
            status: CommandStatus.accepted,
            resultingVersion: 2,
            retryable: false,
          ),
        );
        final firstResult = await firstFuture;
        expect(firstResult.status, CommandStatus.accepted);
        repo.dispose();
      },
    );

    test(
      'handles bridge disconnect honestly and recovers on refresh',
      () async {
        final bridge = FakeWorkspaceBridgeService()..failNextSnapshot = true;
        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        expect(repo.bridgeDisconnected, isTrue);
        expect(repo.connectionError, isNotNull);

        await repo.refresh();
        expect(repo.bridgeDisconnected, isFalse);
        expect(repo.snapshot?.activeInstanceId, 'inst-ubuntu');
        repo.dispose();
      },
    );

    test(
      'theme JSON export/import roundtrip forwards to Android ThemeStore',
      () async {
        final bridge = FakeWorkspaceBridgeService();
        final repo = WorkspaceRepository(bridge: bridge);
        await repo.initialize();

        final exported = await repo.exportThemeJson();
        expect(exported.schemaVersion, 1);
        expect(exported.jsonPayload, contains('schemaVersion'));

        final badImport = await repo.importThemeJson('{"invalid":true}');
        expect(badImport.applied, isFalse);
        expect(badImport.errorCode, 'INVALID_SCHEMA');

        final okImport = await repo.importThemeJson(exported.jsonPayload);
        expect(okImport.applied, isTrue);
        expect(okImport.restoredKeyCount, greaterThan(0));
        repo.dispose();
      },
    );

    test('pending start feedback settles to success on running snapshot and failure on error snapshot', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 5,
          primaryStatus: InstanceStatus.stopped,
        ),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();

      await repo.startInstance('inst-ubuntu');
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);

      // Host confirms instance is now genuinely running -> feedback settles to success
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 7, primaryStatus: InstanceStatus.running),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.success);

      expect(repo.commandFeedback.message, '实例已启动运行');

      // Stale refresh response (lower version 6) must NOT regress version 7
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 6, primaryStatus: InstanceStatus.stopped),
      );
      expect(repo.snapshot?.version, 7);

      // Start -> backend error snapshot -> feedback halts immediately with failure
      final errBridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 1,
          primaryStatus: InstanceStatus.stopped,
        ),
      );
      final errRepo = WorkspaceRepository(bridge: errBridge);
      await errRepo.initialize();
      await errRepo.startInstance('inst-ubuntu');
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.pending);
      errBridge.pushHostSnapshot(
        buildSampleSnapshot(version: 3, primaryStatus: InstanceStatus.error),
      );
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.failure);

      repo.dispose();
      errRepo.dispose();
    });

    test('restart needs a new snapshot and a confirmed running guest', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 10,
          primaryStatus: InstanceStatus.running,
        ),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      addTearDown(repo.dispose);
      await repo.initialize();

      await repo.restartInstance('inst-ubuntu');
      // An immediate refresh can still return the old boot.
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
      bridge.pushHostSnapshot(
        copySnapshot(bridge.currentSnapshot)
          ..pendingCommand = PendingCommandInfo(
            requestId: 'restart',
            instanceId: 'inst-ubuntu',
            action: 'restart',
          ),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
      bridge.pushHostSnapshot(
        copySnapshot(
          bridge.currentSnapshot,
          lastError: BridgeError(
            instanceId: 'inst-ubuntu',
            code: 'RESTART_FAILED',
            message: '停止未确认',
            retryable: true,
          ),
        ),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.failure);
      expect(repo.commandFeedback.message, '停止未确认');

      await repo.restartInstance('inst-ubuntu');
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 13, primaryStatus: InstanceStatus.stopped),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.failure);
      expect(repo.commandFeedback.errorCode, 'RESTART_NOT_RUNNING');
    });

    test('pending restart reconciles to success/failure when host snapshot settles (never stays stuck in pending)', () async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 1,
          primaryStatus: InstanceStatus.disconnected,
        ),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      await repo.initialize();

      final res = await repo.restartInstance('inst-ubuntu');
      expect(res.status, CommandStatus.accepted);
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);

      // RUNNING can be the old boot. Require the matching completion too.
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 2, primaryStatus: InstanceStatus.running),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.pending);
      bridge.pushCommandEvent(
        CommandResult(
          requestId: res.requestId,
          status: CommandStatus.completed,
          resultingVersion: 2,
          retryable: false,
        ),
      );
      expect(repo.commandFeedback.phase, CommandFeedbackPhase.success);

      // Failure case: restart transitions to ERROR -> settles to failure.
      final errBridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          version: 1,
          primaryStatus: InstanceStatus.disconnected,
        ),
      );
      final errRepo = WorkspaceRepository(bridge: errBridge);
      await errRepo.initialize();
      await errRepo.restartInstance('inst-ubuntu');
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.pending);
      errBridge.pushHostSnapshot(
        buildSampleSnapshot(version: 2, primaryStatus: InstanceStatus.error),
      );
      expect(errRepo.commandFeedback.phase, CommandFeedbackPhase.failure);

      repo.dispose();
      errRepo.dispose();
    });
  });
}
