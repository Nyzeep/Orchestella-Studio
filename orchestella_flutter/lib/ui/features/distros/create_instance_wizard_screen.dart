import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../workstation/workstation_view_model.dart';

/// The Android installer owns disk admission, verified downloads and durable
/// submit receipts. Opening it does not switch the app's default shell.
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
  List<DistroCatalogEntryData> _entries = [];
  String? _selected;
  String? _notice;
  bool _loading = true;
  bool _opening = false;
  bool _checkInstances = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _notice = null;
    });
    try {
      final entries = await widget.viewModel.listDistroCatalog();
      if (!mounted) return;
      final initial = widget.initialDistroId;
      setState(() {
        _entries = entries;
        _selected = initial == null
            ? entries.where((e) => e.creatable).firstOrNull?.id
            : entries
                  .where((e) => e.id == initial && e.creatable)
                  .firstOrNull
                  ?.id;
        if (initial != null && _selected == null) {
          _notice = '所选发行版当前不能安装。请重新选择。';
        }
      });
    } catch (_) {
      if (mounted) setState(() => _notice = '暂时无法读取发行版目录，请重试。');
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _open() async {
    final distro = _selected;
    if (_opening || distro == null || _checkInstances) return;
    setState(() {
      _opening = true;
      _notice = null;
    });
    try {
      final result = await widget.viewModel.openNativeInstaller(distro);
      if (!mounted) return;
      if (result.status == CommandStatus.completed &&
          result.createdInstanceId?.isNotEmpty == true) {
        // The host only reports completion after the actual creation receipt.
        widget.viewModel.selectTab('workstation');
        widget.onClose();
      } else {
        setState(() {
          _checkInstances =
              !result.retryable && result.errorCode != 'INSTALL_CANCELLED';
          _notice = result.errorCode == 'INSTALL_CANCELLED'
              ? '已返回，发行版选择已保留。'
              : result.message;
        });
      }
    } catch (_) {
      if (mounted) {
        setState(() {
          _notice = '安装连接中断。请先核对实例列表，避免重复创建。';
          _checkInstances = true;
        });
      }
    } finally {
      if (mounted) setState(() => _opening = false);
    }
  }

  void _close() {
    if (!_opening) widget.onClose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final selected = _entries.where((e) => e.id == _selected).firstOrNull;
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _close();
      },
      child: Stack(
        fit: StackFit.expand,
        children: [
          OpticalWorkbenchBackdrop(mode: widget.viewModel.backdropMode),
          SafeArea(
            child: Column(
              children: [
                Row(
                  children: [
                    SizedBox(
                      width: 48,
                      height: 48,
                      child: IconButton(
                        key: const ValueKey('wizard_back_btn'),
                        tooltip: '返回',
                        onPressed: _opening ? null : _close,
                        icon: Icon(Icons.arrow_back_rounded, color: theme.text),
                      ),
                    ),
                    Expanded(
                      child: Semantics(
                        header: true,
                        child: Text(
                          '创建 Linux 实例',
                          style: Theme.of(context).textTheme.titleLarge
                              ?.copyWith(color: theme.text),
                        ),
                      ),
                    ),
                  ],
                ),
                Expanded(
                  child: SingleChildScrollView(
                    padding: const EdgeInsets.all(16),
                    child: Align(
                      alignment: Alignment.topCenter,
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(maxWidth: 620),
                        child: OpticalSurfaceCard(
                          padding: const EdgeInsets.all(16),
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              Text(
                                '选择发行版',
                                style: Theme.of(context).textTheme.titleMedium
                                    ?.copyWith(color: theme.text),
                              ),
                              const SizedBox(height: 8),
                              if (_loading)
                                const LinearProgressIndicator()
                              else if (_entries.isEmpty)
                                Text(
                                  '当前没有可用的发行版目录。',
                                  style: TextStyle(color: theme.text),
                                )
                              else
                                Wrap(
                                  spacing: 8,
                                  runSpacing: 4,
                                  children: [
                                    for (final e in _entries)
                                      ChoiceChip(
                                        key: ValueKey('wizard_distro_${e.id}'),
                                        label: Text(e.displayName),
                                        selected: _selected == e.id,
                                        onSelected:
                                            _opening ||
                                                _checkInstances ||
                                                !e.creatable
                                            ? null
                                            : (_) => setState(() {
                                                _selected = e.id;
                                                _notice = null;
                                              }),
                                      ),
                                  ],
                                ),
                              if (selected != null) ...[
                                const SizedBox(height: 16),
                                Row(
                                  children: [
                                    DistroEmblemBadge(
                                      distroId: selected.id,
                                      boxSize: 40,
                                      iconSize: 20,
                                    ),
                                    const SizedBox(width: 10),
                                    Expanded(
                                      child: Text(
                                        '${selected.displayName} ${selected.version}',
                                        style: Theme.of(context)
                                            .textTheme
                                            .titleMedium
                                            ?.copyWith(color: theme.text),
                                      ),
                                    ),
                                  ],
                                ),
                                const SizedBox(height: 8),
                                Text(
                                  '安卓原生安装向导会根据设备检查可用引擎、磁盘和镜像。已验证的匹配缓存可复用；缺少输入时，确认安装后才会下载。',
                                  style: TextStyle(color: theme.textDim),
                                ),
                                const SizedBox(height: 8),
                                Text(
                                  '安装完成或退出后，回到此应用的 Flutter 界面。',
                                  style: TextStyle(color: theme.textDim),
                                ),
                              ],
                              if (_notice != null) ...[
                                const SizedBox(height: 12),
                                Semantics(
                                  liveRegion: true,
                                  child: Text(
                                    _notice!,
                                    style: TextStyle(color: theme.text),
                                  ),
                                ),
                              ],
                              const SizedBox(height: 16),
                              if (!_loading && _entries.isEmpty)
                                OutlinedButton(
                                  onPressed: _load,
                                  child: const Text('重新读取目录'),
                                )
                              else if (_checkInstances)
                                FilledButton(
                                  onPressed: () {
                                    widget.viewModel.selectTab('instances');
                                    widget.onClose();
                                  },
                                  child: const Text('核对实例列表'),
                                )
                              else
                                ConstrainedBox(
                                  constraints: const BoxConstraints(
                                    minHeight: 48,
                                  ),
                                  child: FilledButton(
                                    key: const ValueKey(
                                      'wizard_native_install',
                                    ),
                                    onPressed: _opening || selected == null
                                        ? null
                                        : _open,
                                    child: Text(
                                      _opening ? '等待原生安装向导返回' : '继续到原生安装向导',
                                    ),
                                  ),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}
