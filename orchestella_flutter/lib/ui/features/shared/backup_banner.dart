import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/overlays/optical_overlays.dart';
import '../instances/instance_catalog.dart';
import '../workstation/workstation_view_model.dart';

/// A receipt belongs to one mounted entry point. Only list actions may
/// describe an export for a guest other than the current one.
class BackupBanner extends StatelessWidget {
  const BackupBanner({
    super.key,
    required this.vm,
    required this.owner,
    this.instanceId,
    this.allowAnyInstance = false,
  });

  final WorkstationViewModel vm;
  final Object owner;
  final String? instanceId;
  final bool allowAnyInstance;

  @override
  Widget build(BuildContext context) => ValueListenableBuilder(
    valueListenable: vm.backups,
    builder: (context, notice, _) {
      if (notice == null || !identical(notice.owner, owner)) {
        return const SizedBox.shrink();
      }
      final id = notice.instanceId;
      var prefix = '';
      if (id != null) {
        final guests = vm.snapshot?.instances ?? const <InstanceSummary>[];
        final guest = guests.where((item) => item.id == id).firstOrNull;
        if (guest == null || (!allowAnyInstance && instanceId != id)) {
          return const SizedBox.shrink();
        }
        prefix = '「${disambiguatedInstanceLabel(guest, guests)}」';
      }
      final result = notice.result;
      final (:failed, :text) = backupFeedback(result, isImport: id == null);
      void dismiss() {
        if (identical(vm.backups.value, notice)) vm.backups.value = null;
      }

      return Padding(
        padding: const EdgeInsets.only(bottom: 12),
        child: failed
            ? OpticalErrorBanner(message: '$prefix$text', onDismiss: dismiss)
            : OpticalInfoBanner(
                message: '$prefix${notice.progress ?? text}',
                onDismiss: result == null ? null : dismiss,
              ),
      );
    },
  );
}

bool backupCancelled(CommandResult result, {required bool isImport}) =>
    result.status == CommandStatus.rejected &&
    result.errorCode == '${isImport ? 'IMPORT' : 'EXPORT'}_CANCELLED';

({bool failed, String text}) backupFeedback(
  CommandResult? result, {
  required bool isImport,
}) {
  final action = isImport ? '导入' : '导出';
  if (result == null) {
    return (failed: false, text: '正在等待备份$action结果，请勿重复操作。');
  }
  final cancelled = backupCancelled(result, isImport: isImport);
  final failed = result.status != CommandStatus.completed && !cancelled;
  return (
    failed: failed,
    text: sanitizeBackupBannerMessage(
      result.message,
      isImport: isImport,
      cancelled: cancelled,
      failed: failed,
    ),
  );
}

final RegExp _cjkPattern = RegExp(r'[\u4e00-\u9fff]');
final RegExp _rawUriPattern = RegExp(
  r'(?:content|file)://\S+',
  caseSensitive: false,
);
// Only the public archive codes from FlutterHostErrorCopy / PreflightCode.
// A provider can put arbitrary identifiers into an exception suffix.
final RegExp _hostCode = RegExp(
  r'（错误码：(?:COLD_BACKUP_BLOCKED|(?:IMPORT|EXPORT)_(?:FAILED|TIMEOUT|INTERRUPTED)|'
  r'EXPORT_(?:INSTANCE_(?:RUNNING|NOT_FOUND|PROVISIONING)|PERMISSION_DENIED|STATE_READ_FAILED|SPACE_FULL)|'
  r'SAF_(?:TREE_UNSUPPORTED|CREATE_FAILED|(?:READ|WRITE)_(?:OPEN_FAILED|PERMISSION_DENIED)|NOT_FOUND|UNSUPPORTED)|'
  r'ARCHIVE_(?:INSPECT_FAILED|ENTRY_UNSAFE|INSTANCE_NOT_FOUND|SPACE_FULL|TRUNCATED|NOT_ZIP|HEADER_CORRUPT|'
  r'UNSUPPORTED_METHOD|EOF|CHECKSUM_MISMATCH|MISSING_ENTRY|DUPLICATE_ENTRY|ENTRY_TOO_LARGE|METADATA_INVALID|'
  r'MIGRATION_(?:NO_QEMU|REJECTED)|TARGET_EXISTS|INSTANCE_EXISTS|INVALID_INSTANCE_ID|VOLUME_MISSING|'
  r'CRYPTO_UNAVAILABLE|CORRUPT_ZIP|POLICY_(?:REFUSED|READY|LEGACY_DEFAULT_ROUTE|UNKNOWN_EXECUTION_STRATEGY|'
  r'UNRECOGNIZED_VOLUME_FORMAT|VOLUME_FORMAT_CONFLICT|STRATEGY_NOT_AVAILABLE|DEVICE_FLOOR_UNSUPPORTED|'
  r'UML_PREFLIGHT_INCOMPLETE|UML_PREFLIGHT_TIMEOUT|CAPABILITY_INTERSECTION_UNSATISFIED|PROMOTION_GATE_LOCKED)))）$',
);
// Accept bounded quantities and versions, never free-form ASCII or bare IDs.
final RegExp _hostTerm = RegExp(
  r'\b(?:ZIP|QEMU|UML|SHA-256|SAF|ID|ext4|ARM64|UTF-8|Kali|Linux|'
  r'(?:Debian|code-server)(?: [0-9]{1,3}(?:\.[0-9]{1,3}){0,2})?|'
  r'[0-9]{1,6}(?:\.[0-9]{1,2})? *(?:KiB|MiB|GiB))\b|'
  r'\b[0-9]{1,6}(?= *(?:字节|个|项|件|次|秒|分钟))',
);
final RegExp _privateField = RegExp(r'密码|口令|令牌|密钥|验证码|凭据|电话|身份证');
final RegExp _hostBody = RegExp(r'^[\u4e00-\u9fff ，。：；、（）【】\[\]！]+$');
final RegExp _importSuccess = RegExp(
  r'^已(?:成功导入实例|按 QEMU 策略导入副本)：[a-zA-Z0-9\u4e00-\u9fff-]{1,63}'
  r'(?:。首次启动时会检查根盘兼容性。?)?(?:。列表未能刷新，请核对实例，勿重复导入。)?$',
);

/// Defense-in-depth sanitizer: keeps natural Chinese host messages intact,
/// strips leaked URIs/private paths, and maps unexpected English exception
/// text into natural Simplified Chinese with a sanitized error code.
String sanitizeBackupBannerMessage(
  String? raw, {
  required bool isImport,
  required bool cancelled,
  required bool failed,
}) {
  final action = isImport ? '导入' : '导出';
  final fallback = cancelled
      ? '已取消备份$action'
      : failed
      ? '备份$action未完成'
      : '备份$action完成';
  final trimmed = raw?.trim() ?? '';
  if (cancelled) {
    if (isImport && trimmed == '已取消重复导入') return trimmed;
    return '已取消$action实例备份';
  }
  if (trimmed.isEmpty) return fallback;
  if (!failed && isImport && _importSuccess.hasMatch(trimmed)) return trimmed;
  // Inspect the entire body. A CJK character in a filename is not proof
  // that the surrounding provider error is localized or safe to display.
  final redacted = trimmed.replaceAll(_rawUriPattern, '[文件位置]');
  final body = redacted.replaceFirst(_hostCode, '').replaceAll(_hostTerm, '');
  if (redacted.length <= 240 &&
      _cjkPattern.hasMatch(body) &&
      _hostBody.hasMatch(body) &&
      !body.contains('已取消') &&
      !_privateField.hasMatch(body)) {
    return redacted;
  }
  if (!failed) return fallback;
  final lower = trimmed.toLowerCase();
  if (lower.startsWith('unsafe archive entry name:') ||
      lower.startsWith('invalid archive entry name:') ||
      lower == 'archive contains an entry with an empty name') {
    return '备份归档包含不安全的文件路径，已拒绝导入，请重新导出备份（错误码：ARCHIVE_ENTRY_UNSAFE）';
  }
  if (lower.contains('truncated') || lower.contains('too small to be a zip')) {
    return '所选文件不完整或过小，请重新选择有效的备份 ZIP 文件（错误码：ARCHIVE_TRUNCATED）';
  }
  if (lower.contains('not a valid zip') || lower.contains('missing eocd')) {
    return '所选文件不是有效的 ZIP 备份归档，请确认备份导出已完成后重新选择（错误码：ARCHIVE_NOT_ZIP）';
  }
  if (lower.contains('corrupt zip local header')) {
    return '备份归档的元数据头已损坏，请重新导出或更换完整的备份文件（错误码：ARCHIVE_HEADER_CORRUPT）';
  }
  if (lower.contains('unsupported zip compression method')) {
    return '暂不支持此备份归档的压缩方式，请使用本应用导出的备份包重新导入（错误码：ARCHIVE_UNSUPPORTED_METHOD）';
  }
  if (lower.contains('unexpected eof')) {
    return '读取备份归档时文件提前结束，文件可能未下载或未写完，请确认完整后重试（错误码：ARCHIVE_EOF）';
  }
  if (lower.contains('checksum mismatch') ||
      lower.contains('sha256rootvolume mismatch')) {
    return '备份归档校验未通过（内容与摘要不一致），已拒绝导入，请重新导出或更换完整备份文件（错误码：ARCHIVE_CHECKSUM_MISMATCH）';
  }
  if (lower.contains('missing') &&
      (lower.contains('archive') || lower.contains('sha256sums'))) {
    return '备份归档缺少必要文件，请使用包含根卷、元数据与校验清单的完整备份包（错误码：ARCHIVE_MISSING_ENTRY）';
  }
  if (lower.contains('insufficient disk space') ||
      lower.contains('no space left') ||
      lower.contains('enospc')) {
    final code = isImport ? 'ARCHIVE_SPACE_FULL' : 'EXPORT_SPACE_FULL';
    return '可用存储空间不足，请清理空间后重新$action（错误码：$code）';
  }
  if (lower.contains('permission') || lower.contains('securityexception')) {
    final code = isImport
        ? 'SAF_READ_PERMISSION_DENIED'
        : 'SAF_WRITE_PERMISSION_DENIED';
    return '缺少访问所选文件所需的权限，请重新授权或换用本机文件后重试（错误码：$code）';
  }
  if (lower.contains('failed to create document') ||
      lower.contains('cannot create ')) {
    return '无法在所选目录创建备份文件，请检查写入权限与剩余空间后重新选择位置（错误码：SAF_CREATE_FAILED）';
  }
  if (lower.contains('saf uri') ||
      lower.contains('open input stream') ||
      lower.contains('open output stream') ||
      lower.contains('open stream')) {
    final code = isImport ? 'SAF_READ_OPEN_FAILED' : 'SAF_WRITE_OPEN_FAILED';
    return isImport
        ? '无法读取所选备份文件，请重新授权文件访问或换用本机文件后重试（错误码：$code）'
        : '无法写入所选导出位置，请重新选择目录或换用本机文件后重试（错误码：$code）';
  }
  if (lower.contains('cannot export a running')) {
    return '实例尚未完全关机，请先完全关机后再导出完整冷备份（错误码：EXPORT_INSTANCE_RUNNING）';
  }
  final code = isImport ? 'IMPORT_HOST_ERROR' : 'EXPORT_HOST_ERROR';
  return '备份$action未完成，请确认文件与存储空间后重试（错误码：$code）';
}
