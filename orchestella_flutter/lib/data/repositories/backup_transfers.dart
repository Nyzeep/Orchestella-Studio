import 'package:flutter/foundation.dart';

import '../bridge/orchestella_bridge.g.dart';
import '../services/workspace_bridge_service.dart';

typedef BackupNotice = ({
  Object? owner,
  String? instanceId,
  CommandResult? result,
});

/// The picker receipt and the archive result are independent bridge messages.
/// No snapshot (including one with a new active guest) proves ZIP completion.
class BackupTransfers extends ValueNotifier<BackupNotice?> {
  BackupTransfers(this._bridge) : super(null);

  final WorkspaceBridgeService _bridge;
  String? _receipt;
  int _sequence = 0;
  bool _disposed = false;
  final _early = <String, CommandResult>{};
  bool get busy => value != null && value!.result == null;

  static const _unknown = '尚未确认备份结果，请先核对，勿重复操作。';

  void connectionLost() {
    final id = _receipt;
    if (!busy || id == null) return;
    _finish(
      CommandResult(
        requestId: id,
        status: CommandStatus.failed,
        resultingVersion: 0,
        errorCode: 'ARCHIVE_UNKNOWN',
        message: _unknown,
        retryable: false,
      ),
    );
  }

  Future<CommandResult> start(
    Object? owner,
    int version, {
    String? instanceId,
  }) async {
    final id = instanceId == null
        ? 'distro:import_archive'
        : 'export:${DateTime.now().microsecondsSinceEpoch}:${++_sequence}:$instanceId';
    CommandResult refusal(String code, String message) => CommandResult(
      requestId: id,
      status: CommandStatus.rejected,
      resultingVersion: version,
      retryable: false,
      errorCode: code,
      message: message,
    );
    if (busy) return refusal('ARCHIVE_BUSY', '已有备份任务，请等待结果。');
    _receipt = null;
    _early.clear();
    value = (owner: owner, instanceId: instanceId, result: null);
    CommandResult reply;
    try {
      reply = instanceId == null
          ? await _bridge.importInstanceArchive()
          : await _bridge.exportInstanceBackup(
              CommandRequest(
                requestId: id,
                instanceId: instanceId,
                expectedVersion: version,
                force: false,
              ),
            );
    } catch (_) {
      reply = refusal('ARCHIVE_UNKNOWN', _unknown);
    }
    if (_disposed) return reply;
    final matches = instanceId == null
        ? reply.requestId.startsWith('$id:') &&
              reply.requestId.length > id.length + 1
        : reply.requestId == id;
    if (matches && reply.status == CommandStatus.accepted) {
      _receipt = reply.requestId;
      final early = _early[_receipt];
      _early.clear();
      if (early != null) _finish(early);
      return reply;
    }
    if (!matches || reply.errorCode == 'BRIDGE_DISCONNECTED') {
      reply = refusal('ARCHIVE_UNKNOWN', _unknown);
    }
    _finish(reply);
    return reply;
  }

  /// Consume even stale archive events so that they cannot complete a start,
  /// stop or restart on a different instance.
  bool handle(CommandResult result) {
    final id = result.requestId;
    final importing =
        id == 'distro:import_archive' ||
        id.startsWith('distro:import_archive:');
    if (!importing && !id.startsWith('export:')) return false;
    // A late, positively correlated result may still resolve an interrupted
    // wait until the user dismisses it or starts another operation.
    if (_disposed ||
        (!busy && value?.result?.errorCode != 'ARCHIVE_UNKNOWN') ||
        importing != (value!.instanceId == null) ||
        result.status == CommandStatus.accepted) {
      return true;
    }
    if (_receipt == null && busy) {
      _early.putIfAbsent(id, () => result);
    } else if (_receipt == id) {
      _finish(result);
    }
    return true;
  }

  void _finish(CommandResult result) {
    final current = value!;
    _early.clear();
    value = (
      owner: current.owner,
      instanceId: current.instanceId,
      result: result,
    );
  }

  @override
  void dispose() {
    _disposed = true;
    _early.clear();
    super.dispose();
  }
}
