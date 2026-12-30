import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../../data/bridge/orchestella_bridge.g.dart';
import '../../../../data/services/workstation_tasks.dart';
import '../../../core/backdrop/workbench_backdrop.dart';
import '../../../core/overlays/optical_overlays.dart';
import '../../../core/surfaces/optical_page_bar.dart';
import '../../../core/surfaces/optical_surface_card.dart';
import '../../../core/theme/optical_tokens.dart';
import '../../instances/instance_catalog.dart';
import '../../shared/backup_banner.dart';
import '../../shared/session_commands.dart';
import '../workstation_view_model.dart';

/// Use the same identity label in the project row, task receipt and review.
String _label(WorkstationViewModel vm, InstanceSummary guest) =>
    disambiguatedInstanceLabel(guest, vm.snapshot!.instances);

String _writebackGuidance(ProjectSummary project) => switch (project.state) {
  'volumeChanged' => '写回中断，当前卷与原卷不符。请先核对原卷，不要继续写入。',
  'pending' when project.mode != 'legacy' =>
    '写回中断。在终端打开「项目目录」→「检查手机写入进度」，可分别另存两版。',
  _ => '写回中断，尚未核实原卷。请先在原实例的「项目目录」核对关联，保留两版。',
};

Widget _action(String key, String text, VoidCallback? action) => Builder(
  builder: (context) {
    final theme = OpticalTheme.of(context);
    return TextButton(
      key: ValueKey(key),
      onPressed: action,
      style: TextButton.styleFrom(
        foregroundColor: OpticalSurfaceCard.inkOnCard(context, theme.primary),
        minimumSize: const Size(48, 48),
      ),
      child: Text(text),
    );
  },
);

class ProjectTasks extends StatefulWidget {
  const ProjectTasks({super.key, required this.vm});
  final WorkstationViewModel vm;

  static bool visible(WorkstationViewModel vm, {required bool compact}) {
    // On short landscape screens, settled receipts remain in Tools and
    // Ctrl+Shift+J without pushing the instance controls under the dock.
    final backup = vm.backups.value;
    if (backup != null) {
      final result = backup.result;
      if (!compact || result == null) return true;
      if (result.status != CommandStatus.completed &&
          !backupCancelled(result, isImport: backup.instanceId == null)) {
        return true;
      }
    }
    bool show(TaskReceipt? job) =>
        job != null && (!compact || !job.historyOnly);
    final tasks = vm.tasks;
    return show(tasks.install) ||
        tasks.projectIssue != null ||
        tasks.opening != null ||
        (vm.snapshot?.instances.any(
              (guest) =>
                  tasks.status(guest.id)?.project != null ||
                  show(tasks.status(guest.id)?.artifact) ||
                  show(tasks.maintenance(guest.id)),
            ) ??
            false);
  }

  @override
  State<ProjectTasks> createState() => _ProjectTasksState();
}

class _ProjectTasksState extends State<ProjectTasks> {
  bool _expanded = false;

  @override
  Widget build(BuildContext context) {
    final vm = widget.vm;
    final current = vm.activeInstance;
    // Reuse the existing instance order. No second persisted project history.
    final projects = <InstanceSummary>{
      ?current,
      ...vm.recentInstances,
      ...?vm.snapshot?.instances,
    }.where((guest) => vm.tasks.status(guest.id)?.project != null).toList();
    return OpticalSurfaceCard(
      key: const ValueKey('workstation_projects'),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            alignment: WrapAlignment.spaceBetween,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              if (projects.isNotEmpty)
                Semantics(
                  header: true,
                  child: Text(
                    '最近项目',
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                ),
              Tooltip(
                message: '任务中心 · Ctrl+Shift+J',
                child: _action('workspace_tasks', '任务中心', () {
                  vm.openSettingsSubpage('tasks');
                }),
              ),
            ],
          ),
          for (final guest in _expanded ? projects : projects.take(2)) ...[
            if (guest != projects.first) const Divider(height: 24),
            _ProjectRow(
              vm: vm,
              guest: guest,
              state: vm.tasks.status(guest.id)!,
            ),
          ],
          if (projects.length > 2)
            _action(
              'project_expand',
              _expanded ? '收起项目' : '查看全部 ${projects.length} 个项目',
              () => setState(() => _expanded = !_expanded),
            ),
          if (vm.tasks.projectIssue case final issue?)
            if (!projects.any((guest) => guest.id == issue.id))
              Semantics(liveRegion: true, child: Text(issue.text)),
        ],
      ),
    );
  }
}

class _ProjectRow extends StatelessWidget {
  const _ProjectRow({
    required this.vm,
    required this.guest,
    required this.state,
  });
  final WorkstationViewModel vm;
  final InstanceSummary guest;
  final WorkspaceStatus state;

  @override
  Widget build(BuildContext context) {
    final id = guest.id;
    final project = state.project!;
    final mode = switch (project.mode) {
      'template' => '模板',
      'readOnly' => '手机原件只读',
      'readWrite' => '写回需确认',
      _ => '旧关联',
    };
    final guidance = project.pendingWriteback
        ? _writebackGuidance(project)
        : switch (project.state) {
            'revoked' => '手机目录授权已失效，请从终端的「项目目录」重新选择。',
            'volumeChanged' => '卷已更换，请先在终端核对「项目目录」。',
            'ready' when !project.editable =>
              '请在原实例的终端打开「项目目录」核对。仅普通用户项目目录可直开。',
            'ready' when !state.editorSupported => '此实例可在终端中处理项目。',
            'ready' when project.token.isNotEmpty => null,
            _ => '请在原实例的终端打开「项目目录」核对关联。',
          };
    final busy = vm.tasks.opening == id;
    final available =
        !vm.bridgeDisconnected &&
        vm.tasks.maintenance(id)?.busy != true &&
        vm.snapshot?.pendingCommand?.instanceId != id;
    final running =
        guest.status == InstanceStatus.running && guest.canOpenTerminal;
    final stopped = guest.status == InstanceStatus.stopped && guest.canLaunch;
    final label = _label(vm, guest);
    final issue = vm.tasks.projectIssue;
    final theme = OpticalTheme.of(context);
    return Semantics(
      container: true,
      explicitChildNodes: true,
      child: FocusTraversalGroup(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          spacing: 5,
          children: [
            Wrap(
              spacing: 12,
              alignment: WrapAlignment.spaceBetween,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                Text(
                  project.name.isEmpty ? '待核对的项目' : project.name,
                  style: Theme.of(context).textTheme.titleMedium,
                ),
                if (guidance == null && (busy || running || stopped))
                  Semantics(
                    label: '${project.name} · $label',
                    child: Tooltip(
                      message: vm.activeInstance?.id == id
                          ? '在编辑器中继续 · Ctrl+Shift+O'
                          : '在此实例的编辑器中继续',
                      child: prism.FilledButton(
                        key: ValueKey('project_open_$id'),
                        style: SessionCommands.style(theme),
                        onPressed: available && vm.tasks.opening == null
                            ? () => vm.tasks.openProject(guest)
                            : null,
                        child: Text(
                          busy
                              ? '正在核对…'
                              : stopped
                              ? '启动实例并继续'
                              : '继续编辑',
                        ),
                      ),
                    ),
                  ),
              ],
            ),
            Text(
              '$label · $mode${project.preview ? ' · 有预览页' : ''}',
              style: TextStyle(
                color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
              ),
            ),
            if (project.mode == 'readOnly' && guidance == null)
              const Text('编辑 Linux 副本，不会写回手机原件。'),
            if (guidance == null && (stopped || state.service == 'installed'))
              const Text('服务已停止时，请在编辑器中确认启动。'),
            _Stages(
              guest: guest,
              status: state,
              offline: vm.bridgeDisconnected,
            ),
            if (guidance != null) Text(guidance),
            if (issue != null && issue.id == id)
              Semantics(liveRegion: true, child: Text(issue.text)),
            Wrap(
              spacing: 8,
              children: [
                if (running && guidance != null)
                  _action(
                    'project_terminal_$id',
                    '打开终端',
                    available ? () => vm.openTerminalById(id) : null,
                  ),
                if (running && state.editorSupported && guidance == null)
                  _action(
                    'project_service_$id',
                    '检查服务',
                    available
                        ? () => vm.openSettingsSubpage(
                            'editor_services',
                            instanceId: id,
                          )
                        : null,
                  ),
                _action(
                  'project_detail_$id',
                  '实例详情',
                  () => vm.openInstanceDetail(id),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _Stages extends StatelessWidget {
  const _Stages({
    required this.guest,
    required this.status,
    required this.offline,
  });
  final InstanceSummary guest;
  final WorkspaceStatus status;
  final bool offline;

  @override
  Widget build(BuildContext context) {
    final running = guest.status == InstanceStatus.running && !offline;
    final unavailable = offline ? '待核对' : '等待实例';
    final relay = !running
        ? unavailable
        : switch (status.relay) {
            'ready' => '中继就绪',
            'waiting' => '中继未就绪',
            'limited' => '中继受限',
            _ => '未核验',
          };
    final service = !running
        ? unavailable
        : switch (status.service) {
            'verified' => '上次认证通过',
            'installing' => '正在安装',
            'starting' => '正在启动',
            'installed' => '未启动',
            'planned' => '未安装',
            'failed' => '检查失败',
            'repair' => '需修复 code-server',
            'cancelled' => '操作已取消',
            _ => '待检查',
          };
    final editor = !status.editorSupported
        ? '仅终端'
        : !running
        ? unavailable
        : '打开时验证';
    final theme = OpticalTheme.of(context);
    return Wrap(
      spacing: 12,
      runSpacing: 4,
      children: [
        for (final line in [
          '实例 · ${offline ? '待核对' : instanceStatusLabel(guest.status)}',
          '网络 · $relay',
          if (status.editorSupported) '服务 · $service',
          '编辑器 · $editor',
        ])
          Text(
            line,
            style: TextStyle(
              color: OpticalSurfaceCard.inkOnCard(context, theme.text),
            ),
          ),
      ],
    );
  }
}

class InstanceTasks extends StatelessWidget {
  const InstanceTasks({super.key, required this.vm, required this.guest});
  final WorkstationViewModel vm;
  final InstanceSummary guest;

  Future<void> _inspect(BuildContext context) async {
    final selected = vm.snapshot?.activeInstanceId;
    final review = await vm.tasks.components(guest.id);
    bool current() =>
        context.mounted &&
        vm.detailInstanceId == guest.id &&
        vm.snapshot?.activeInstanceId == selected &&
        guest.engineId == 'user_mode_kernel' &&
        vm.tasks.status(guest.id)?.canInspect == true &&
        !vm.bridgeDisconnected &&
        !vm.backups.busy;
    if (review == null) return;
    if (!context.mounted || !current()) {
      await vm.tasks.leaveProject();
      return;
    }
    final choice = await showOpticalDialog<bool>(
      context: context,
      builder: (_) => _UpdateReview(
        label: '${_label(vm, guest)} · ${guest.engineLabel}',
        review: review,
      ),
    );
    if (choice == true && current()) {
      await vm.tasks.components(guest.id, review: review);
    } else {
      await vm.tasks.leaveProject();
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = vm.tasks.status(guest.id);
    final job = vm.tasks.maintenance(guest.id);
    if (state == null ||
        !state.editorSupported && !state.canInspect && job == null) {
      return const SizedBox.shrink();
    }
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: OpticalSurfaceCard(
        flat: true,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          spacing: 8,
          children: [
            if (state.editorSupported)
              _Stages(
                guest: guest,
                status: state,
                offline: vm.bridgeDisconnected,
              ),
            if (state.service == 'repair')
              const Text('更新后请在「功能」页选择 code-server，确认安装或修复服务后再启动。'),
            if (job != null) Semantics(liveRegion: true, child: Text(job.text)),
            Wrap(
              children: [
                if (state.canInspect &&
                    guest.engineId == 'user_mode_kernel' &&
                    guest.status == InstanceStatus.stopped)
                  _action(
                    'component_inspect',
                    '检查来宾组件',
                    job?.busy == true ||
                            vm.backups.busy ||
                            vm.bridgeDisconnected ||
                            vm.tasks.opening == guest.id
                        ? null
                        : () => _inspect(context),
                  ),
                _action(
                  'detail_tasks',
                  '任务中心',
                  () => vm.openSettingsSubpage('tasks'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _UpdateReview extends StatefulWidget {
  const _UpdateReview({required this.label, required this.review});
  final String label;
  final ComponentReview review;

  @override
  State<_UpdateReview> createState() => _UpdateReviewState();
}

class _UpdateReviewState extends State<_UpdateReview> {
  final _scroll = ScrollController();

  void _page(int direction) {
    if (!_scroll.hasClients) return;
    final p = _scroll.position;
    _scroll.jumpTo(
      (p.pixels + direction * p.viewportDimension * .8).clamp(
        0.0,
        p.maxScrollExtent,
      ),
    );
  }

  @override
  void dispose() {
    _scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final data = widget.review;
    return Dialog(
      insetPadding: const EdgeInsets.all(16),
      backgroundColor: theme.surfaceFloating,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 600),
        child: CallbackShortcuts(
          bindings: {
            const SingleActivator(LogicalKeyboardKey.pageDown): () => _page(1),
            const SingleActivator(LogicalKeyboardKey.pageUp): () => _page(-1),
          },
          child: Focus(
            autofocus: true,
            skipTraversal: true,
            child: RawScrollbar(
              controller: _scroll,
              thumbVisibility: true,
              child: SingleChildScrollView(
                controller: _scroll,
                key: const ValueKey('component_review_scroll'),
                padding: const EdgeInsets.all(20),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  spacing: 10,
                  children: [
                    Semantics(
                      header: true,
                      child: Text(
                        '更新来宾组件？',
                        style: Theme.of(context).textTheme.titleLarge,
                      ),
                    ),
                    Text(widget.label),
                    Text('将替换以下 ${data.files.length} 项，包括手动改动。'),
                    for (final name in data.files) Text(name),
                    const Text('请先完成关机和独立冷备，并为更新副本和回退卷预留空间。副本核验成功后切换并保留旧盘。'),
                    Text(
                      data.current.isEmpty
                          ? '当前组件摘要不完整'
                          : '当前 SHA-256\n${data.current}',
                    ),
                    Text('目标 SHA-256\n${data.target}'),
                    Wrap(
                      spacing: 12,
                      children: [
                        _action(
                          'component_cancel',
                          '暂不更新',
                          () => Navigator.of(context).pop(false),
                        ),
                        prism.FilledButton(
                          key: const ValueKey('component_apply'),
                          style: SessionCommands.style(theme),
                          onPressed: () => Navigator.of(context).pop(true),
                          child: const Text('已备份，更新组件'),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class TaskCenter extends StatelessWidget {
  const TaskCenter({super.key, required this.vm});
  final WorkstationViewModel vm;

  @override
  Widget build(BuildContext context) {
    final tasks = vm.tasks;
    final backup = vm.backups.value;
    final guests = vm.snapshot?.instances ?? const <InstanceSummary>[];
    Widget row(
      String title,
      String message, {
      InstanceSummary? guest,
      bool service = false,
      String? retryDistro,
    }) => OpticalSurfaceCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        spacing: 6,
        children: [
          Semantics(
            header: true,
            child: Text(title, style: Theme.of(context).textTheme.titleMedium),
          ),
          if (guest != null) Text(_label(vm, guest)),
          Semantics(liveRegion: true, child: Text(message)),
          if (retryDistro != null)
            _action(
              'task_review_install',
              '返回向导核对配置',
              () => vm.openWizard(distroId: retryDistro),
            ),
          if (guest != null && service)
            _action(
              'task_service_${guest.id}',
              '检查服务',
              vm.bridgeDisconnected
                  ? null
                  : () => vm.openSettingsSubpage(
                      'editor_services',
                      instanceId: guest.id,
                    ),
            )
          else if (guest != null)
            _action(
              'task_detail_${guest.id}_$title',
              '查看实例',
              () => vm.openInstanceDetail(guest.id),
            ),
        ],
      ),
    );
    final entries = [
      if (tasks.install case final job?)
        row('镜像下载与安装', job.text, retryDistro: tasks.retryDistro),
      if (backup != null)
        row(
          backup.instanceId == null ? '备份导入' : '冷备导出',
          backup.progress ??
              backupFeedback(
                backup.result,
                isImport: backup.instanceId == null,
              ).text,
          guest: guests.where((g) => g.id == backup.instanceId).firstOrNull,
        ),
      for (final guest in guests) ...[
        if (tasks.opening == guest.id)
          row('打开项目', '正在等待实例和项目核验。', guest: guest),
        if (tasks.projectIssue case final issue? when issue.id == guest.id)
          row('项目待核对', issue.text, guest: guest),
        if (tasks.maintenance(guest.id) case final job?)
          row('来宾组件', job.text, guest: guest),
        if (tasks.status(guest.id)?.artifact case final artifact?)
          row('单个成果导出', artifact.text, guest: guest),
        if (guest.status == InstanceStatus.running &&
            const {
              'installing',
              'starting',
              'failed',
              'repair',
            }.contains(tasks.status(guest.id)?.service))
          row(
            '编辑器服务',
            switch (tasks.status(guest.id)?.service) {
              'installing' => '上次检查时正在安装。重新检查可查看进度或取消可中止的任务。',
              'starting' => '上次检查时正在启动，请核对认证状态。',
              'repair' => '旧版编辑器服务需要手动确认修复。',
              _ => '上次检查未通过，请核对服务状态。',
            },
            guest: guest,
            service: true,
          ),
        if (tasks.status(guest.id)?.project case final project?
            when project.pendingWriteback)
          row('写回未完成', _writebackGuidance(project), guest: guest),
      ],
    ];
    return Stack(
      fit: StackFit.expand,
      children: [
        OpticalWorkbenchBackdrop(
          mode: vm.backdropMode,
          wallpaperBlurSigma: vm.wallpaperBlurSigma,
        ),
        SafeArea(
          child: FocusTraversalGroup(
            child: ListView(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              children: [
                OpticalPageBar(
                  backKey: const ValueKey('tasks_back'),
                  onBack: vm.closeSettingsSubpage,
                  title: '任务中心',
                  action: IconButton(
                    tooltip: '刷新任务状态',
                    onPressed: vm.refresh,
                    icon: const Icon(Icons.refresh),
                  ),
                ),
                if (entries.isEmpty) row('暂无任务', '这里显示本次使用中的任务和仍需处理的项目写回。'),
                for (final entry in entries)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 12),
                    child: entry,
                  ),
              ],
            ),
          ),
        ),
      ],
    );
  }
}
