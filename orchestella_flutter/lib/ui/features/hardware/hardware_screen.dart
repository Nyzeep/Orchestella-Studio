import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/glass/traveling_glass_tabs.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/catalog_view.dart';
import '../shared/capacity_row.dart';
import '../shared/storage_distribution.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../instances/instance_catalog.dart';
import '../shared/section_masthead.dart';
import '../workstation/workstation_view_model.dart';
import 'lan_ssh_card.dart';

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
  int _dataRevision = 0;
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
  PortProtocolValue _pfProtocol = PortProtocolValue.tcp;
  String _pfBindAddress = '127.0.0.1';

  @override
  void initState() {
    super.initState();
    if (widget.viewModel.showConnections) _section = _HardwareSection.ssh;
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

  Future<void> _loadData({bool clearFeedback = false}) async {
    final revision = ++_dataRevision;
    setState(() {
      _loading = true;
      if (clearFeedback) _feedback = null;
    });
    try {
      final instances =
          widget.viewModel.snapshot?.instances ?? const <InstanceSummary>[];
      final targetId =
          _selectedInstanceId ??
          widget.viewModel.activeInstance?.id ??
          (instances.isNotEmpty ? instances.first.id : null);
      _selectedInstanceId = targetId;

      final (hostInfo, sshProfiles, portRules) = await (
        widget.viewModel.getHostHardwareInfo(),
        widget.viewModel.listSshProfiles(null),
        targetId != null
            ? widget.viewModel.listPortForwards(targetId)
            : Future<List<PortForwardRuleData>>.value(
                const <PortForwardRuleData>[],
              ),
      ).wait;
      if (!mounted || revision != _dataRevision) return;
      setState(() {
        _hostInfo = hostInfo;
        _sshProfiles = sshProfiles;
        _portRules = portRules;
        _loading = false;
      });
    } catch (e) {
      if (!mounted || revision != _dataRevision) return;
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
    final isLan = _pfBindAddress == '0.0.0.0';
    if (isLan) {
      final confirmed = await OpticalConfirmDialog.show(
        context,
        title: '确认开启局域网 0.0.0.0 暴露？',
        message:
            '绑定 0.0.0.0:${hostPort > 0 ? hostPort : '?'} (${_pfProtocol.name.toUpperCase()}) '
            '后，同一局域网下的任意设备均可直接访问该实例的 ${guestPort > 0 ? guestPort : '?'} 端口。\n\n'
            '仅在信任当前局域网且目标服务已做好认证时确认。',
        confirmLabel: '确认暴露到局域网',
        destructive: true,
      );
      if (!mounted || confirmed == null) return;
    }
    await _applyPortChange(
      widget.viewModel.addPortForward(
        instanceId: targetId,
        protocol: _pfProtocol,
        hostPort: hostPort,
        guestPort: guestPort,
        description: _pfDescCtrl.text.trim(),
        bindAddress: _pfBindAddress,
        allowLanExposure: isLan,
      ),
      adding: true,
    );
  }

  Future<void> _applyPortChange(
    Future<CommandResult> operation, {
    bool adding = false,
  }) async {
    // A later refresh, target change or action owns both the list and its banner.
    final revision = ++_dataRevision;
    setState(() => _feedback = null);
    final res = await operation;
    if (!mounted || revision != _dataRevision) return;
    final completed = res.status == CommandStatus.completed;
    if (_section == _HardwareSection.ports) {
      setState(() {
        _feedback = res.message ?? (completed ? '已处理端口转发规则' : '端口转发操作失败');
        _feedbackError = !completed;
      });
    }
    if (adding) {
      if (!completed) return;
      _pfHostCtrl.clear();
      _pfGuestCtrl.clear();
      _pfDescCtrl.clear();
    }
    await _loadData();
  }

  String _capacity(num amount) => '${amount.toStringAsFixed(1)} GB';

  String _hostPageSizeLabel(int bytes) {
    if (bytes <= 0) return '页大小未知';
    if (bytes % 1024 != 0) return '$bytes B 页';
    return '${bytes ~/ 1024} KB 页';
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
                    SectionMasthead(
                      title: '硬件与连接',
                      compact: widget.compact,
                      subtitle: _hostInfo == null
                          ? '宿主探测中…'
                          : '${_hostInfo!.architecture} · ${_hostPageSizeLabel(_hostInfo!.pageSizeBytes)}',
                      action: SizedBox(
                        width: 48,
                        height: 48,
                        child: IconButton(
                          key: const ValueKey('hardware_refresh_btn'),
                          tooltip: '刷新硬件与连接信息',
                          onPressed: () => _loadData(clearFeedback: true),
                          icon: OrchestellaIcon(
                            OrchestellaIconAssets.icOeRefresh,
                            size: 19,
                            color: theme.text,
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(height: 12),
                    KeyedSubtree(
                      key: const ValueKey('hardware_navigation_panel'),
                      child: CatalogFilterBar(
                        children: [
                          for (final tab in const [
                            (_HardwareSection.host, '宿主引擎', 'host'),
                            (_HardwareSection.ssh, 'SSH', 'ssh'),
                            (_HardwareSection.ports, '端口', 'ports'),
                            (_HardwareSection.tuning, '调优', 'tuning'),
                          ])
                            CatalogFilter(
                              key: ValueKey('hardware_tab_${tab.$3}'),
                              label: tab.$2,
                              selected: _section == tab.$1,
                              onTap: () => setState(() {
                                if (_section != tab.$1) _feedback = null;
                                _section = tab.$1;
                              }),
                            ),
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
                        child: Center(
                          child: prism.ActivityIndicator(semanticLabel: '加载中'),
                        ),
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

  Widget _diskQuotas(OpticalThemeData theme) {
    final allInstances = widget.viewModel.snapshot!.instances;
    final disks =
        allInstances.where((i) => i.diskGb > 0).toList()
          ..sort((a, b) => b.diskGb.compareTo(a.diskGb));
    final extras = disks.skip(3).fold<int>(0, (sum, disk) => sum + disk.diskGb);
    return Padding(
      padding: const EdgeInsets.fromLTRB(8, 16, 8, 4),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const OpticalSectionHeading(
            icon: Icons.storage_rounded,
            title: '虚拟磁盘配额',
          ),
          const SizedBox(height: 8),
          StorageDistribution(
            parts: [
              for (final disk in disks.take(3))
                (
                  label: disambiguatedInstanceLabel(disk, allInstances),
                  bytes: disk.diskGb << 30,
                ),
              if (extras > 0)
                (label: '其余 ${disks.length - 3} 个', bytes: extras << 30),
            ],
          ),
          const SizedBox(height: 4),
          Text(
            '按实例设置的容量上限统计，实际占用见实例详情。',
            style: Theme.of(context).textTheme.bodySmall
                ?.copyWith(color: theme.canvasInk(theme.textDim)),
          ),
        ],
      ),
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
    final hasCpu = info.totalCores > 0 && info.recommendedCores > 0;
    final memoryKnown = info.totalRamMb > 0 && info.availRamMb >= 0;
    final storageKnown =
        info.storageTotalBytes > 0 && info.storageAvailBytes >= 0;
    const gib = 1024 * 1024 * 1024;
    String summary(int available, int total, int divisor) =>
        '${(available / divisor).toStringAsFixed(1)} / ${_capacity(total / divisor)}';

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        RepaintBoundary(
          child: OpticalSurfaceCard(
            padding: const EdgeInsets.all(16),
            heroHighlight: true,
            hasBackdropArtwork: theme.hasWallpaper,
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                OpticalSectionHeading(
                  icon: Icons.memory_rounded,
                  title: '设备资源',
                  summary: '推荐 ${info.recommendedEngineLabel}',
                ),

                const SizedBox(height: 16),
                CapacityRow(
                  key: const ValueKey('hardware_cpu_recommended'),
                  asset: OrchestellaIconAssets.icSymBolt,
                  label: 'CPU 核心',
                  detail: hasCpu ? '建议分配' : '无建议',
                  value: hasCpu
                      ? '${info.recommendedCores} / ${info.totalCores} 核'
                      : info.totalCores > 0
                      ? '${info.totalCores} 核'
                      : '—',
                  units: info.totalCores > 0
                      ? UnitLightGrid.cores(
                          count: info.totalCores,
                          assigned: hasCpu ? info.recommendedCores : null,
                        )
                      : null,
                  semanticLabel: hasCpu
                      ? '物理 CPU 共 ${info.totalCores} 核，建议分配不超过 ${info.recommendedCores} 核'
                      : null,
                ),
                const SizedBox(height: 16),
                CapacityRow(
                  key: const ValueKey('hardware_ram_available'),
                  asset: OrchestellaIconAssets.icSymMemory,
                  label: '可用内存',
                  detail: memoryKnown
                      ? summary(info.availRamMb, info.totalRamMb, 1024)
                      : '未采样',
                  value: memoryKnown
                      ? '${(info.availRamMb * 100 / info.totalRamMb).round()}%'
                      : '—',
                  fraction: memoryKnown
                      ? info.availRamMb / info.totalRamMb
                      : null,
                ),
                const SizedBox(height: 16),
                CapacityRow(
                  key: const ValueKey('hardware_storage_available'),
                  asset: OrchestellaIconAssets.icSymHardDisk,
                  label: '可用存储',
                  detail: storageKnown
                      ? summary(
                          info.storageAvailBytes,
                          info.storageTotalBytes,
                          gib,
                        )
                      : '未采样',
                  value: storageKnown
                      ? '${(info.storageAvailBytes * 100 / info.storageTotalBytes).round()}%'
                      : '—',
                  fraction: storageKnown
                      ? info.storageAvailBytes / info.storageTotalBytes
                      : null,
                ),
                if (info.maxSafeRamMb > 0) ...[
                  const SizedBox(height: 12),
                  Text(
                    '内存分配安全上限 ${_capacity(info.maxSafeRamMb / 1024)}',
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                      color: OpticalSurfaceCard.inkOnCard(
                        context,
                        theme.textDim,
                      ),
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ],
                Divider(color: theme.divider, height: 16),
                OpticalDisclosure(
                  embedded: true,
                  icon: Icons.code_rounded,
                  title: '宿主内核',
                  detail: info.kernelVersion,
                ),
              ],
            ),
          ),
        ),
        if (widget.viewModel.snapshot?.instances.any((i) => i.diskGb > 0) ??
            false)
          RepaintBoundary(child: _diskQuotas(theme)),
        const SizedBox(height: 12),
        RepaintBoundary(
          child: OpticalSurfaceCard(
            flat: true,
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
                      color: OpticalSurfaceCard.inkOnCard(
                        context,
                        theme.primary,
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Semantics(
                        header: true,
                        child: Text(
                          '运行引擎',
                          style: Theme.of(context).textTheme.titleSmall
                              ?.copyWith(
                                color: theme.text,
                                fontWeight: FontWeight.w700,
                              ),
                        ),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                for (final engine in info.engines)
                  OpticalDisclosure(
                    key: ValueKey('engine_matrix_${engine.engineId}'),
                    embedded: true,
                    title: engine.title,
                    status: engine.recommended
                        ? '推荐  ·  ${engine.statusLabel}'
                        : engine.statusLabel,
                    detail: engine.detail,
                    initiallyOpen: false,
                    icon: engine.recommended
                        ? Icons.bolt_rounded
                        : engine.available
                        ? Icons.check_circle_outline_rounded
                        : Icons.remove_circle_outline_rounded,
                  ),
              ],
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildSshSection(OpticalThemeData theme) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        LanSshCard(
          instances: widget.viewModel.snapshot?.instances ?? const [],
          preferredId: _selectedInstanceId,
        ),
        const SizedBox(height: 12),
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
                    '尚未保存连接。添加本机或远程 Linux 主机即可。',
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
                  double fieldWidth(double preferred) => compactScale
                      ? box.maxWidth
                      : preferred.clamp(0.0, box.maxWidth);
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
          if (instances.isNotEmpty) ...[
            CatalogFilterBar(
              children: [
                for (final inst in instances)
                  CatalogFilter(
                    key: ValueKey('pf_pick_instance_${inst.id}'),
                    label: disambiguatedInstanceLabel(inst, instances),
                    selected: inst.id == _selectedInstanceId,
                    onTap: () {
                      setState(() {
                        _selectedInstanceId = inst.id;
                        _portRules = const [];
                      });
                      _loadData(clearFeedback: true);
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
                ),
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '${rule.bindAddress}:${rule.hostPort} → ${rule.guestPort}/${rule.protocol.name.toUpperCase()}',
                            style: Theme.of(context).textTheme.labelLarge
                                ?.copyWith(
                                  color: theme.text,
                                  fontFamily: 'monospace',
                                ),
                          ),
                          Text(
                            '${rule.description.isEmpty ? '${rule.protocol.name.toUpperCase()} 转发' : rule.description}'
                            '${rule.lanExposed || rule.bindAddress == '0.0.0.0' ? ' · 局域网暴露' : ''}'
                            ' · ${rule.statusLabel}',
                            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                              color: rule.lanExposed || rule.bindAddress == '0.0.0.0'
                                  ? theme.statusError
                                  : theme.textDim,
                            ),
                          ),
                        ],
                      ),
                    ),
                    Semantics(
                      label: '启用或停用端口转发 ${rule.hostPort} 到 ${rule.guestPort}',
                      child: prism.Switch(
                        value: rule.enabled,
                        onChanged:
                            rule.canToggle &&
                                rule.instanceId == _selectedInstanceId
                            ? (v) => _applyPortChange(
                                widget.viewModel.togglePortForward(
                                  rule.instanceId,
                                  rule.id,
                                  v,
                                ),
                              )
                            : null,
                      ),
                    ),
                    SizedBox(
                      width: 48,
                      height: 48,
                      child: IconButton(
                        tooltip: '删除转发规则',
                        onPressed: rule.instanceId != _selectedInstanceId
                            ? null
                            : () => _applyPortChange(
                                widget.viewModel.deletePortForward(
                                  rule.instanceId,
                                  rule.id,
                                ),
                              ),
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
          Wrap(
            spacing: 12,
            runSpacing: 8,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              GlassChoices<PortProtocolValue>(
                keyPrefix: 'hw_pf_protocol_',
                items: const [
                  (PortProtocolValue.tcp, 'TCP'),
                  (PortProtocolValue.udp, 'UDP'),
                ],
                value: _pfProtocol,
                onChanged: (next) => setState(() => _pfProtocol = next),
              ),
              GlassChoices<String>(
                keyPrefix: 'hw_pf_bind_',
                items: const [
                  ('127.0.0.1', '127.0.0.1 本机'),
                  ('0.0.0.0', '0.0.0.0 局域网'),
                ],
                value: _pfBindAddress == '0.0.0.0' ? '0.0.0.0' : '127.0.0.1',
                onChanged: (next) => setState(() => _pfBindAddress = next),
              ),
            ],
          ),
          if (_pfBindAddress == '0.0.0.0') ...[
            const SizedBox(height: 6),
            Text(
              '警告：0.0.0.0 将在添加前弹出二次安全确认，同一局域网设备将可访问该端口。',
              key: const ValueKey('hw_pf_lan_warning'),
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                color: theme.statusError,
              ),
            ),
          ],
          const SizedBox(height: 10),
          LayoutBuilder(
            builder: (context, box) {
              final compactScale =
                  box.maxWidth < 340 ||
                  MediaQuery.textScalerOf(context).scale(1.0) >= 1.5;
              double fieldWidth(double preferred) => compactScale
                  ? box.maxWidth
                  : preferred.clamp(0.0, box.maxWidth);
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
        description: '创建实例后即可调整配额、编辑本地文件。',
      );
    }
    return OpticalSurfaceCard(
      flat: true,
      padding: const EdgeInsets.symmetric(vertical: 12, horizontal: 4),
      hasBackdropArtwork: theme.hasWallpaper,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const OpticalSectionHeading(
            icon: Icons.tune_rounded,
            title: '硬件配额与文件',
          ),
          const SizedBox(height: 6),
          Text(
            '关闭实例后可调整处理器、内存和磁盘容量。',
            style: Theme.of(context).textTheme.bodySmall
                ?.copyWith(color: theme.textDim),
          ),
          const SizedBox(height: 12),
          for (final inst in instances) ...[
            Container(
              margin: const EdgeInsets.only(bottom: 10),
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: theme.surface,
                borderRadius: BorderRadius.circular(theme.cardCornerRadius),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      DistroEmblemBadge(
                        distroId: inst.distroId,
                        boxSize: 34,
                        iconSize: 28,
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              disambiguatedInstanceLabel(inst, instances),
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
