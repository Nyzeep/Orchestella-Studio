import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/glass/optical_glass_host.dart';
import '../../core/glass/prism_controls.dart';
import '../../core/glass/traveling_glass_tabs.dart';
import '../../core/icons/orchestella_icons.dart';
import '../../core/overlays/optical_overlays.dart';
import '../../core/surfaces/optical_page_bar.dart';
import '../../core/surfaces/optical_surface_card.dart';
import '../../core/theme/optical_tokens.dart';
import '../settings/compat_explanation_screen.dart' show HostPreflight;

import 'distro_collections.dart' show distroTitle;

const _channel = MethodChannel('orchestella/install/v1');

/// Only the host advances a step, approves a configuration or starts a job.
class InstallWizardScreen extends StatefulWidget {
  const InstallWizardScreen({super.key});

  @override
  State<InstallWizardScreen> createState() => _InstallWizardScreenState();
}

class _InstallWizardScreenState extends State<InstallWizardScreen> {
  final _fields = {
    for (final key in ['disk', 'user', 'host']) key: TextEditingController(),
  };
  final _focus = {
    for (final key in ['disk', 'user', 'host']) key: FocusNode(),
  };
  final _scroll = List.generate(4, (_) => ScrollController());
  Map<String, dynamic> _data = {};
  String? _error, _draft;
  bool _stepBlocked = false;
  bool _confirming = false, _sending = false;
  final _editing = <String, int>{};

  bool _yes(String key) => _data[key] == true;
  int _int(String key) => _data[key] as int;
  String _text(String key) => _data[key]?.toString() ?? '';
  List<T> _list<T>(String key) => (_data[key] as List).cast<T>();
  int get _step => _int('step');
  bool get _busy => _sending || _confirming || _data['picker'] != null;
  bool get _creating => _yes('creating');
  bool get _unknown => const ['Ready', 'KeptRunning'].contains(_text('phase'));
  OpticalThemeData get _colors => OpticalTheme.of(context);

  @override
  void initState() {
    super.initState();
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'changed' && mounted) {
        _apply(Map<String, dynamic>.from(call.arguments as Map));
      }
    });
    for (final entry in _focus.entries) {
      entry.value.addListener(() {
        if (entry.value.hasFocus) _send('focus', entry.key);
      });
    }
    _send('read');
  }

  @override
  void dispose() {
    _channel.setMethodCallHandler(null);
    for (final disposable in [
      ..._fields.values,
      ..._focus.values,
      ..._scroll,
    ]) {
      disposable.dispose();
    }
    super.dispose();
  }

  void _apply(Map<String, dynamic> incoming) {
    if (!mounted ||
        (incoming['revision'] as int) <= (_data['revision'] ?? -1)) {
      return;
    }
    final first = _data.isEmpty;
    final oldStep = first ? null : _step;
    final wasCreating = _creating;
    final oldPhase = _text('phase');
    final oldUserError = _data['userError'];
    final oldHostError = _data['hostError'];
    setState(() {
      _data = incoming;
      if (oldStep != _step ||
          incoming['hardwareError'] == null && incoming['diskError'] == null) {
        _stepBlocked = false;
      }
      _draft = incoming['draft'] as String? ?? _draft;
      for (final entry in _fields.entries) {
        if ((_editing[entry.key] ?? 0) != 0) continue;
        final value = _text(entry.key);
        if (entry.value.text != value) {
          entry.value.value = TextEditingValue(
            text: value,
            selection: TextSelection.collapsed(offset: value.length),
          );
        }
      }
    });
    if (oldStep != _step || wasCreating != _creating) {
      FocusManager.instance.primaryFocus?.unfocus();
    }
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !identical(_data, incoming)) return;
      if (wasCreating != _creating ||
          oldPhase != 'Failed' && _text('phase') == 'Failed') {
        if (_scroll[_step].hasClients) _scroll[_step].jumpTo(0);
      }
      if (_creating || _data['auth'] != null) return;
      final field =
          _data['userError'] != null && oldUserError != _data['userError']
          ? 'user'
          : _data['hostError'] != null && oldHostError != _data['hostError']
          ? 'host'
          : oldStep != _step
          ? _text('focus')
          : null;
      final node = _focus[field];
      final currentField =
          _step == 2 && field == 'disk' ||
          _step == 3 && (field == 'user' || field == 'host');
      if (currentField && node?.context?.mounted == true) {
        node!.requestFocus();
        Scrollable.ensureVisible(node.context!, alignment: .3);
      }
    });
  }

  Future<void> _send(String method, [Object? value]) async {
    final typing = _fields.containsKey(method);
    final single =
        !typing && !const ['focus', 'cpu', 'ram', 'read'].contains(method);
    if (single && _busy) return;
    if (single) setState(() => _sending = true);
    if (typing) _editing[method] = (_editing[method] ?? 0) + 1;
    try {
      final next = await _channel.invokeMapMethod<String, dynamic>(method, {
        if (_data.isNotEmpty) 'step': _step,
        'value': value,
      });
      if (!mounted || next == null) return;
      _error = null;
      _apply(next);
    } on Exception {
      if (mounted) setState(() => _error = '暂时无法取得安装状态。请重新读取，避免重复提交。');
    } finally {
      if (typing) _editing[method] = _editing[method]! - 1;
      if (mounted && single) setState(() => _sending = false);
    }
  }

  Future<void> _confirm(
    String command,
    String title,
    String message,
    String label,
  ) async {
    if (_busy) return;
    _confirming = true;
    final step = _step;
    final summary = _summary();
    final distro = _text('distro');
    final cacheReady = _yes('umlCandidateCacheReady');
    FocusManager.instance.primaryFocus?.unfocus();
    try {
      final result = await OpticalConfirmDialog.show(
        context,
        title: title,
        message: message,
        confirmLabel: label,
        cancelLabel: '返回',
      );
      if (!mounted || result == null || step != _step) return;
      if ((command == 'create' || command == 'archive') &&
          (summary != _summary() || distro != _text('distro') ||
              cacheReady != _yes('umlCandidateCacheReady'))) {
        setState(() => _error = '配置已更新，请重新核对后提交。');
        return;
      }
      _confirming = false;
      await _send(command);
    } finally {
      if (mounted && _confirming) setState(() => _confirming = false);
    }
  }

  void _back({bool exit = false}) {
    if (_data.isEmpty || _busy) return;
    if (_data['auth'] != null) {
      _send('dismiss');
    } else if (_creating) {
      if (_unknown) {
        _confirm('leave', '返回核对实例？', _text('status'), '离开此页');
      } else if (_yes('canCancel')) {
        _confirm('stop', '停止部署？', '停止后会保留本次配置，可稍后重试。', '停止部署');
      } else if (_scroll[_step].hasClients) {
        _scroll[_step].jumpTo(0);
      }
    } else if (!exit && _yes('canBack')) {
      _send('back');
    } else {
      _confirm('exit', '退出新建实例？', '本次填写的配置会丢失。', '退出');
    }
  }

  void _advance({bool local = false}) {
    if (_busy) return;
    if (_creating) {
      _back();
    } else if (_step == 2 && _data['diskError'] != null) {
      setState(() => _stepBlocked = true);
      if (_yes('invalidDisk')) _focus['disk']!.requestFocus();
      if (_scroll[_step].hasClients) _scroll[_step].jumpTo(0);
    } else if (_step == 1 && _data['hardwareError'] != null) {
      if (_scroll[_step].hasClients) _scroll[_step].jumpTo(0);
      setState(() => _stepBlocked = true);
    } else if (_step != 3) {
      _send('next');
    } else if (_data['hardwareError'] != null) {
      _send('return', 1);
    } else if (local ||
        (_yes('umlCandidateLocalImportOnly') &&
            !_yes('umlCandidateCacheReady'))) {
      _confirm(
        'archive',
        '选用本地镜像并部署？',
        _text('umlCandidateArchiveName').isNotEmpty
            ? '${_summary()}\n\n请选择 ${_text('umlCandidateArchiveName')}。'
                  '将核验文件大小和完整 SHA-256（前缀 ${_text('umlCandidateShaPrefix')}）。'
            : '${_summary()}\n\n选择文件后立即核验大小与 SHA-256。仅匹配发行版目录的镜像才能部署。',
        '选择镜像',
      );
    } else {
      _confirm(
        'create',
        '创建 ${_text('name')}？',
        _yes('umlCandidateLocalImportOnly')
            ? '${_summary()}\n\n将重新校验本版本的本地镜像。校验失败时请重新导入。'
            : _text('umlCandidateArchiveName').isNotEmpty
            ? '${_summary()}\n\n${_yes('umlCandidateCacheReady') ? '重新校验本版本缓存' : '从$_publisher HTTPS 源下载'}'
                  ' ${_text('umlCandidateArchiveName')}。将核对大小和完整 SHA-256'
                  '（前缀 ${_text('umlCandidateShaPrefix')}）。'
            : '${_summary()}\n\n优先使用通过校验的本地镜像。缺少镜像时会联网下载。',
        '确认部署',
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = _colors;
    return PopScope(
      canPop: _data.isEmpty && _error != null,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _back();
      },
      child: PrismWorkbench(
        body: Stack(
          fit: StackFit.expand,
          children: [
            OpticalWorkbenchBackdrop(
              mode: colors.hasWallpaper
                  ? OpticalBackdropMode.wallpaper
                  : OpticalBackdropMode.tonal,
            ),
            SafeArea(
              child: Padding(
                padding: EdgeInsets.only(
                  bottom: MediaQuery.viewInsetsOf(context).bottom,
                ),
                child: Align(
                  alignment: Alignment.topCenter,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 960),
                    child: _data.isEmpty
                        ? Center(
                            child: _error == null
                                ? const prism.LinearProgressIndicator()
                                : OpticalErrorBanner(
                                    message: _error!,
                                    onRetry: () => _send('read'),
                                  ),
                          )
                        : LayoutBuilder(builder: _layout),
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _layout(BuildContext context, BoxConstraints box) {
    final large = MediaQuery.textScalerOf(context).scale(14) / 14;
    final short = box.maxHeight < 240 * large;
    final auth = _data['auth'] != null;
    final wide = !auth && box.maxWidth >= 740 * large;
    final labels = _list<String>('labels');
    final bar = OpticalPageBar(
      backKey: const ValueKey('install_exit'),
      onBack: () => _back(exit: true),
      backLabel: auth ? '返回' : '退出向导',
      title: auth ? '虚拟化授权' : labels[_step],
      subtitle: auth ? null : '新建实例 · 第 ${_step + 1} 步，共 ${labels.length} 步',
      action: auth
          ? null
          : DistroEmblemBadge(
              distroId: _text('distro'),
              boxSize: 42,
              iconSize: 32,
            ),
    );
    final footer = auth ? null : _footer();
    final main = SingleChildScrollView(
      key: PageStorageKey(auth ? 'install_auth' : 'install_$_step'),
      controller: auth ? null : _scroll[_step],
      primary: false,
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 12,
        children: [
          if (short) bar,
          // Moving both bars into this scroll view must not recreate the
          // focused editor when the IME reduces the available height.
          Column(
            key: const ValueKey('install_step_content'),
            crossAxisAlignment: CrossAxisAlignment.stretch,
            spacing: 12,
            children: [
              if (!auth && !_creating) _steps(labels),
              if (_draft != null)
                OpticalInfoBanner(
                  message: _draft!,
                  onDismiss: () => setState(() => _draft = null),
                ),
              if (_error != null)
                OpticalErrorBanner(
                  message: _error!,
                  onRetry: () => _send('read'),
                ),
              if (auth)
                ..._authorization()
              else ...[
                if (_data['refusal'] != null && !_creating && !_yes('pending'))
                  OpticalErrorBanner(message: _text('refusal')),
                if (_creating || _step == 3)
                  ..._confirmation(wide)
                else if (_step == 0)
                  ..._distributions()
                else if (_step == 1)
                  ..._hardware()
                else
                  ..._storage(),
              ],
            ],
          ),
          if (short && footer != null) footer,
        ],
      ),
    );
    return Column(
      children: [
        if (!short) bar,
        Expanded(
          key: const ValueKey('install_scroll_region'),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(flex: 3, child: main),
              if (wide)
                Expanded(
                  flex: 2,
                  child: SingleChildScrollView(
                    primary: false,
                    padding: const EdgeInsets.fromLTRB(0, 4, 16, 16),
                    child: _review(),
                  ),
                ),
            ],
          ),
        ),
        if (!short && footer != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
            child: footer,
          ),
      ],
    );
  }

  Widget _steps(List<String> labels) {
    const names = ['系统', '资源', '存储', '部署'];
    final theme = _colors;
    return LayoutBuilder(
      builder: (context, bounds) {
        final showName =
            bounds.maxWidth >= MediaQuery.textScalerOf(context).scale(260);
        return OpticalGlassPane(
          borderRadius: BorderRadius.circular(28),
          padding: const EdgeInsets.all(4),
          child: Row(
            children: [
              for (final (i, label) in labels.indexed)
                Expanded(
                  child: Semantics(
                    selected: _step == i,
                    button: i < _step,
                    label: '第 ${i + 1} 步，$label',
                    onTap: i < _step && !_busy
                        ? () => _send('return', i)
                        : null,
                    excludeSemantics: true,
                    child: Material(
                      color: i == _step ? theme.primary : Colors.transparent,
                      borderRadius: BorderRadius.circular(24),
                      child: InkWell(
                        key: ValueKey('install_step_$i'),
                        borderRadius: BorderRadius.circular(24),
                        onTap: i < _step && !_busy
                            ? () => _send('return', i)
                            : null,
                        child: ConstrainedBox(
                          constraints: const BoxConstraints(minHeight: 48),
                          child: Center(
                            child: Text(
                              showName
                                  ? '${i < _step ? "✓" : i + 1} ${names[i]}'
                                  : '${i + 1}',
                              textAlign: TextAlign.center,
                              style: Theme.of(context).textTheme.labelLarge
                                  ?.copyWith(
                                    fontWeight: FontWeight.w600,
                                    color: i == _step
                                        ? theme.onPrimary
                                        : i < _step
                                        ? theme.primaryOnSurface
                                        : theme.textDim,
                                  ),
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
            ],
          ),
        );
      },
    );
  }

  Widget _footer() {
    final checking = _yes('pending') || _step == 2 && _yes('checkingDisk');
    final blocked = checking ||
        (_step == 3 || _data['umlPublisher'] != null) && _data['refusal'] != null;
    final problem = switch (_step) {
      1 => _data['hardwareError'],
      2 => _data['diskError'],
      _ => null,
    };
    final label = _creating
        ? (_unknown
              ? '核对实例'
              : _yes('canCancel')
              ? '停止部署'
              : '请稍候')
        : checking
        ? '正在检查…'
        : problem != null
        ? (_step == 1 ? '检查资源' : '检查存储')
        : _step < 3
        ? const ['分配资源', '配置存储', '核对配置'][_step]
        : _data['hardwareError'] != null
        ? '调整资源'
        : _text('phase') == 'Failed'
        ? '重试部署'
        : '创建实例';
    final actions = OpticalGlassPane(
      key: ValueKey('install_actions_$_step'),
      borderRadius: BorderRadius.circular(36),
      padding: const EdgeInsets.all(6),
      child: Row(
        // A native reply can take several frames. Do not change the pressed
        // Prism button to disabled in place while its tap animation is active.
        key: ValueKey((_busy, blocked, _creating, _yes('canCancel'), _unknown)),
        spacing: 6,
        children: [
          if (!_creating && _yes('canBack'))
            Expanded(
              child: prism.TextButton(
                key: const ValueKey('install_back'),
                onPressed: _back,
                child: const Text('上一步', textAlign: TextAlign.center),
              ),
            ),
          Expanded(
            flex: 2,
            child: prism.FilledButton(
              key: const ValueKey('install_next'),
              onPressed:
                  _busy ||
                      (_creating ? !_yes('canCancel') && !_unknown : blocked)
                  ? null
                  : _advance,
              style: prism.ButtonStyle.from(minimumSize: const Size(64, 48)),
              child: Text(label, textAlign: TextAlign.center),
            ),
          ),
        ],
      ),
    );
    if (!_stepBlocked || problem == null || checking || _creating) {
      return actions;
    }
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(12, 0, 12, 6),
          child: Semantics(
            liveRegion: true,
            child: Text(
              _step == 1 ? '请按提示调整处理器或内存' : '请先检查虚拟磁盘容量',
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(color: _colors.statusError),
            ),
          ),
        ),
        actions,
      ],
    );
  }

  Widget _section(
    IconData icon,
    String title,
    List<Widget> children, {
    bool hero = false,
  }) => OpticalSurfaceCard(
    heroHighlight: hero,
    flat: !hero,
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 10,
      children: [
        OpticalSectionHeading(icon: icon, title: title),
        ...children,
      ],
    ),
  );

  Widget _note(String text, {bool alert = false}) => Semantics(
    liveRegion: alert,
    child: Text(
      text,
      style: Theme.of(context).textTheme.bodySmall?.copyWith(
        color: OpticalSurfaceCard.inkOnCard(
          context,
          alert ? _colors.statusError : _colors.textDim,
        ),
      ),
    ),
  );

  Widget _button(
    String key,
    String title, {
    VoidCallback? action,
    bool enabled = true,
  }) => prism.OutlinedButton(
    key: ValueKey('install_$key'),
    onPressed: enabled && !_busy ? action ?? () => _send(key) : null,
    child: Text(title, textAlign: TextAlign.center),
  );

  Widget _switch(
    String key,
    String title, {
    String? detail,
    bool enabled = true,
  }) => PreferenceSwitch(
    key: ValueKey('install_$key'),
    title: Text(title),
    subtitle: detail == null ? null : Text(detail),
    value: _yes(key),
    onChanged: enabled ? (v) => _send(key, v) : null,
  );

  Widget _input(String field, String label) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    spacing: 6,
    children: [
      Text(label, style: Theme.of(context).textTheme.labelLarge),
      Semantics(
        label: label,
        child: prism.TextField(
          key: ValueKey('install_$field'),
          controller: _fields[field],
          focusNode: _focus[field],
          autocorrect: false,
          enableSuggestions: false,
          maxLength: field == 'disk' ? 3 : 128,
          keyboardType: field == 'disk'
              ? TextInputType.number
              : TextInputType.text,
          textInputAction: field == 'user'
              ? TextInputAction.next
              : TextInputAction.done,
          onChanged: (value) => _send(field, value),
          decoration: prism.InputDecoration(
            suffixText: field == 'disk' ? 'GiB' : null,
            counterText: '',
            filled: true,
            fillColor: _colors.surfaceRaised,
          ),
        ),
      ),
      if (_data['${field}Error'] != null)
        _note(_text('${field}Error'), alert: !_yes('checkingDisk')),
    ],
  );

  Widget _availability() => _section(Icons.verified_outlined, _text('tier'), [
    _note(_text('reason')),
    if (_data['bootRam'] != null) _note('最低启动内存 ${_int('bootRam')} MiB'),
  ]);

  String get _publisher =>
      _text('umlPublisher').isEmpty ? '官方' : _text('umlPublisher');

  List<Widget> _distributions() => [
    _section(Icons.layers_outlined, distroTitle(_text('name'), _text('version')), [
      _note(_text('description')),
      if (_yes('voidAgentRequired')) ...[
        _note('选择自编的 void-runit-agent（663560 字节，SHA-256 前缀 35d664322466）。'
            '仅限隔离 QA，文件不随应用分发。'),
        _button('voidAgent', '导入 Void 关机代理'),
      ],
      Wrap(
        spacing: 6,
        runSpacing: 4,
        children: [
          for (final option in _list<List>('distros'))
            PreferenceChoice(
              key: ValueKey('install_distro_${option[0]}'),
              label: Text(option[1] as String),
              avatar: DistroIcon(
                distroId: option[0] as String,
                size: 18,
                color: _colors.text,
              ),
              selected: option[0] == _data['distro'],
              onSelected: (_) => _send('distro', option[0]),
            ),
        ],
      ),
    ], hero: true),
    _availability(),
    if (_data['strategy'] != null) _strategy(),
  ];

  Widget _strategy() {
    final options = _list<String>('strategies');
    final candidate = _text('umlCandidateVersion');
    return _section(Icons.alt_route_rounded, '执行策略与能力边界', [
      if (_yes('pending')) _note('正在预检本机能力…') else Text(_text('engine')),
      if (options.length > 1 || _yes('pending') && options.isNotEmpty)
        GlassChoices<String>(
          keyPrefix: 'install_strategy_',
          value: _yes('pending') ? null : _text('strategy'),
          items: [
            for (final id in options)
              (
                id,
                switch (id) {
                  'USER_MODE_KERNEL' => candidate.isEmpty ? 'UML' : 'UML · 测试',
                  'SOFTWARE_VIRTUALIZATION' => 'QEMU',
                  'HARDWARE_VIRTUALIZATION' => 'AVF',
                  _ => id,
                },
              ),
          ],
          onChanged: (id) => _send('strategy', id),
        ),
      if (candidate.isNotEmpty && options.contains('USER_MODE_KERNEL'))
        _note(
          _yes('umlCandidateLocalImportOnly')
              ? 'UML 测试镜像 $candidate'
                    '${_text('umlCandidateCodename').isEmpty ? '' : ' (${_text('umlCandidateCodename')})'}'
                    ' 仅限隔离 QA 本地导入'
                    '${_text('umlCandidateArchiveFormat').isEmpty ? '' : '（${_text('umlCandidateArchiveFormat')}）'}，'
                    '无公开下载资源。'
              : _text('umlCandidateArchiveName').isNotEmpty
              ? '可从$_publisher 下载，也可导入同一份 ${_text('umlCandidateArchiveFormat')} 归档。'
              : 'UML 测试镜像 $candidate 仅供隔离验证。切换引擎会改变所用镜像。',
        ),
      if (_text('strategyNotice').isNotEmpty) _note(_text('strategyNotice')),
      if (_data['firstBootHint'] != null) _note(_text('firstBootHint')),
      if (_data['unsupported'] != null)
        _note("当前策略未声明的能力包括 ${_text('unsupported')}。"),
    ]);
  }

  List<Widget> _hardware() => [
    if (_data['hardwareError'] != null && !_yes('pending'))
      OpticalErrorBanner(message: _text('hardwareError')),
    if (_data['strategy'] != null) _strategy(),
    _section(Icons.memory_rounded, '处理器与内存', [
      _quota('cpu', 'vCPU', 1, _int('cpuMax'), 1),
      if (_data['cpuNotice'] != null) _note(_text('cpuNotice')),
      _quota('ram', 'MiB RAM', _int('ramMin'), _int('ramMax'), _int('ramStep')),
      if (!_yes('ramEnabled')) _note('此镜像的内存配额不可调。请检查最低要求或选择更小的镜像。'),
      if (_data['hostRam'] != null)
        _note('宿主可用 ${_text('hostRam')} MiB，建议分配上限 ${_text('safeRam')} MiB。'),
      if (!_yes('pending') && _data['hardwareError'] == null)
        _note(_text('budget')),
      if (_yes('recoverRam')) _button('recoverRam', '恢复建议内存'),
      if (_data['gpu'] != null)
        _switch(
          'gpu',
          _text('gpuLabel'),
          detail: _text('gpuNote'),
          enabled: _yes('gpuEnabled'),
        )
      else if (_data['gpuNote'] != null)
        _note(_text('gpuNote')),
    ], hero: true),
    _availability(),
    _section(Icons.security_rounded, 'AVF 平台预检', [
      Text(_text('avf')),
      _note(_text('avfSummary')),
      if (_yes('avfExpanded')) _note(_text('avfDetails')),
      if (_yes('fallback')) _note('当前只检查平台声明与权限。实例启动时会再次验证，验证失败将回退到 QEMU。'),
      _button('expand', _yes('avfExpanded') ? '收起详情' : '展开详情'),
      if (_yes('authorize')) _button('authorize', '获取授权指引'),
    ]),
  ];

  Widget _quota(String field, String label, int min, int max, int step) {
    final value = _int(field);
    final enabled = max > min && (field == 'cpu' || _yes('ramEnabled'));
    final change = step <= 0 ? 256 : step;
    return Column(
      children: [
        Row(
          children: [
            GlassStepButton(
              tooltip: '减少 $label',
              icon: const Icon(Icons.remove),
              onPressed: enabled && value > min
                  ? () => _send(field, (value - change).clamp(min, max))
                  : null,
            ),
            Expanded(
              child: Semantics(
                identifier: 'install_${field}_value',
                container: true,
                label: '$value $label',
                excludeSemantics: true,
                child: Text(
                  '$value $label',
                  textAlign: TextAlign.center,
                  style: Theme.of(context).textTheme.titleMedium,
                ),
              ),
            ),
            GlassStepButton(
              tooltip: '增加 $label',
              icon: const Icon(Icons.add),
              onPressed: enabled && value < max
                  ? () => _send(field, (value + change).clamp(min, max))
                  : null,
            ),
          ],
        ),
        if (enabled)
          IntensitySlider(
            sliderKey: ValueKey('install_$field'),
            min: min.toDouble(),
            max: max.toDouble(),
            value: value.clamp(min, max).toDouble(),
            divisions: step <= 0 ? max - min : ((max - min) / step).ceil(),
            onChanged: (v) => _send(field, v.round()),
            label: '$value $label',
          ),
      ],
    );
  }

  List<Widget> _authorization() {
    final auth = _list<String>('auth');
    if (_yes('client')) {
      return [
        const HostPreflight(),
        _button('recheck', '检查 Android 两项权限'),
        _button('dismiss', '返回授权指引'),
      ];
    }
    return [
      _section(Icons.shield_outlined, auth[1], [
        Text(auth[2]),
        if (auth.first == 'guide') ...[
          _button('client', '查看 Shizuku 客户端'),
          _button('adb', '改用 ADB 命令'),
          _button('recheck', '检查 Android 两项权限'),
        ] else if (auth.first == 'adb') ...[
          _button('copy', '复制命令'),
          _button('guide', '返回 Shizuku 步骤'),
          _button('recheck', '我已完成授权'),
        ],
        _button('dismiss', '关闭'),
      ]),
    ];
  }

  List<Widget> _storage() {
    final available = _data['available'] as num?;
    final mirrors = _list<String>('mirrors');
    final manual = _int('mirror') > 0;
    final testing = _text('test') == 'Testing';
    return [
      _section(Icons.storage_rounded, '虚拟磁盘', [
        _note(
          '私有存储可用 ${available?.toStringAsFixed(1) ?? '未知'} GiB。可分配 2 至 64 GiB。',
        ),
        GlassChoices<int>(
          keyPrefix: 'install_preset_',
          items: [
            for (final size in _list<int>('presets')) (size, '$size GiB'),
          ],
          value: _data['preset'] as int?,
          onChanged: (size) {
            _focus['disk']!.unfocus();
            _send('preset', size);
          },
        ),
        _input('disk', '自定义容量'),
        if (_int('diskGb') < _int('minimum'))
          _button(
            'minimum',
            '调整为最低 ${_text('minimum')} GiB',
            action: () => _send('preset', _int('minimum')),
          ),
        if (_data['smaller'] != null)
          _button(
            'smaller',
            '调整为 ${_text('smaller')} GiB',
            action: () => _send('preset', _int('smaller')),
          ),
        if (_data['diskError'] != null && !_yes('checkingDisk'))
          _button('checkDisk', '重新检查存储预算'),
      ], hero: true),
      _section(Icons.folder_outlined, '项目与文件传输', [
        _note(
          '实例启动后，可在「终端 → 文件 → 项目目录与开发模板」关联手机项目目录。'
          '如果当前版本没有此入口，也可通过 SFTP 传输文件。',
        ),
      ]),
      _section(Icons.wifi_rounded, '网络连接', [
        _note(_text('network')),
        _button('network', switch (_text('test')) {
          'Testing' => '正在检测…',
          'Failed' => '联网后重试',
          _ => '测试网络连通性',
        }, enabled: !testing),
        if (_text('test') == 'Ok') _note('系统已验证可访问互联网。'),
        if (_text('test') == 'Failed') _note('网络探测失败，请检查网络。', alert: true),
      ]),
      _section(Icons.cloud_download_outlined, '软件包镜像源', [
        _note('此选择只影响包管理器。部署时会单独核验根盘镜像的 SHA-256。'),
        if (mirrors.length > 1)
          GlassChoices<bool>(
            keyPrefix: 'install_manual_',
            items: const [(false, '自动回退'), (true, '指定镜像')],
            value: manual,
            onChanged: (enabled) => _send('mirror', enabled ? 1 : 0),
          ),
        if (manual)
          for (final (i, name) in mirrors.indexed.skip(1))
            PreferenceChoice(
              label: Text(name),
              selected: i == _int('mirror'),
              onSelected: (_) => _send('mirror', i),
            ),
        if (!manual && mirrors.isNotEmpty) Text(mirrors.first),
        if (mirrors.length > 1) _button('speed', '镜像测速', enabled: !testing),
        if (_data['speed'] != null) _note(_text('speed')),
        if (_data['manager'] != null)
          _note("${_text('manager')} · ${_text('managerPath')}"),
        _note(_text('preview')),
      ]),
      _availability(),
    ];
  }

  String _summary() {
    final mirrors = _list<String>('mirrors');
    final features = [
      if (_yes('desktop')) 'labwc',
      if (_yes('podman')) 'Podman',
      if (_yes('editor')) 'code-server',
    ];
    return [
      distroTitle(_text('name'), _text('version')),
      if (_data['engine'] != null) _text('engine'),
      "${_text('cpu')} vCPU · ${_text('ram')} MiB RAM",
      "稀疏磁盘 ${_text('diskGb')} GiB",
      if (_int('mirror') < mirrors.length && _int('mirror') >= 0)
        "软件源  ${mirrors[_int('mirror')]}",
      "用户  ${_text('user')} · ${_yes('sudo') ? '允许 sudo' : '关闭 sudo'}",
      if (_data['terminalUser'] != null) "终端登录用户  ${_text('terminalUser')}",
      "主机  ${_text('host')}",
      features.isEmpty ? '仅终端' : features.join(' · '),
      if (_data['firstBootHint'] != null)
        _text('firstBootHint')
      else
        '首次启动将安装并验证基础环境，${_yes('upgrade') ? '执行额外升级' : '不额外升级'}。',
    ].join('\n');
  }

  Widget _review() =>
      _section(Icons.fact_check_outlined, '配置摘要', [Text(_summary())]);

  List<Widget> _confirmation(bool wide) {
    final failed = _text('phase') == 'Failed';
    final progress = _data['progress'] as int?;
    return [
      if (_creating || failed)
        _section(
          Icons.downloading_rounded,
          switch (_text('phase')) {
            'Failed' => '部署未完成',
            'Ready' => '原提交已完成',
            'KeptRunning' => '创建进度待确认',
            'Fetching' => '正在下载镜像',
            'Stopping' => '正在停止部署',
            'Finalizing' => '正在写入实例',
            'Provisioning' => '正在准备实例',
            _ => '正在核验镜像',
          },
          [
            if (_creating &&
                !_unknown &&
                (progress != null || !OpticalTheme.motionOff(context)))
              prism.LinearProgressIndicator(
                value: progress == null ? null : progress.clamp(0, 100) / 100,
              ),
            if (progress != null) Text('$progress%'),
            Semantics(liveRegion: true, child: Text(_text('status'))),
            if (_data['eta'] != null) _note(_text('eta')),
            if (_data['source'] != null) _note(_text('source')),
            if (_yes('canCancel')) _note('停止部署后会保留当前配置。'),
            if (failed)
              _button('revise', '返回修改后重试', action: () => _send('back')),
          ],
          hero: true,
        ),
      if (_data['notice'] != null) OpticalInfoBanner(message: _text('notice')),
      if (!_creating) ...[
        if (_data['hardwareError'] != null && !_yes('pending'))
          OpticalErrorBanner(message: _text('hardwareError')),
        if (_data['strategy'] != null) _strategy(),
        _section(Icons.person_outline_rounded, 'Linux 用户与主机名', [
          _input('user', 'Linux 用户名'),
          _input('host', '主机名'),
          _switch('sudo', _text('sudoLabel'), enabled: _yes('sudoEnabled')),
          _note('密码为此实例随机生成，可在实例详情中查看。桌面与开发服务需要普通用户。'),
        ], hero: !failed),
        if (_data['umlPublisher'] == null)
          _section(Icons.apps_rounded, '图形与开发环境', [
          _note('可选服务需在基础环境启动后联网安装。实验功能仍需在本机验证。'),
          if (_yes('afterBoot'))
            _note('首次开机后，可从实例详情安装 labwc 桌面。请先设置普通 Linux 用户。')
          else
            _switch(
              'desktop',
              'labwc 轻量 Wayland 桌面',
              detail: 'Debian 13 实验通道。建议至少 2 GiB 内存，另预留 2 GiB 磁盘。',
              enabled: _yes('desktopEnabled'),
            ),
          _switch(
            'podman',
            'Rootless Podman',
            detail: '需要普通用户与内核探测。容器镜像需另行下载。',
            enabled: _yes('podmanEnabled'),
          ),
          _switch(
            'editor',
            'code-server 本机开发服务',
            detail: 'ARM64 固定包约 224 MiB，另需依赖和工作空间。',
            enabled: _yes('editorEnabled'),
          ),
          _switch('upgrade', '额外系统升级', detail: '基础环境仍会在首次启动时安装并验证。'),
          if (_yes('upgrade')) _note(_text('upgradeCommand')),
        ]),
        if (!wide) _review(),
        if (!_yes('pending') &&
            _data['refusal'] == null &&
            _data['hardwareError'] == null)
          _button('archive', '选用本地镜像并部署', action: () => _advance(local: true)),
      ],
    ];
  }
}
