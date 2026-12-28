import '../../../data/bridge/orchestella_bridge.g.dart';

// Keep in sync with WorkspaceLogSummary. The clipboard receives only the
// selected rows' fixed diagnostics. Source labels and raw text stay local.
const _codes = {
  'INSTANCE_LIST_FAILED', 'START_EXCEPTION', 'RESTART_EXCEPTION',
  'CLONE_FAILED', 'DELETE_FAILED', 'HARDWARE_UPDATE_REJECTED',
  'EDITOR_LAUNCH_FAILED', 'SSH_SAVE_FAILED', 'SSH_DELETE_FAILED',
  'PORT_FORWARD_ADD_FAILED', 'PORT_FORWARD_TOGGLE_FAILED',
  'PORT_FORWARD_DELETE_FAILED', 'CONSOLE_READ_FAILED', 'LOGCAT_READ_FAILED',
  'LOG_CLEAR_FAILED', 'LOG_EXPORT_FAILED', 'BATTERY_SETTINGS_OPEN_FAILED',
  'BOOT_AUTO_START_UPDATE_FAILED', 'WATCHDOG_UPDATE_FAILED',
  'ARCHIVE_LAUNCH_FAILED', 'ARCHIVE_REFRESH_FAILED', 'RESET_STOPPED_FAILED',
  'RECENTS_IO',
};
const _types = {
  'IOException', 'SecurityException', 'IllegalStateException',
  'IllegalArgumentException', 'FileNotFoundException', 'NoSuchFileException',
  'SocketTimeoutException', 'TimeoutException', 'InterruptedException',
  'InterruptedIOException', 'ZipException', 'EOFException', 'ControlFailure',
  'Blocked', 'RuntimeException', 'UnsupportedOperationException',
  'ActivityNotFoundException', 'NoSuchAlgorithmException',
};
const _details = {
  'IMPORT_FAILED': {
    'IMPORT_FAILED', 'ARCHIVE_INSPECT_FAILED', 'IMPORT_TIMEOUT',
    'IMPORT_INTERRUPTED', 'ARCHIVE_SPACE_FULL', 'ARCHIVE_TRUNCATED',
    'ARCHIVE_NOT_ZIP', 'ARCHIVE_HEADER_CORRUPT', 'ARCHIVE_UNSUPPORTED_METHOD',
    'ARCHIVE_EOF', 'ARCHIVE_CHECKSUM_MISMATCH', 'ARCHIVE_MISSING_ENTRY',
    'ARCHIVE_DUPLICATE_ENTRY', 'ARCHIVE_ENTRY_UNSAFE',
    'ARCHIVE_ENTRY_TOO_LARGE', 'ARCHIVE_METADATA_INVALID',
    'ARCHIVE_MIGRATION_NO_QEMU', 'ARCHIVE_MIGRATION_REJECTED',
    'ARCHIVE_POLICY_REFUSED', 'ARCHIVE_TARGET_EXISTS',
    'ARCHIVE_INSTANCE_EXISTS', 'ARCHIVE_INVALID_INSTANCE_ID',
    'ARCHIVE_VOLUME_MISSING', 'ARCHIVE_INSTANCE_NOT_FOUND',
    'ARCHIVE_CRYPTO_UNAVAILABLE', 'ARCHIVE_CORRUPT_ZIP',
    'SAF_TREE_UNSUPPORTED', 'SAF_READ_OPEN_FAILED',
    'SAF_READ_PERMISSION_DENIED', 'SAF_NOT_FOUND', 'SAF_UNSUPPORTED',
    'ARCHIVE_POLICY_READY', 'ARCHIVE_POLICY_LEGACY_DEFAULT_ROUTE',
    'ARCHIVE_POLICY_UNKNOWN_EXECUTION_STRATEGY',
    'ARCHIVE_POLICY_UNRECOGNIZED_VOLUME_FORMAT',
    'ARCHIVE_POLICY_VOLUME_FORMAT_CONFLICT',
    'ARCHIVE_POLICY_STRATEGY_NOT_AVAILABLE',
    'ARCHIVE_POLICY_DEVICE_FLOOR_UNSUPPORTED',
    'ARCHIVE_POLICY_UML_PREFLIGHT_INCOMPLETE',
    'ARCHIVE_POLICY_UML_PREFLIGHT_TIMEOUT',
    'ARCHIVE_POLICY_CAPABILITY_INTERSECTION_UNSATISFIED',
    'ARCHIVE_POLICY_PROMOTION_GATE_LOCKED',
  },
  'EXPORT_FAILED': {
    'EXPORT_FAILED', 'EXPORT_TIMEOUT', 'EXPORT_INTERRUPTED',
    'EXPORT_SPACE_FULL', 'EXPORT_INSTANCE_PROVISIONING',
    'EXPORT_INSTANCE_RUNNING', 'ARCHIVE_INSTANCE_NOT_FOUND',
    'ARCHIVE_VOLUME_MISSING', 'ARCHIVE_CRYPTO_UNAVAILABLE',
    'SAF_TREE_UNSUPPORTED', 'SAF_CREATE_FAILED', 'SAF_WRITE_OPEN_FAILED',
    'SAF_WRITE_PERMISSION_DENIED', 'SAF_NOT_FOUND', 'SAF_UNSUPPORTED',
  },
  'COLD_BACKUP_BLOCKED': {
    'COLD_BACKUP_BLOCKED', 'EXPORT_INSTANCE_NOT_FOUND',
    'EXPORT_INSTANCE_PROVISIONING', 'EXPORT_INSTANCE_RUNNING',
    'EXPORT_PERMISSION_DENIED', 'EXPORT_STATE_READ_FAILED',
  },
  'STOP_FAILED': {
    'STOP_FAILED', 'STOP_PERMISSION_DENIED', 'STOP_TIMEOUT',
    'STOP_INTERRUPTED', 'STOP_INVALID_STATE', 'STOP_ARCH_BUSY',
    'STOP_ARCH_RECOVERY', 'STOP_ARCH_UNCONFIRMED', 'STOP_IO',
  },
  'PICKER_LAUNCH_FAILED': {
    'WALLPAPER_LAUNCH_FAILED', 'WALLPAPER_UNAVAILABLE',
    'WALLPAPER_PERMISSION_DENIED', 'WALLPAPER_STATE_INVALID',
  },
  'IMPORT_CANCELLED': {
    'IMPORT_CANCELLED',
  },
  'EXPORT_CANCELLED': {
    'EXPORT_CANCELLED',
  },
};
final _diagnostic = RegExp(
  r'(?:[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} W/'
  r'(?:OrchestellaFlutter|FlutterLifecycle|AndroidWorkspaceHostPort)\s*\(\s*\d+\): )?'
  r'([A-Z_]{1,64}) failed \[code=([A-Z_]{1,64})(?:, detail=([A-Z0-9_]{1,96}))?\]: '
  r'([A-Za-z]{1,64}(?: <- [A-Za-z]{1,64}){0,5})',
);

String? _group(String line) {
  final match = _diagnostic.matchAsPrefix(line);
  if (match == null || match.end != line.length) return null;
  final operation = match[1]!;
  final code = match[2]!;
  final detail = match[3];
  final valid = switch (code) {
    'IMPORT_FAILED' || 'IMPORT_CANCELLED' =>
      operation == 'IMPORT' || operation == 'IMPORT_INSPECT',
    'EXPORT_FAILED' || 'EXPORT_CANCELLED' => operation == 'EXPORT',
    'COLD_BACKUP_BLOCKED' => operation == 'EXPORT_PRECHECK',
    'STOP_FAILED' => operation == 'STOP_INSTANCE',
    'PICKER_LAUNCH_FAILED' => operation == 'WALLPAPER_PICKER',
    _ => operation == code && _codes.contains(code) && detail == null,
  };
  if (!valid || _details[code]?.contains(detail) == false) return null;
  final types = match[4]!.split(' <- ');
  if (!types.every(_types.contains)) return null;
  return {code, ?detail, types.last}.join(' · ');
}

String safeLogSummary(String kind, List<LogEntryData> entries) {
  final counts = <String, int>{};
  final result = StringBuffer('共 ${entries.length} 行日志，已省略原文');
  for (final level in ['E', 'W', 'I', 'D']) {
    result.write(' · $level ${entries.where((e) => e.level == level).length}');
  }
  if (kind == 'app') {
    for (final entry in entries) {
      final group = _group(entry.message);
      if (group != null) counts[group] = (counts[group] ?? 0) + 1;
    }
    counts.forEach((group, count) => result.write('\n$group × $count'));
  }
  return result.toString();
}
