import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/repositories/workspace_repository.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/icons/orchestella_icon_assets.g.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/motion/contour_sweep_arc.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

/// Phase 2 Stage 2B — 4-Step Instance Creation Wizard replacing legacy Compose Wizard:
/// Step 1: Distro & Mirror Source (offline local rootfs priority + custom SAF import)
/// Step 2: Engine & Hardware Quota (UML/QEMU + presets + sliders capped by host limits)
/// Step 3: Instance Identity & Session Policy (hostname, defaultUser, password/SSH, headless note)
/// Step 4: Summary Review & Real Creation with [ContourSweepArc] waiting state & structured retry.
class CreateInstanceWizardScreen extends StatefulWidget {
  const CreateInstanceWizardScreen({
    super.key,
    required this.viewModel,
    required this.onClose,
    this.initialDistroId,
  });

  final WorkstationViewModel viewModel;
  final VoidCallback onClose;
  final String? initialDistroId;

  @override
  State<CreateInstanceWizardScreen> createState() =>
      _CreateInstanceWizardScreenState();
}

class _CreateInstanceWizardScreenState
    extends State<CreateInstanceWizardScreen> {
  int _step = 0; // 0..3
  bool _loading = true;
  List<DistroCatalogEntryData> _catalog = const <DistroCatalogEntryData>[];
  HostHardwareInfoData? _hostInfo;

  // Step 1
  String _selectedDistroId = 'ubuntu';
  String _mirrorSource = 'MULTI_TIER';
  bool _useLocalRootfs = true;
  String? _customRootfsUri;

  // Step 2
  String _engineId = 'uml';
  int _cpuCores = 2;
  int _ramMb = 2048;
  int _diskGb = 12;

  // Step 3
  final TextEditingController _hostnameCtrl = TextEditingController(
    text: 'ubuntu-lab',
  );
  final TextEditingController _userCtrl = TextEditingController(text: 'ubuntu');
  final TextEditingController _passwordCtrl = TextEditingController();
  final TextEditingController _sshPortCtrl = TextEditingController(
    text: '2224',
  );
  bool _enableSshForward = true;
  bool _autoUpdateOnFirstBoot = false;

  // Step 4 execution state
  CommandFeedbackPhase _createPhase = CommandFeedbackPhase.idle;
  String? _errorMessage;
  String? _errorCode;
  int _submitSeq = 0;

  @override
  void initState() {
    super.initState();
    _loadInitial();
  }

  @override
  void dispose() {
    _hostnameCtrl.dispose();
    _userCtrl.dispose();
    _passwordCtrl.dispose();
    _sshPortCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadInitial() async {
    try {
      final results = await Future.wait([
        widget.viewModel.listDistroCatalog(),
        widget.viewModel.getHostHardwareInfo(),
      ]);
      if (!mounted) return;
      final catalog = results[0] as List<DistroCatalogEntryData>;
      final hostInfo = results[1] as HostHardwareInfoData;
      final initialId = widget.initialDistroId;
      DistroCatalogEntryData? chosen;
      if (initialId != null) {
        chosen = catalog.where((e) => e.id == initialId).firstOrNull;
      }
      chosen ??= catalog.isNotEmpty ? catalog.first : null;
      setState(() {
        _catalog = catalog;
        _hostInfo = hostInfo;
        if (chosen != null) {
          _applyDistroSelection(chosen);
        }
        _cpuCores = hostInfo.recommendedCores.clamp(1, 4);
        _ramMb = hostInfo.recommendedRamMb.clamp(512, 4096);
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _errorMessage = '初始化创建向导失败：$e';
      });
    }
  }

  void _applyDistroSelection(DistroCatalogEntryData entry) {
    _selectedDistroId = entry.id;
    _useLocalRootfs = entry.localAssetReady;
    _engineId = entry.recommendedEngine;
    _hostnameCtrl.text = '${entry.id}-workstation';
    _userCtrl.text = entry.id == 'alpine' ? 'alpine' : entry.id;
  }

  DistroCatalogEntryData? get _selectedDistro =>
      _catalog.where((e) => e.id == _selectedDistroId).firstOrNull;

  String? _validateCurrentStep() {
    if (_step == 0) {
      if (_catalog.isNotEmpty && _selectedDistro == null) {
        return '请先选择一个 Linux 发行版';
      }
      return null;
    }
    if (_step == 1) {
      final maxCores = (_hostInfo?.totalCores ?? 8).clamp(1, 8);
      final maxSafeRam = (_hostInfo?.maxSafeRamMb ?? 8192).clamp(512, 16384);
      if (_cpuCores < 1 || _cpuCores > maxCores) {
        return 'vCPU 核数须在 1 到 $maxCores 之间';
      }
      if (_ramMb < 512 || _ramMb > maxSafeRam) {
        return '内存配额须在 512 MB 到 $maxSafeRam MB 安全上限之间';
      }
      if (_diskGb < 2 || _diskGb > 64) {
        return '磁盘容量须在 2 GB 到 64 GB 之间';
      }
      return null;
    }
    if (_step == 2) {
      final host = _hostnameCtrl.text.trim();
      final user = _userCtrl.text.trim();
      if (!RegExp(r'^[a-zA-Z0-9][a-zA-Z0-9-]{0,62}$').hasMatch(host)) {
        return '主机名仅支持字母、数字与连字符，且不能以连字符开头';
      }
      if (!RegExp(r'^[a-z_][a-z0-9_-]{1,31}$').hasMatch(user)) {
        return '用户名须以小写字母或下划线开头，长度 2-32 位';
      }
      if (_enableSshForward) {
        final p = int.tryParse(_sshPortCtrl.text.trim()) ?? -1;
        if (p < 1024 || p > 65535) {
          return 'SSH 转发宿主端口须在 1024 到 65535 之间';
        }
      }
      return null;
    }
    return null;
  }

  void _nextStep() {
    final err = _validateCurrentStep();
    if (err != null) {
      setState(() {
        _errorMessage = err;
        _errorCode = 'VALIDATION_ERROR';
      });
      return;
    }
    setState(() {
      _errorMessage = null;
      _errorCode = null;
      if (_step < 3) _step++;
    });
  }

  void _prevStep() {
    if (_createPhase == CommandFeedbackPhase.pending) return;
    setState(() {
      _errorMessage = null;
      _errorCode = null;
      if (_step > 0) {
        _step--;
      } else {
        widget.onClose();
      }
    });
  }

  Future<void> _submitCreate() async {
    if (_createPhase == CommandFeedbackPhase.pending) return;
    setState(() {
      _createPhase = CommandFeedbackPhase.pending;
      _errorMessage = null;
      _errorCode = null;
    });
    final sshPort = int.tryParse(_sshPortCtrl.text.trim()) ?? 2224;
    final res = await widget.viewModel.createInstance(
      CreateInstanceRequestData(
        requestId: 'wizard-create-${++_submitSeq}-$_selectedDistroId',
        distroId: _selectedDistroId,
        engineId: _engineId,
        mirrorSource: _mirrorSource,
        useLocalRootfs: _useLocalRootfs,
        customRootfsUri: _customRootfsUri,
        cpuCores: _cpuCores,
        ramMb: _ramMb,
        diskGb: _diskGb,
        hostname: _hostnameCtrl.text.trim(),
        defaultUser: _userCtrl.text.trim(),
        password: _passwordCtrl.text,
        enableSshForward: _enableSshForward,
        sshHostPort: sshPort,
        autoUpdateOnFirstBoot: _autoUpdateOnFirstBoot,
      ),
    );
    if (!mounted) return;
    if (res.status == CommandStatus.completed) {
      setState(() {
        _createPhase = CommandFeedbackPhase.success;
      });
      if (res.createdInstanceId != null) {
        await widget.viewModel.selectInstance(res.createdInstanceId!);
      }
      if (!mounted) return;
      widget.viewModel.selectTab('workstation');
      widget.onClose();
    } else {
      setState(() {
        _createPhase = CommandFeedbackPhase.failure;
        _errorCode = res.errorCode;
        _errorMessage = res.message;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    const stepLabels = ['1. 发行版与源', '2. 引擎与配额', '3. 身份与策略', '4. 摘要与创建'];

    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _prevStep();
      },
      child: Stack(
        fit: StackFit.expand,
        children: [
          OpticalWorkbenchBackdrop(mode: widget.viewModel.backdropMode),
          SafeArea(
            child: LayoutBuilder(
              builder: (context, constraints) {
                final isShort = constraints.maxHeight <= 440;
                return Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Padding(
                      padding: EdgeInsets.fromLTRB(
                        8,
                        isShort ? 4 : 8,
                        12,
                        isShort ? 4 : 6,
                      ),
                      child: Row(
                        children: [
                          SizedBox(
                            width: 48,
                            height: 48,
                            child: IconButton(
                              key: const ValueKey('wizard_back_btn'),
                              tooltip: _step == 0 ? '关闭向导' : '上一步',
                              onPressed: _prevStep,
                              icon: Icon(
                                Icons.arrow_back_rounded,
                                color: theme.text,
                              ),
                            ),
                          ),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  '创建 Linux 实例（${_step + 1}/4）',
                                  style: Theme.of(context).textTheme.titleMedium
                                      ?.copyWith(
                                        color: theme.text,
                                        fontWeight: FontWeight.w700,
                                      ),
                                ),
                                Text(
                                  stepLabels[_step],
                                  style: Theme.of(context).textTheme.bodySmall
                                      ?.copyWith(color: theme.primary),
                                ),
                              ],
                            ),
                          ),
                          SizedBox(
                            width: 48,
                            height: 48,
                            child: IconButton(
                              key: const ValueKey('wizard_close_btn'),
                              tooltip: '退出向导',
                              onPressed: widget.onClose,
                              icon: Icon(
                                Icons.close_rounded,
                                color: theme.textDim,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 16),
                      child: Row(
                        children: [
                          for (var i = 0; i < 4; i++) ...[
                            Expanded(
                              child: Container(
                                height: 4,
                                decoration: BoxDecoration(
                                  color: i <= _step
                                      ? theme.primary
                                      : theme.surfaceRaised,
                                  borderRadius: BorderRadius.circular(2),
                                ),
                              ),
                            ),
                            if (i < 3) const SizedBox(width: 6),
                          ],
                        ],
                      ),
                    ),
                    const SizedBox(height: 8),
                    Expanded(
                      child: _loading
                          ? const Center(child: CircularProgressIndicator())
                          : SingleChildScrollView(
                              key: const ValueKey('wizard_scroll_view'),
                              padding: const EdgeInsets.fromLTRB(16, 4, 16, 16),
                              child: Center(
                                child: ConstrainedBox(
                                  constraints: const BoxConstraints(
                                    maxWidth: 840,
                                  ),
                                  child: Column(
                                    crossAxisAlignment:
                                        CrossAxisAlignment.stretch,
                                    children: [
                                      if (_errorMessage != null) ...[
                                        OpticalErrorBanner(
                                          key: const ValueKey(
                                            'wizard_error_banner',
                                          ),
                                          message: _errorMessage!,
                                          errorCode: _errorCode,
                                          onDismiss: () => setState(() {
                                            _errorMessage = null;
                                            _errorCode = null;
                                          }),
                                        ),
                                        const SizedBox(height: 10),
                                      ],
                                      switch (_step) {
                                        0 => _buildStep1Distro(theme),
                                        1 => _buildStep2Hardware(theme),
                                        2 => _buildStep3Identity(theme),
                                        _ => _buildStep4Summary(theme),
                                      },
                                    ],
                                  ),
                                ),
                              ),
                            ),
                    ),
                    Container(
                      padding: EdgeInsets.fromLTRB(
                        16,
                        isShort ? 6 : 10,
                        16,
                        isShort ? 6 : 12,
                      ),
                      decoration: BoxDecoration(
                        color: theme.surface,
                        border: Border(top: BorderSide(color: theme.rimBorder)),
                      ),
                      child: Center(
                        child: ConstrainedBox(
                          constraints: const BoxConstraints(maxWidth: 840),
                          child: Row(
                            children: [
                              if (_step > 0) ...[
                                ConstrainedBox(
                                  constraints: const BoxConstraints(
                                    minHeight: 48,
                                    minWidth: 96,
                                  ),
                                  child: OutlinedButton(
                                    key: const ValueKey('wizard_prev_btn'),
                                    onPressed:
                                        _createPhase ==
                                            CommandFeedbackPhase.pending
                                        ? null
                                        : _prevStep,
                                    child: Text(
                                      '上一步',
                                      style: TextStyle(color: theme.text),
                                    ),
                                  ),
                                ),
                                const SizedBox(width: 12),
                              ],
                              Expanded(
                                child: _step < 3
                                    ? ConstrainedBox(
                                        constraints: const BoxConstraints(
                                          minHeight: 48,
                                        ),
                                        child: FilledButton(
                                          key: const ValueKey(
                                            'wizard_next_btn',
                                          ),
                                          onPressed: _nextStep,
                                          style: FilledButton.styleFrom(
                                            backgroundColor: theme.primary,
                                            foregroundColor: theme.onPrimary,
                                            shape: RoundedRectangleBorder(
                                              borderRadius:
                                                  BorderRadius.circular(14),
                                            ),
                                          ),
                                          child: Text(
                                            '下一步：${stepLabels[_step + 1].substring(3)}',
                                          ),
                                        ),
                                      )
                                    : ContourSweepArc(
                                        phase: _createPhase,
                                        arcColor: theme.accent,
                                        successColor: theme.statusRunning,
                                        errorColor: theme.statusError,
                                        borderRadius: 14,
                                        reduceMotion:
                                            widget.viewModel.reduceMotion,
                                        child: ConstrainedBox(
                                          constraints: const BoxConstraints(
                                            minHeight: 48,
                                          ),
                                          child: FilledButton(
                                            key: const ValueKey(
                                              'wizard_submit_btn',
                                            ),
                                            onPressed:
                                                _createPhase ==
                                                    CommandFeedbackPhase.pending
                                                ? null
                                                : _submitCreate,
                                            style: FilledButton.styleFrom(
                                              backgroundColor: theme.primary,
                                              foregroundColor: theme.onPrimary,
                                              shape: RoundedRectangleBorder(
                                                borderRadius:
                                                    BorderRadius.circular(14),
                                              ),
                                            ),
                                            child: Text(
                                              _createPhase ==
                                                      CommandFeedbackPhase
                                                          .pending
                                                  ? '正在校验并装配根文件系统…'
                                                  : _createPhase ==
                                                        CommandFeedbackPhase
                                                            .failure
                                                  ? '重试创建实例'
                                                  : '确认并创建实例',
                                            ),
                                          ),
                                        ),
                                      ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ],
                );
              },
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildStep1Distro(OpticalThemeData theme) {
    final chosen = _selectedDistro;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '选择发行版',
                style: Theme.of(context).textTheme.titleSmall
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final entry in _catalog)
                    Material(
                      color: entry.id == _selectedDistroId
                          ? theme.primaryContainer
                          : theme.surfaceRaised,
                      borderRadius: BorderRadius.circular(14),
                      child: InkWell(
                        key: ValueKey('wizard_distro_${entry.id}'),
                        borderRadius: BorderRadius.circular(14),
                        onTap: () =>
                            setState(() => _applyDistroSelection(entry)),
                        child: Container(
                          constraints: const BoxConstraints(minHeight: 48),
                          padding: const EdgeInsets.symmetric(
                            horizontal: 12,
                            vertical: 8,
                          ),
                          decoration: BoxDecoration(
                            borderRadius: BorderRadius.circular(14),
                            border: Border.all(
                              color: entry.id == _selectedDistroId
                                  ? theme.primary
                                  : theme.rimBorder,
                            ),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              DistroIcon(distroId: entry.id, size: 18),
                              const SizedBox(width: 8),
                              Text(
                                '${entry.displayName} ${entry.version}',
                                style: Theme.of(context).textTheme.labelMedium
                                    ?.copyWith(
                                      color: entry.id == _selectedDistroId
                                          ? theme.primary
                                          : theme.text,
                                      fontWeight: entry.id == _selectedDistroId
                                          ? FontWeight.w700
                                          : FontWeight.w500,
                                    ),
                              ),
                              if (entry.localAssetReady) ...[
                                const SizedBox(width: 6),
                                Icon(
                                  Icons.offline_pin_rounded,
                                  size: 15,
                                  color: theme.primary,
                                ),
                              ],
                            ],
                          ),
                        ),
                      ),
                    ),
                ],
              ),
              if (chosen != null) ...[
                const SizedBox(height: 10),
                Text(
                  chosen.localAssetSummary,
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.primary),
                ),
              ],
            ],
          ),
        ),
        const SizedBox(height: 12),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '镜像源与本地离线资产复用',
                style: Theme.of(context).textTheme.titleSmall
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 8),
              SwitchListTile(
                key: const ValueKey('wizard_local_rootfs_switch'),
                contentPadding: EdgeInsets.zero,
                title: Text(
                  '优先复用本机已校验离线根盘',
                  style: Theme.of(context).textTheme.bodyMedium
                      ?.copyWith(color: theme.text),
                ),
                subtitle: Text(
                  '检测到本地缓存时直接装配，避免重复下载。',
                  style: Theme.of(context).textTheme.bodySmall
                      ?.copyWith(color: theme.textDim),
                ),
                value: _useLocalRootfs,
                onChanged: (v) => setState(() => _useLocalRootfs = v),
              ),
              const SizedBox(height: 6),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final m in const [
                    ('MULTI_TIER', '多级自动优选'),
                    ('TUNA', '清华 TUNA'),
                    ('USTC', '中科大 USTC'),
                    ('ALIYUN', '阿里云镜像'),
                  ])
                    ChoiceChip(
                      key: ValueKey('wizard_mirror_${m.$1}'),
                      label: Text(m.$2),
                      selected: _mirrorSource == m.$1,
                      onSelected: (_) => setState(() => _mirrorSource = m.$1),
                    ),
                ],
              ),
              const SizedBox(height: 12),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: OutlinedButton.icon(
                      key: const ValueKey('wizard_pick_custom_rootfs_btn'),
                      onPressed: () async {
                        final res = await widget.viewModel.pickCustomRootfs();
                        if (!mounted) return;
                        if (res.status == CommandStatus.completed &&
                            res.message != null &&
                            res.message!.startsWith('content://')) {
                          setState(() => _customRootfsUri = res.message);
                        }
                      },
                      icon: OrchestellaIcon(
                        OrchestellaIconAssets.icOeImport,
                        size: 16,
                        color: theme.primary,
                      ),
                      label: Text(
                        _customRootfsUri == null
                            ? '导入自定义本地 Rootfs (SAF)'
                            : '已选择自定义 Rootfs',
                        style: TextStyle(color: theme.text),
                      ),
                    ),
                  ),
                  if (_customRootfsUri != null)
                    TextButton(
                      onPressed: () => setState(() => _customRootfsUri = null),
                      child: Text(
                        '清除自定义文件',
                        style: TextStyle(color: theme.statusError),
                      ),
                    ),
                ],
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildStep2Hardware(OpticalThemeData theme) {
    final maxCores = (_hostInfo?.totalCores ?? 8).clamp(1, 8);
    final maxSafeRam = (_hostInfo?.maxSafeRamMb ?? 8192).clamp(1024, 16384);
    final supportsUml = _selectedDistro?.supportsUml ?? true;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '选择运行引擎',
                style: Theme.of(context).textTheme.titleSmall
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  ChoiceChip(
                    key: const ValueKey('wizard_engine_uml'),
                    label: Text(supportsUml ? 'UML 快速档（推荐）' : 'UML（当前发行版不支持）'),
                    selected: _engineId == 'uml',
                    onSelected: supportsUml
                        ? (_) => setState(() => _engineId = 'uml')
                        : null,
                  ),
                  ChoiceChip(
                    key: const ValueKey('wizard_engine_qemu'),
                    label: const Text('QEMU TCG 兼容引擎'),
                    selected: _engineId == 'qemu',
                    onSelected: (_) => setState(() => _engineId = 'qemu'),
                  ),
                ],
              ),
              const SizedBox(height: 12),
              Text(
                '配额预设档位',
                style: Theme.of(context).textTheme.labelMedium?.copyWith(
                  color: theme.textDim,
                  fontWeight: FontWeight.w600,
                ),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final preset in [
                    ('轻量 (2C/1G/8G)', 2, 1024, 8),
                    ('均衡 (4C/2G/16G)', 4, 2048, 16),
                    ('开发 (6C/4G/24G)', 6, 4096, 24),
                  ])
                    ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 48),
                      child: OutlinedButton(
                        key: ValueKey('wizard_preset_${preset.$2}c'),
                        onPressed: () => setState(() {
                          _cpuCores = preset.$2.clamp(1, maxCores);
                          _ramMb = preset.$3.clamp(512, maxSafeRam);
                          _diskGb = preset.$4;
                        }),
                        child: Text(
                          preset.$1,
                          style: TextStyle(color: theme.text),
                        ),
                      ),
                    ),
                ],
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        OpticalSurfaceCard(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text(
                '细粒度硬件配额（受宿主安全上限约束）',
                style: Theme.of(context).textTheme.titleSmall
                    ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 10),
              Text(
                'vCPU：$_cpuCores 核 / 宿主 $maxCores 核',
                style: Theme.of(context).textTheme.labelMedium
                    ?.copyWith(color: theme.text),
              ),
              Slider(
                key: const ValueKey('wizard_cpu_slider'),
                value: _cpuCores.toDouble().clamp(1, maxCores.toDouble()),
                min: 1,
                max: maxCores.toDouble(),
                divisions: (maxCores - 1).clamp(1, 7),
                onChanged: (v) => setState(() => _cpuCores = v.round()),
              ),
              Text(
                '内存：$_ramMb MB / 安全上限 $maxSafeRam MB',
                style: Theme.of(context).textTheme.labelMedium
                    ?.copyWith(color: theme.text),
              ),
              Slider(
                key: const ValueKey('wizard_ram_slider'),
                value: _ramMb.toDouble().clamp(512, maxSafeRam.toDouble()),
                min: 512,
                max: maxSafeRam.toDouble(),
                divisions: ((maxSafeRam - 512) ~/ 256).clamp(1, 40),
                onChanged: (v) =>
                    setState(() => _ramMb = (v / 256).round() * 256),
              ),
              Text(
                '稀疏根磁盘：$_diskGb GB',
                style: Theme.of(context).textTheme.labelMedium
                    ?.copyWith(color: theme.text),
              ),
              Slider(
                key: const ValueKey('wizard_disk_slider'),
                value: _diskGb.toDouble().clamp(4, 64),
                min: 4,
                max: 64,
                divisions: 30,
                onChanged: (v) => setState(() => _diskGb = v.round()),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildStep3Identity(OpticalThemeData theme) {
    return OpticalSurfaceCard(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            '实例身份与会话策略',
            style: Theme.of(context).textTheme.titleSmall
                ?.copyWith(color: theme.text, fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 12),
          TextField(
            key: const ValueKey('wizard_hostname_field'),
            controller: _hostnameCtrl,
            decoration: const InputDecoration(
              labelText: '主机名 (Hostname)',
              border: OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 10),
          TextField(
            key: const ValueKey('wizard_user_field'),
            controller: _userCtrl,
            decoration: const InputDecoration(
              labelText: '默认登录用户 (Default User)',
              border: OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 10),
          TextField(
            key: const ValueKey('wizard_password_field'),
            controller: _passwordCtrl,
            obscureText: true,
            decoration: const InputDecoration(
              labelText: '初始密码（留空则自动生成强密码）',
              border: OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 10),
          SwitchListTile(
            key: const ValueKey('wizard_ssh_switch'),
            contentPadding: EdgeInsets.zero,
            title: Text(
              '预配置本机回环 SSH 转发（Guest:22）',
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: theme.text),
            ),
            value: _enableSshForward,
            onChanged: (v) => setState(() => _enableSshForward = v),
          ),
          if (_enableSshForward) ...[
            TextField(
              key: const ValueKey('wizard_ssh_port_field'),
              controller: _sshPortCtrl,
              keyboardType: TextInputType.number,
              decoration: const InputDecoration(
                labelText: '宿主 SSH 转发端口 (1024-65535)',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 8),
          ],
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(
              '首次启动自动同步软件源索引',
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: theme.text),
            ),
            value: _autoUpdateOnFirstBoot,
            onChanged: (v) => setState(() => _autoUpdateOnFirstBoot = v),
          ),
          const SizedBox(height: 8),
          Container(
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: theme.surfaceRaised,
              borderRadius: BorderRadius.circular(12),
              border: Border.all(color: theme.rimBorder),
            ),
            child: Text(
              '会话策略提示：公开构建默认提供原生终端工作流（TerminalActivity）；图形桌面公开入口按 DesktopEntryPolicy 门控，不自动开启。',
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildStep4Summary(OpticalThemeData theme) {
    final distro = _selectedDistro;
    return OpticalSurfaceCard(
      emphasized: true,
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              DistroEmblemBadge(
                distroId: _selectedDistroId,
                boxSize: 44,
                iconSize: 22,
                emphasized: true,
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '${distro?.displayName ?? _selectedDistroId} ${distro?.version ?? ''}',
                      style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        color: theme.text,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                    Text(
                      '${_hostnameCtrl.text.trim()} · 用户 ${_userCtrl.text.trim()}',
                      style: Theme.of(context).textTheme.bodySmall
                          ?.copyWith(color: theme.textDim),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),
          _SummaryRow(
            label: '运行引擎',
            value: _engineId == 'uml' ? 'UML 快速档（用户态内核）' : 'QEMU TCG 兼容引擎',
          ),
          _SummaryRow(
            label: '硬件配额',
            value: '$_cpuCores vCPU · $_ramMb MB RAM · $_diskGb GB 稀疏磁盘',
          ),
          _SummaryRow(
            label: '根盘来源',
            value: _customRootfsUri != null
                ? '自定义 SAF 文件'
                : (_useLocalRootfs && (distro?.localAssetReady ?? false)
                      ? '本机已校验离线根盘（免下载复用）'
                      : '镜像源 $_mirrorSource'),
          ),
          _SummaryRow(
            label: 'SSH 转发',
            value: _enableSshForward
                ? '127.0.0.1:${_sshPortCtrl.text.trim()} → Guest:22'
                : '暂不配置',
          ),
        ],
      ),
    );
  }
}

class _SummaryRow extends StatelessWidget {
  const _SummaryRow({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 88,
            child: Text(
              label,
              style: Theme.of(context).textTheme.bodySmall
                  ?.copyWith(color: theme.textDim),
            ),
          ),
          Expanded(
            child: Text(
              value,
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: theme.text),
            ),
          ),
        ],
      ),
    );
  }
}
