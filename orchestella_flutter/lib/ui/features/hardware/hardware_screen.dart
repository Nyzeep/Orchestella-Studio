import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

enum _HardwareSection { host, ssh, ports, tuning }

/// Phase 2 Stage 2A — Hardware Telemetry, Engine Matrix, SSH Manager,
/// Port Forwarding & VM Tuning tab replacing Compose Hardware + `ConnectionPagesActivity`.
class HardwareScreen extends StatefulWidget {
  const HardwareScreen({
    super.key,
    required this.viewModel,
    required this.dockHeightReserve,
    required this.compact,
  });

  final WorkstationViewModel viewModel;
  final double dockHeightReserve;
  final bool compact;

  @override
  State<HardwareScreen> createState() => _HardwareScreenState();
}

class _HardwareScreenState extends State<HardwareScreen> {
  _HardwareSection _section = _HardwareSection.host;
  HostHardwareInfoData? _hostInfo;
  List<SshProfileData> _sshProfiles = const <SshProfileData>[];
  List<PortForwardRuleData> _portRules = const <PortForwardRuleData>[];
  String? _selectedInstanceId;
  bool _loading = true;
  String? _feedback;
  bool _feedbackError = false;

  // SSH quick-add fields
  final TextEditingController _sshLabelCtrl = TextEditingController();
  final TextEditingController _sshHostCtrl = TextEditingController(
    text: '127.0.0.1',
  );
  final TextEditingController _sshPortCtrl = TextEditingController(
    text: '2222',
  );
  final TextEditingController _sshUserCtrl = TextEditingController(
    text: 'ubuntu',
  );

  // Port forward add fields
  final TextEditingController _pfHostCtrl = TextEditingController();
  final TextEditingController _pfGuestCtrl = TextEditingController();
  final TextEditingController _pfDescCtrl = TextEditingController();

  @override
  void initState() {
    super.initState();
    _selectedInstanceId = widget.viewModel.activeInstance?.id;
    _loadData();
  }

  @override
  void dispose() {
    _sshLabelCtrl.dispose();
    _sshHostCtrl.dispose();
    _sshPortCtrl.dispose();
    _sshUserCtrl.dispose();
    _pfHostCtrl.dispose();
    _pfGuestCtrl.dispose();
    _pfDescCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadData() async {
    setState(() => _loading = true);
    try {
      final instances =
          widget.viewModel.snapshot?.instances ?? const <InstanceSummary>[];
      final targetId =
          _selectedInstanceId ??
          widget.viewModel.activeInstance?.id ??
          (instances.isNotEmpty ? instances.first.id : null);
      _selectedInstanceId = targetId;

      final hostInfo = await widget.viewModel.getHostHardwareInfo();
      final sshProfiles = await widget.viewModel.listSshProfiles(null);
      final portRules = targetId != null
          ? await widget.viewModel.listPortForwards(targetId)
          : const <PortForwardRuleData>[];
      if (!mounted) return;
      setState(() {
        _hostInfo = hostInfo;
        _sshProfiles = sshProfiles;
        _portRules = portRules;
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _feedback = '采集宿主硬件与连接状态失败：$e';
        _feedbackError = true;
      });
    }
  }

  Future<void> _addSshProfile() async {
    final port = int.tryParse(_sshPortCtrl.text.trim()) ?? -1;
    final host = _sshHostCtrl.text.trim();
    final user = _sshUserCtrl.text.trim();
    final label = _sshLabelCtrl.text.trim().isEmpty
        ? '$user@$host'
        : _sshLabelCtrl.text.trim();
    final portFlag = port == 22 ? '' : '-p $port ';
    final res = await widget.viewModel.saveSshProfile(
      SshProfileData(
        id: 'ssh-${DateTime.now().millisecondsSinceEpoch}',
        label: label,
        host: host,
        port: port,
        username: user,
        authMode: 'PASSWORD',
        instanceId: _selectedInstanceId,
        cliCommand: 'ssh $portFlag$user@$host',
        uriString: 'ssh://$user@$host:$port',
      ),
    );
    if (!mounted) return;
    setState(() {
      _feedback = res.message ?? '已更新 SSH 配置';
      _feedbackError = res.status != CommandStatus.completed;
    });
    if (res.status == CommandStatus.completed) {
      _sshLabelCtrl.clear();
      await _loadData();
    }
  }

  Future<void> _addPortForward() async {
    final targetId = _selectedInstanceId;
    if (targetId == null) {
      setState(() {
        _feedback = '请先创建一个 Linux 实例后再配置端口转发';
        _feedbackError = true;
      });
      return;
    }
    final hostPort = int.tryParse(_pfHostCtrl.text.trim()) ?? -1;
    final guestPort = int.tryParse(_pfGuestCtrl.text.trim()) ?? -1;
    final res = await widget.viewModel.addPortForward(
      instanceId: targetId,
      protocol: PortProtocolValue.tcp,
      hostPort: hostPort,
      guestPort: guestPort,
      description: _pfDescCtrl.text.trim(),
    );
    if (!mounted) return;
    setState(() {
      _feedback = res.message ?? '已处理端口转发规则';
      _feedbackError = res.status != CommandStatus.completed;
    });
    if (res.status == CommandStatus.completed) {
      _pfHostCtrl.clear();
      _pfGuestCtrl.clear();
      _pfDescCtrl.clear();
      await _loadData();
    }
  }

  String _formatGb(int bytes) {
    if (bytes <= 0) return '—';
    return '${(bytes / (1024 * 1024 * 1024)).toStringAsFixed(1)} GB';
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final instances =
        widget.viewModel.snapshot?.instances ?? const <InstanceSummary>[];

    return CustomScrollView(
      key: const ValueKey('hardware_scroll_view'),
      slivers: [
        SliverPadding(
          padding: EdgeInsets.fromLTRB(
            16,
            widget.compact ? 8 : 14,
            16,
            widget.dockHeightReserve + 18,
          ),
          sliver: SliverToBoxAdapter(
            child: Center(
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 960),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Semantics(
                                header: true,
                                child: Text(
                                  '硬件与连接',
                                  style: Theme.of(context)
                                      .textTheme
                                      .headlineSmall
                                      ?.copyWith(
                                        color: theme.text,
                                        fontWeight: FontWeight.w700,
                                      ),
                                ),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                _hostInfo == null
                                    ? '宿主探测中…'
                                    : '${_hostInfo!.architecture} · ${_hostInfo!.pageSizeBytes ~/ 1024} KB 页 · 推荐 ${_hostInfo!.recommendedEngineLabel}',
                                style: Theme.of(context).textTheme.bodySmall
                                    ?.copyWith(color: theme.textDim),
                              ),
                            ],
                          ),
                        ),
                        SizedBox(
                          width: 48,
                          height: 48,
                          child: IconButton(
                            key: const ValueKey('hardware_refresh_btn'),
                            tooltip: '刷新硬件与连接信息',
                            onPressed: _loadData,
                            icon: OrchestellaIcon(
                              OrchestellaIconAssets.icOeRefresh,
                              size: 19,
                              color: theme.text,
                            ),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    SingleChildScrollView(
                      scrollDirection: Axis.horizontal,
                      child: Row(
                        children: [
                          for (final tab in const [
                            (_HardwareSection.host, '宿主与引擎', 'host'),
                            (_HardwareSection.ssh, 'SSH 访问', 'ssh'),
                            (_HardwareSection.ports, '端口转发', 'ports'),
                            (_HardwareSection.tuning, 'VM 调优', 'tuning'),
                          ]) ...[
                            _HardwareSectionPill(
                              key: ValueKey('hardware_tab_${tab.$3}'),
                              label: tab.$2,
                              selected: _section == tab.$1,
                              onTap: () => setState(() => _section = tab.$1),
                            ),
                            const SizedBox(width: 8),
                          ],
                        ],
                      ),
                    ),
                    if (_feedback != null) ...[
                      const SizedBox(height: 12),
                      if (_feedbackError)
                        OpticalErrorBanner(
                          key: const ValueKey('hardware_error_banner'),
                          message: _feedback!,
                          onDismiss: () => setState(() => _feedback = null),
                        )
                      else
                        OpticalInfoBanner(
                          message: _feedback!,
                          onDismiss: () => setState(() => _feedback = null),
                        ),
                    ],
                    const SizedBox(height: 12),
                    if (_loading)
                      const Padding(
                        padding: EdgeInsets.symmetric(vertical: 48),
                        child: Center(child: CircularProgressIndicator()),
                      )
                    else
                      switch (_section) {
                        _HardwareSection.host => _buildHostSection(theme),
                        _HardwareSection.ssh => _buildSshSection(theme),
                        _HardwareSection.ports => _buildPortsSection(
                          theme,
                          instances,
                        ),
                        _HardwareSection.tuning => _buildTuningSection(
                          theme,
                          instances,
                        ),
                      },
                  ],
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildHostSection(OpticalThemeData theme) {
    final info = _hostInfo;
    if (info == null) {
      return OpticalEmptyState(
        iconAsset: OrchestellaIconAssets.icSymMemory,
        title: '未能读取宿主硬件信息',
        description: '点击刷新以重新探测 CPU、内存、页大小与引擎矩阵。',
        actionLabel: '重新探测',
        onAction: _loadData,
      );
    }
    final cpuValue = info.totalCores > 0 ? '${info.totalCores} 核' : '—';
    final ramValue = info.totalRamMb > 0
        ? '${(info.availRamMb / 1024).toStringAsFixed(1)} / ${(info.totalRamMb / 1024).toStringAsFixed(1)} GB'
        : '—';
    final storageValue = info.storageTotalBytes > 0
        ? '${_formatGb(info.storageAvailBytes)} 可用 / ${_formatGb(info.storageTotalBytes)}'
        : '—';

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          emphasized: true,
          padding: const EdgeInsets.all(16),
          hasBackdropArtwork: theme.hasWallpaper,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  OrchestellaIcon(
                    OrchestellaIconAssets.icSymMemory,
                    size: 18,
                    color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Semantics(
                      header: true,
                      child: Text(
                        '宿主硬件基线',
                        style: Theme.of(context).textTheme.titleSmall?.copyWith(
                          color: theme.text,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 12),
              LayoutBuilder(
                builder: (context, box) {
                  final useColumns = box.maxWidth >= 280;
                  final storageUsedRatio = info.storageTotalBytes > 0
                      ? ((info.storageTotalBytes - info.storageAvailBytes) /
                                info.storageTotalBytes)
                            .clamp(0.0, 1.0)
                      : 0.0;
                  final storageTile = Container(
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: theme.surfaceRaised,
                      borderRadius: BorderRadius.circular(14),
                      border: Border.all(color: theme.controlBorder),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Wrap(
                          alignment: WrapAlignment.spaceBetween,
                          spacing: 8,
                          children: [
                            Text(
                              '应用存储 · ${info.architecture} · ${info.pageSizeBytes ~/ 1024} KB 页',
                              style: Theme.of(context).textTheme.labelSmall
                                  ?.copyWith(color: theme.textDim),
                            ),
                            Text(
                              storageValue,
                              style: Theme.of(context).textTheme.labelLarge
                                  ?.copyWith(
                                    color: theme.text,
                                    fontWeight: FontWeight.w700,
                                  ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        ClipRRect(
                          borderRadius: BorderRadius.circular(4),
                          child: LinearProgressIndicator(
                            value: storageUsedRatio,
                            minHeight: 6,
                            semanticsLabel: '应用存储占用比例',
                            semanticsValue:
                                '${(storageUsedRatio * 100).round()}%',
                            backgroundColor: theme.surface,
                            color: theme.primary,
                          ),
                        ),
                      ],
                    ),
                  );
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      if (useColumns)
                        Row(
                          children: [
                            Expanded(
                              child: _MetricBadge(
                                label: '物理 CPU',
                                value: cpuValue,
                                sub: '推荐分配 ≤ ${info.recommendedCores} 核',
                              ),
                            ),
                            const SizedBox(width: 10),
                            Expanded(
                              child: _MetricBadge(
                                label: '宿主内存',
                                value: ramValue,
                                sub:
                                    '安全上限 ${(info.maxSafeRamMb / 1024).toStringAsFixed(1)} GB',
                              ),
                            ),
                          ],
                        )
                      else ...[
                        _MetricBadge(
                          label: '物理 CPU',
                          value: cpuValue,
                          sub: '推荐分配 ≤ ${info.recommendedCores} 核',
                        ),
                        const SizedBox(height: 8),
                        _MetricBadge(
                          label: '宿主内存',
                          value: ramValue,
                          sub:
                              '安全上限 ${(info.maxSafeRamMb / 1024).toStringAsFixed(1)} GB',
                        ),
                      ],
                      const SizedBox(height: 10),
                      storageTile,
                    ],
                  );
                },
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 6,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  Text(
                    '宿主内核：',
                    style: Theme.of(context).textTheme.bodySmall
                        ?.copyWith(color: theme.textDim),
                  ),
                  Text(
                    info.kernelVersion,
                    style: Theme.of(context).textTheme.bodySmall
                        ?.copyWith(color: theme.text, fontFamily: 'monospace'),
                  ),
                ],
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          hasBackdropArtwork: theme.hasWallpaper,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  OrchestellaIcon(
                    OrchestellaIconAssets.icOeEngine,
                    size: 18,
                    color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Semantics(
                      header: true,
                      child: Text(
                        '虚拟化与运行引擎能力矩阵',
                        style: Theme.of(context).textTheme.titleSmall?.copyWith(
                          color: theme.text,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              for (final engine in info.engines) ...[
                Container(
                  key: ValueKey('engine_matrix_${engine.engineId}'),
                  margin: const EdgeInsets.only(bottom: 8),
                  padding: const EdgeInsets.all(12),
                  decoration: BoxDecoration(
                    color: engine.recommended
                        ? theme.primaryContainer.withValues(alpha: 0.45)
                        : theme.surfaceRaised,
                    borderRadius: BorderRadius.circular(14),
                    border: Border.all(
                      color: engine.recommended
                          ? theme.primary.withValues(alpha: 0.45)
                          : theme.controlBorder,
                    ),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Wrap(
                        spacing: 8,
                        runSpacing: 4,
                        crossAxisAlignment: WrapCrossAlignment.center,
                        children: [
                          Text(
                            engine.title,
                            style: Theme.of(context).textTheme.labelLarge
                                ?.copyWith(
                                  color: theme.text,
                                  fontWeight: FontWeight.w700,
                                ),
                          ),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 8,
                              vertical: 2,
                            ),
                            decoration: BoxDecoration(
                              color: engine.available
                                  ? theme.primaryContainer
                                  : theme.surface,
                              borderRadius: BorderRadius.circular(8),
                            ),
                            child: Text(
                              engine.statusLabel,
                              style: Theme.of(context).textTheme.labelSmall
                                  ?.copyWith(
                                    color: engine.available
                                        ? theme.primaryOnContainer
                                        : theme.textDim,
                                    fontWeight: FontWeight.w700,
                                  ),
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 4),
                      Text(
                        engine.detail,
                        style: Theme.of(context).textTheme.bodySmall
                            ?.copyWith(color: theme.textDim),
                      ),
                    ],
                  ),
                ),
              ],
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildSshSection(OpticalThemeData theme) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          hasBackdropArtwork: theme.hasWallpaper,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  OrchestellaIcon(
                    OrchestellaIconAssets.icOeSsh,
                    size: 18,
                    color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Semantics(
                      header: true,
                      child: Text(
                        'SSH 连接配置（${_sshProfiles.length}）',
                        style: Theme.of(context).textTheme.titleSmall?.copyWith(
                          color: theme.text,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              if (_sshProfiles.isEmpty)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: Text(
                    '暂无已保存的 SSH 连接配置，可在下方添加本机回环或远程 Linux 主机。',
                    style: Theme.of(context).textTheme.bodySmall
                        ?.copyWith(color: theme.textDim),
                  ),
                )
              else
                for (final profile in _sshProfiles) ...[
                  Container(
                    key: ValueKey('ssh_profile_${profile.id}'),
                    margin: const EdgeInsets.only(bottom: 8),
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: theme.surfaceRaised,
                      borderRadius: BorderRadius.circular(14),
                      border: Border.all(color: theme.controlBorder),
                    ),
                    child: Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                profile.label,
                                style: Theme.of(context).textTheme.labelLarge
                                    ?.copyWith(color: theme.text),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                profile.cliCommand,
                                style: Theme.of(context).textTheme.bodySmall
                                    ?.copyWith(
                                      color: theme.primaryOnRaised,
                                      fontFamily: 'monospace',
                                    ),
                              ),
                            ],
                          ),
                        ),
                        SizedBox(
                          width: 48,
                          height: 48,
                          child: IconButton(
                            key: ValueKey('ssh_copy_${profile.id}'),
                            tooltip: '复制 SSH 命令',
                            onPressed: () {
                              Clipboard.setData(
                                ClipboardData(text: profile.cliCommand),
                              );
                              setState(() {
                                _feedback = '已复制：${profile.cliCommand}';
                                _feedbackError = false;
                              });
                            },
                            icon: OrchestellaIcon(
                              OrchestellaIconAssets.icSymContentCopy,
                              size: 17,
                              color: OpticalSurfaceCard.inkOnCard(
                                context,
                                theme.primary,
                              ),
                            ),
                          ),
                        ),
                        SizedBox(
                          width: 48,
                          height: 48,
                          child: IconButton(
                            key: ValueKey('ssh_delete_${profile.id}'),
                            tooltip: '删除配置',
                            onPressed: () async {
                              await widget.viewModel.deleteSshProfile(
                                profile.id,
                              );
                              await _loadData();
                            },
                            icon: OrchestellaIcon(
                              OrchestellaIconAssets.icSymDelete,
                              size: 17,
                              color: theme.statusError,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              const SizedBox(height: 10),
              LayoutBuilder(
                builder: (context, box) {
                  final compactScale =
                      box.maxWidth < 340 ||
                      MediaQuery.textScalerOf(context).scale(1.0) >= 1.5;
                  double fieldWidth(double preferred) =>
                      compactScale ? box.maxWidth : preferred.clamp(0.0, box.maxWidth);
                  return Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      SizedBox(
                        width: fieldWidth(170),
                        child: TextField(
                          key: const ValueKey('ssh_label_input'),
                          controller: _sshLabelCtrl,
                          decoration: const InputDecoration(
                            labelText: '名称（可选）',
                            border: OutlineInputBorder(),
                          ),
                        ),
                      ),
                      SizedBox(
                        width: fieldWidth(160),
                        child: TextField(
                          key: const ValueKey('ssh_host_input'),
                          controller: _sshHostCtrl,
                          decoration: const InputDecoration(
                            labelText: '主机',
                            border: OutlineInputBorder(),
                          ),
                        ),
                      ),
                      SizedBox(
                        width: fieldWidth(120),
                        child: TextField(
                          key: const ValueKey('ssh_port_input'),
                          controller: _sshPortCtrl,
                          keyboardType: TextInputType.number,
                          decoration: const InputDecoration(
                            labelText: '端口',
                            border: OutlineInputBorder(),
                          ),
                        ),
                      ),
                      SizedBox(
                        width: fieldWidth(140),
                        child: TextField(
                          key: const ValueKey('ssh_user_input'),
                          controller: _sshUserCtrl,
                          decoration: const InputDecoration(
                            labelText: '用户名',
                            border: OutlineInputBorder(),
                          ),
                        ),
                      ),
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: FilledButton(
                          key: const ValueKey('ssh_save_btn'),
                          onPressed: _addSshProfile,
                          style: FilledButton.styleFrom(
                            backgroundColor: theme.primary,
                            foregroundColor: theme.onPrimary,
                            shape: RoundedRectangleBorder(
                              borderRadius: BorderRadius.circular(12),
                            ),
                          ),
                          child: const Text('保存 SSH'),
                        ),
                      ),
                    ],
                  );
                },
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildPortsSection(
    OpticalThemeData theme,
    List<InstanceSummary> instances,
  ) {
    return OpticalSurfaceCard(
      padding: const EdgeInsets.all(16),
      hasBackdropArtwork: theme.hasWallpaper,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              OrchestellaIcon(
                OrchestellaIconAssets.icOePort,
                size: 18,
                color: OpticalSurfaceCard.inkOnCard(context, theme.primary),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Semantics(
                  header: true,
                  child: Text(
                    '实例端口转发管理',
                    style: Theme.of(context).textTheme.titleSmall
                        ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          if (instances.isNotEmpty) ...[
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final inst in instances)
                  _HardwareSectionPill(
                    key: ValueKey('pf_pick_instance_${inst.id}'),
                    label: inst.name,
                    selected: inst.id == _selectedInstanceId,
                    onTap: () {
                      setState(() => _selectedInstanceId = inst.id);
                      _loadData();
                    },
                  ),
              ],
            ),
            const SizedBox(height: 12),
          ],
          if (_portRules.isEmpty)
            Text(
              '当前实例暂无端口转发规则。',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            )
          else
            for (final rule in _portRules) ...[
              Container(
                key: ValueKey('hw_pf_rule_${rule.id}'),
                margin: const EdgeInsets.only(bottom: 8),
                padding: const EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 10,
                ),
                decoration: BoxDecoration(
                  color: theme.surfaceRaised,
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(color: theme.controlBorder),
                ),
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '127.0.0.1:${rule.hostPort} → ${rule.guestPort}/TCP',
                            style: Theme.of(context).textTheme.labelLarge
                                ?.copyWith(
                                  color: theme.text,
                                  fontFamily: 'monospace',
                                ),
                          ),
                          Text(
                            '${rule.description.isEmpty ? 'TCP 转发' : rule.description} · ${rule.statusLabel}',
                            style: Theme.of(context).textTheme.bodySmall
                                ?.copyWith(color: theme.textDim),
                          ),
                        ],
                      ),
                    ),
                    Semantics(
                      label: '启用或停用端口转发 ${rule.hostPort} 到 ${rule.guestPort}',
                      child: Switch(
                        value: rule.enabled,
                        onChanged: rule.canToggle && _selectedInstanceId != null
                            ? (v) async {
                                await widget.viewModel.togglePortForward(
                                  _selectedInstanceId!,
                                  rule.id,
                                  v,
                                );
                                await _loadData();
                              }
                            : null,
                      ),
                    ),
                    SizedBox(
                      width: 48,
                      height: 48,
                      child: IconButton(
                        tooltip: '删除转发规则',
                        onPressed: _selectedInstanceId == null
                            ? null
                            : () async {
                                await widget.viewModel.deletePortForward(
                                  _selectedInstanceId!,
                                  rule.id,
                                );
                                await _loadData();
                              },
                        icon: OrchestellaIcon(
                          OrchestellaIconAssets.icSymDelete,
                          size: 17,
                          color: theme.statusError,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ],
          const SizedBox(height: 10),
          LayoutBuilder(
            builder: (context, box) {
              final compactScale =
                  box.maxWidth < 340 ||
                  MediaQuery.textScalerOf(context).scale(1.0) >= 1.5;
              double fieldWidth(double preferred) =>
                  compactScale ? box.maxWidth : preferred.clamp(0.0, box.maxWidth);
              return Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  SizedBox(
                    width: fieldWidth(150),
                    child: TextField(
                      key: const ValueKey('hw_pf_host_input'),
                      controller: _pfHostCtrl,
                      keyboardType: TextInputType.number,
                      decoration: const InputDecoration(
                        labelText: '宿主端口 (1024+)',
                        border: OutlineInputBorder(),
                      ),
                    ),
                  ),
                  SizedBox(
                    width: fieldWidth(140),
                    child: TextField(
                      key: const ValueKey('hw_pf_guest_input'),
                      controller: _pfGuestCtrl,
                      keyboardType: TextInputType.number,
                      decoration: const InputDecoration(
                        labelText: 'Guest 端口',
                        border: OutlineInputBorder(),
                      ),
                    ),
                  ),
                  SizedBox(
                    width: fieldWidth(170),
                    child: TextField(
                      key: const ValueKey('hw_pf_desc_input'),
                      controller: _pfDescCtrl,
                      decoration: const InputDecoration(
                        labelText: '备注',
                        border: OutlineInputBorder(),
                      ),
                    ),
                  ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: FilledButton(
                      key: const ValueKey('hw_pf_add_btn'),
                      onPressed: _addPortForward,
                      style: FilledButton.styleFrom(
                        backgroundColor: theme.primary,
                        foregroundColor: theme.onPrimary,
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
                      ),
                      child: const Text('新增规则'),
                    ),
                  ),
                ],
              );
            },
          ),
        ],
      ),
    );
  }

  Widget _buildTuningSection(
    OpticalThemeData theme,
    List<InstanceSummary> instances,
  ) {
    if (instances.isEmpty) {
      return OpticalEmptyState(
        iconAsset: OrchestellaIconAssets.icSymTune,
        title: '暂无可调优实例',
        description: '创建实例后可在此快速进入硬件配额调优与原生本地文件编辑器。',
      );
    }
    return OpticalSurfaceCard(
      padding: const EdgeInsets.all(16),
      hasBackdropArtwork: theme.hasWallpaper,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Semantics(
            header: true,
            child: Text(
              'VM 硬件调优与原生本地编辑器',
              style: Theme.of(context).textTheme.titleSmall
                  ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
            ),
          ),
          const SizedBox(height: 6),
          Text(
            '修改 vCPU、内存或稀疏磁盘容量需实例处于关机态；原生本地文件编辑器保持 Kotlin 原生页直达。',
            style: Theme.of(context).textTheme.bodySmall
                ?.copyWith(color: theme.textDim),
          ),
          const SizedBox(height: 12),
          for (final inst in instances) ...[
            Container(
              margin: const EdgeInsets.only(bottom: 10),
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: theme.surfaceRaised,
                borderRadius: BorderRadius.circular(14),
                border: Border.all(color: theme.controlBorder),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      DistroEmblemBadge(
                        distroId: inst.distroId,
                        boxSize: 34,
                        iconSize: 18,
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              inst.name,
                              style: Theme.of(context).textTheme.labelLarge
                                  ?.copyWith(color: theme.text),
                            ),
                            Text(
                              '${inst.cpuCores} 核 · ${inst.ramMb} MB · ${inst.diskGb} GB · ${instanceStatusLabel(inst.status)}',
                              style: Theme.of(context).textTheme.bodySmall
                                  ?.copyWith(color: theme.textDim),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: FilledButton.icon(
                          key: ValueKey('tuning_open_detail_${inst.id}'),
                          onPressed: () =>
                              widget.viewModel.openInstanceDetail(inst.id),
                          style: FilledButton.styleFrom(
                            backgroundColor: theme.primary,
                            foregroundColor: theme.onPrimary,
                            shape: RoundedRectangleBorder(
                              borderRadius: BorderRadius.circular(12),
                            ),
                          ),
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icSymTune,
                            size: 16,
                            color: theme.onPrimary,
                          ),
                          label: const Text('调整硬件配额'),
                        ),
                      ),
                      ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 48),
                        child: OutlinedButton.icon(
                          key: ValueKey('tuning_open_editor_${inst.id}'),
                          onPressed: () async {
                            final res = await widget.viewModel.openLocalEditor(
                              inst.id,
                            );
                            if (mounted) {
                              setState(() {
                                _feedback = res.message ?? '已打开本地编辑器';
                                _feedbackError =
                                    res.status != CommandStatus.completed;
                              });
                            }
                          },
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icOeTools,
                            size: 16,
                            color: theme.text,
                          ),
                          label: Text(
                            '原生本地编辑器',
                            style: TextStyle(color: theme.text),
                          ),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }
}

class _HardwareSectionPill extends StatefulWidget {
  const _HardwareSectionPill({
    super.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final VoidCallback onTap;

  @override
  State<_HardwareSectionPill> createState() => _HardwareSectionPillState();
}

class _HardwareSectionPillState extends State<_HardwareSectionPill> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Semantics(
      button: true,
      selected: widget.selected,
      child: Material(
        color: widget.selected ? theme.primaryContainer : theme.surface,
        borderRadius: BorderRadius.circular(14),
        child: InkWell(
          borderRadius: BorderRadius.circular(14),
          onTap: widget.onTap,
          onFocusChange: (v) {
            if (_focused != v) setState(() => _focused = v);
          },
          focusColor: theme.focusRing.withValues(alpha: 0.14),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(14),
              border: Border.all(
                color: _focused
                    ? theme.focusRing
                    : widget.selected
                    ? theme.primary.withValues(alpha: 0.45)
                    : theme.controlBorder,
                width: _focused ? 2.0 : 1.0,
              ),
            ),
            child: Center(
              widthFactor: 1.0,
              child: Text(
                widget.label,
                style: Theme.of(context).textTheme.labelMedium?.copyWith(
                  color: widget.selected
                      ? theme.primaryOnContainer
                      : theme.textDim,
                  fontWeight: widget.selected
                      ? FontWeight.w700
                      : FontWeight.w500,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _MetricBadge extends StatelessWidget {
  const _MetricBadge({
    required this.label,
    required this.value,
    required this.sub,
  });

  final String label;
  final String value;
  final String sub;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Container(
      constraints: const BoxConstraints(minWidth: 140),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: theme.surfaceRaised,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: theme.controlBorder),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            label,
            style: Theme.of(context).textTheme.labelSmall
                ?.copyWith(color: theme.textDim),
          ),
          const SizedBox(height: 4),
          Text(
            value,
            style: Theme.of(context).textTheme.titleMedium
                ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 2),
          Text(
            sub,
            style: Theme.of(context).textTheme.labelSmall
                ?.copyWith(color: theme.primaryOnRaised),
          ),
        ],
      ),
    );
  }
}
