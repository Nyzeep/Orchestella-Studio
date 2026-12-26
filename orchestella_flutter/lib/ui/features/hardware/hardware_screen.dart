import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/services/secondary_page_service.dart';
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

/// Host telemetry, saved SSH profiles, port forwarding and quota shortcuts.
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

  SshProfileData? _editingSsh;
  final _sshForm = GlobalKey();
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

  String? _editingRuleId;
  String? _portError;
  final _portForm = GlobalKey();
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

  void _setSshDraft(SshProfileData? profile) {
    _editingSsh = profile;
    _sshLabelCtrl.text = profile?.label ?? '';
    _sshHostCtrl.text = profile?.host ?? '127.0.0.1';
    _sshPortCtrl.text = profile?.port.toString() ?? '2222';
    _sshUserCtrl.text = profile?.username ?? 'ubuntu';
  }

  Future<void> _openClient(SshProfileData profile) async {
    try {
      await secondaryPages.invokeMethod<void>('ssh.open', profile.id);
    } on Exception {
      if (!mounted || _section != _HardwareSection.ssh) return;
      setState(() {
        _feedback = '无法打开 SSH 客户端，请检查配置或复制命令。';
        _feedbackError = true;
      });
    }
  }

  Future<void> _deleteSsh(SshProfileData profile) async {
    final answer = await OpticalConfirmDialog.show(
      context,
      title: '删除 SSH 配置',
      message: '仅删除本机保存的「${profile.label}」，远端主机不受影响。',
      confirmLabel: '删除',
      destructive: true,
    );
    if (answer == null || !mounted) return;
    final result = await widget.viewModel.deleteSshProfile(profile.id);
    if (!mounted) return;
    setState(() {
      _feedback = result.message;
      _feedbackError = result.status != CommandStatus.completed;
      if (!_feedbackError && _editingSsh?.id == profile.id) _setSshDraft(null);
    });
    await _loadData();
  }

  Future<void> _addSshProfile() async {
    final editing = _editingSsh;
    final text = _sshPortCtrl.text.trim();
    final port = text.isEmpty ? 22 : int.tryParse(text) ?? -1;
    final host = _sshHostCtrl.text.trim().isEmpty
        ? '127.0.0.1'
        : _sshHostCtrl.text.trim();
    final user = _sshUserCtrl.text.trim().isEmpty
        ? 'root'
        : _sshUserCtrl.text.trim();
    final label = _sshLabelCtrl.text.trim().isEmpty
        ? '$user@$host'
        : _sshLabelCtrl.text.trim();
    final res = await widget.viewModel.saveSshProfile(
      SshProfileData(
        id: editing?.id ?? '',
        label: label,
        host: host,
        port: port,
        username: user,
        authMode: editing?.authMode ?? 'PASSWORD',
        instanceId: editing == null ? _selectedInstanceId : editing.instanceId,
        // Android constructs both from the validated, saved profile.
        cliCommand: '',
        uriString: '',
      ),
    );
    if (!mounted) return;
    setState(() {
      _feedback = res.message ?? '已更新 SSH 配置';
      _feedbackError = res.status != CommandStatus.completed;
    });
    if (res.status == CommandStatus.completed) {
      _setSshDraft(null);
      await _loadData();
    }
  }

  void _setRuleDraft(PortForwardRuleData? rule, {bool keepFeedback = false}) {
    _editingRuleId = rule?.id;
    _pfHostCtrl.text = rule?.hostPort.toString() ?? '';
    _pfGuestCtrl.text = rule?.guestPort.toString() ?? '';
    _pfDescCtrl.text = rule?.description ?? '';
    _pfProtocol = rule?.protocol ?? PortProtocolValue.tcp;
    _pfBindAddress = rule?.lanExposed == true || rule?.bindAddress == '0.0.0.0'
        ? '0.0.0.0'
        : '127.0.0.1';
    _portError = null;
    if (!keepFeedback) _feedback = null;
  }

  void _clearPortError() {
    _portError = null;
    _feedback = null;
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
      if (!mounted || confirmed == null || _selectedInstanceId != targetId) {
        return;
      }
    }
    await _applyPortChange(
      widget.viewModel.addPortForward(
        instanceId: targetId,
        ruleId: _editingRuleId,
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
    _portError = adding && !completed ? res.errorCode : null;
    if (_section == _HardwareSection.ports) {
      setState(() {
        _feedback = res.message ?? (completed ? '已处理端口转发规则' : '端口转发操作失败');
        _feedbackError = !completed;
      });
    }
    if (adding) {
      if (!completed) return;
      _setRuleDraft(null, keepFeedback: true);
    }
    await _loadData();
  }

  String _capacity(num amount) => '${amount.toStringAsFixed(1)} GiB';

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
                      subtitle: _loading ? '宿主探测中…' : null,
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
    final disks = allInstances.where((i) => i.diskGb > 0).toList()
      ..sort((a, b) => b.diskGb.compareTo(a.diskGb));
    final extras = disks.skip(3).fold<int>(0, (sum, disk) => sum + disk.diskGb);
    return OpticalSurfaceCard(
      flat: true,
      padding: const EdgeInsets.symmetric(horizontal: 12),
      child: ExpansionTile(
        key: const ValueKey('hardware_disk_quotas'),
        leading: Icon(Icons.storage_rounded, color: theme.text, size: 20),
        title: Text('虚拟磁盘配额', style: Theme.of(context).textTheme.titleSmall),
        tilePadding: const EdgeInsets.symmetric(horizontal: 4),
        childrenPadding: const EdgeInsets.only(bottom: 12),
        shape: const Border(),
        collapsedShape: const Border(),
        children: [
          StorageDistribution(
            onCard: true,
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
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
              color: OpticalSurfaceCard.inkOnCard(context, theme.textDim),
            ),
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
    final coresKnown = info.totalCores > 0 && info.totalCores <= 512;
    final hasCpu =
        coresKnown &&
        info.recommendedCores > 0 &&
        info.recommendedCores <= info.totalCores;
    final memoryKnown =
        info.totalRamMb > 0 &&
        info.availRamMb >= 0 &&
        info.availRamMb <= info.totalRamMb;
    final storageKnown =
        info.storageTotalBytes > 0 &&
        info.storageAvailBytes >= 0 &&
        info.storageAvailBytes <= info.storageTotalBytes;
    const gib = 1024 * 1024 * 1024;
    // Use the same rounded boundary as the home usage dial and breakdown.
    String availableShare(int available, int total) =>
        '${100 - ((total - available) / total * 100).round()}%';
    String summary(int available, int total, int divisor) =>
        '可用 ${_capacity(available / divisor)}\n总容量 ${_capacity(total / divisor)}';

    Widget resource({
      required String id,
      required String asset,
      required String title,
      required String details,
      required String value,
      UnitLightGrid? units,
      double? fraction,
    }) {
      void showDetails() {
        showOpticalDialog<void>(
          context: context,
          builder: (dialog) => prism.AlertDialog(
            title: title,
            actions: [
              prism.TextButton(
                key: const ValueKey('hardware_resource_close'),
                onPressed: () => Navigator.of(dialog).pop(),
                child: const Text('关闭'),
              ),
            ],
            // Prism already scrolls the body independently of the actions.
            child: Text(details, style: TextStyle(color: theme.text)),
          ),
        );
      }

      return Semantics(
        key: ValueKey('hardware_$id'),
        label: [title, if (value.isNotEmpty) value, details].join('，'),
        button: true,
        hint: '查看资源详情',
        onTap: showDetails,
        excludeSemantics: true,
        child: prism.PressSurface(
          shape: theme.roundedActionShape,
          fill: Colors.transparent,
          childFills: true,
          onPressed: showDetails,
          child: ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 48),
            child: Row(
              spacing: 8,
              children: [
                Expanded(
                  child: CapacityRow(
                    label: title,
                    asset: asset,
                    value: value,
                    units: units,
                    fraction: fraction,
                    detail: value == '—' ? '未采样' : '',
                  ),
                ),
                Icon(
                  Icons.chevron_right_rounded,
                  color: theme.textDim,
                  size: 18,
                ),
              ],
            ),
          ),
        ),
      );
    }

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
                resource(
                  id: 'cpu_recommended',
                  asset: OrchestellaIconAssets.icSymBolt,
                  title: 'CPU 核心',
                  value: coresKnown ? '' : '—',
                  units: coresKnown
                      ? UnitLightGrid.cores(
                          count: info.totalCores,
                          assigned: hasCpu ? info.recommendedCores : 0,
                        )
                      : null,
                  details: hasCpu
                      ? '宿主 CPU 共 ${info.totalCores} 核，建议分配不超过 ${info.recommendedCores} 核。\n亮格表示建议分配的核心，非实时负载。'
                      : coresKnown
                      ? '宿主共 ${info.totalCores} 核，暂无分配建议。'
                      : '未读取到 CPU 核心数，请刷新后重试。',
                ),
                const SizedBox(height: 8),
                resource(
                  id: 'ram_available',
                  asset: OrchestellaIconAssets.icSymMemory,
                  title: '可用内存',
                  details: [
                    if (memoryKnown)
                      summary(info.availRamMb, info.totalRamMb, 1024)
                    else
                      '未读取到可用内存，请刷新后重试。',
                    if (info.maxSafeRamMb > 0)
                      '内存分配安全上限 ${_capacity(info.maxSafeRamMb / 1024)}',
                  ].join('\n'),
                  value: memoryKnown
                      ? availableShare(info.availRamMb, info.totalRamMb)
                      : '—',
                  fraction: memoryKnown
                      ? info.availRamMb / info.totalRamMb
                      : null,
                ),
                const SizedBox(height: 8),
                resource(
                  id: 'storage_available',
                  asset: OrchestellaIconAssets.icSymHardDisk,
                  title: '可用存储',
                  details: storageKnown
                      ? summary(
                          info.storageAvailBytes,
                          info.storageTotalBytes,
                          gib,
                        )
                      : '未读取到可用存储，请刷新后重试。',
                  value: storageKnown
                      ? availableShare(info.storageAvailBytes, info.storageTotalBytes)
                      : '—',
                  fraction: storageKnown
                      ? info.storageAvailBytes / info.storageTotalBytes
                      : null,
                ),
                Divider(color: theme.divider, height: 16),
                OpticalDisclosure(
                  embedded: true,
                  icon: Icons.code_rounded,
                  key: const ValueKey('hardware_host_info'),
                  title: '架构与内核',
                  detail:
                      '${info.architecture} · ${_hostPageSizeLabel(info.pageSizeBytes)}\n${info.kernelVersion}',
                ),
              ],
            ),
          ),
        ),
        if (widget.viewModel.snapshot?.instances.any((i) => i.diskGb > 0) ??
            false) ...[
          const SizedBox(height: 12),
          RepaintBoundary(child: _diskQuotas(theme)),
        ],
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
                                profile.cliCommand.isEmpty
                                    ? '请检查主机和用户名'
                                    : profile.cliCommand,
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
                            onPressed: profile.cliCommand.isEmpty
                                ? null
                                : () {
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
                            onPressed: () => _deleteSsh(profile),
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
                  Wrap(
                    spacing: 8,
                    children: [
                      TextButton(
                        key: ValueKey('ssh_edit_${profile.id}'),
                        onPressed: () {
                          setState(() => _setSshDraft(profile));
                          Scrollable.ensureVisible(_sshForm.currentContext!);
                        },
                        child: const Text('编辑配置'),
                      ),
                      TextButton(
                        key: ValueKey('ssh_open_${profile.id}'),
                        onPressed: profile.uriString.isEmpty
                            ? null
                            : () => _openClient(profile),
                        child: const Text('用 SSH 客户端打开'),
                      ),
                    ],
                  ),
                ],
              const SizedBox(height: 10),
              LayoutBuilder(
                key: _sshForm,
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
                          child: Text(_editingSsh == null ? '保存 SSH' : '保存修改'),
                        ),
                      ),
                      if (_editingSsh != null)
                        TextButton(
                          onPressed: () => setState(() => _setSshDraft(null)),
                          child: const Text('取消编辑'),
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
                        if (inst.id != _selectedInstanceId) _setRuleDraft(null);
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
                            style: Theme.of(context).textTheme.bodySmall
                                ?.copyWith(
                                  color: rule.lanExposed || rule.bindAddress == '0.0.0.0'
                                      ? theme.statusError
                                      : theme.textDim,
                                ),
                          ),
                          TextButton(
                            key: ValueKey('hw_pf_edit_${rule.id}'),
                            onPressed: rule.instanceId != _selectedInstanceId
                                ? null
                                : () {
                                    setState(() => _setRuleDraft(rule));
                                    Scrollable.ensureVisible(
                                      _portForm.currentContext!,
                                    );
                                  },
                            child: const Text('编辑规则'),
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
            key: _portForm,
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
                onChanged: (next) => setState(() {
                  _pfProtocol = next;
                  _clearPortError();
                }),
              ),
              GlassChoices<String>(
                keyPrefix: 'hw_pf_bind_',
                items: const [
                  ('127.0.0.1', '127.0.0.1 本机'),
                  ('0.0.0.0', '0.0.0.0 局域网'),
                ],
                value: _pfBindAddress == '0.0.0.0' ? '0.0.0.0' : '127.0.0.1',
                onChanged: (next) => setState(() {
                  _pfBindAddress = next;
                  _clearPortError();
                }),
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
                      onChanged: (_) => setState(_clearPortError),
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                        labelText: '宿主端口 (1024+)',
                        border: const OutlineInputBorder(),
                        errorText: switch (_portError) {
                          'INVALID_HOST_PORT' => '范围 1024–65535',
                          'CONFLICT_HOST_PORT' => '端口已占用',
                          'RESERVED_HOST_PORT' => '编译通道保留端口',
                          'RETARGET_UNSUPPORTED' => '请更换宿主端口',
                          _ => null,
                        },
                      ),
                    ),
                  ),
                  SizedBox(
                    width: fieldWidth(140),
                    child: TextField(
                      key: const ValueKey('hw_pf_guest_input'),
                      controller: _pfGuestCtrl,
                      onChanged: (_) => setState(_clearPortError),
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                        labelText: 'Guest 端口',
                        border: const OutlineInputBorder(),
                        errorText: _portError == 'INVALID_GUEST_PORT'
                            ? '范围 1–65535'
                            : null,
                      ),
                    ),
                  ),
                  SizedBox(
                    width: fieldWidth(170),
                    child: TextField(
                      key: const ValueKey('hw_pf_desc_input'),
                      controller: _pfDescCtrl,
                      onChanged: (_) => setState(_clearPortError),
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
                      child: Text(_editingRuleId == null ? '新增规则' : '保存修改'),
                    ),
                  ),
                  if (_editingRuleId != null)
                    TextButton(
                      key: const ValueKey('hw_pf_cancel_edit'),
                      onPressed: () => setState(() => _setRuleDraft(null)),
                      child: const Text('取消编辑'),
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
