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
      final action = id == null ? '导入' : '导出';
      final result = notice.result;
      final cancelled =
          result?.errorCode == '${id == null ? 'IMPORT' : 'EXPORT'}_CANCELLED';
      final failed =
          result != null &&
          result.status != CommandStatus.completed &&
          !cancelled;
      final text = result == null
          ? '正在等待备份$action结果，请勿重复操作。'
          : result.message ??
                (cancelled
                    ? '已取消备份$action'
                    : failed
                    ? '备份$action未完成'
                    : '备份$action完成');
      void dismiss() {
        if (identical(vm.backups.value, notice)) vm.backups.value = null;
      }

      return Padding(
        padding: const EdgeInsets.only(bottom: 12),
        child: failed
            ? OpticalErrorBanner(message: '$prefix$text', onDismiss: dismiss)
            : OpticalInfoBanner(
                message: '$prefix$text',
                onDismiss: result == null ? null : dismiss,
              ),
      );
    },
  );
}
