import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/services/secondary_page_service.dart';

/// Passwords are requested for this dialog only. Ignore late reads after leaving
/// the foreground and let Android mark an explicit clipboard copy as sensitive.
class GuestLoginDialog extends StatefulWidget {
  const GuestLoginDialog({
    super.key,
    required this.instanceId,
    required this.hostname,
    required this.username,
  });

  final String instanceId;
  final String hostname;
  final String username;

  @override
  State<GuestLoginDialog> createState() => _GuestLoginDialogState();
}

class _GuestLoginDialogState extends State<GuestLoginDialog>
    with WidgetsBindingObserver {
  String? _password;
  String? _feedback;
  bool _busy = false;
  int _request = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) setState(_hide);
  }

  void _hide() {
    if (_busy || _password != null) unawaited(_release('login.conceal'));
    _request++;
    _password = null;
    _feedback = null;
    _busy = false;
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _hide();
    unawaited(_release('login.hide'));
    super.dispose();
  }

  Future<void> _release(String method) async {
    try {
      await secondaryPages.invokeMethod<void>(method, widget.instanceId);
    } on Exception {
      // Android also releases window protection when the engine detaches.
    }
  }

  Future<void> _read({bool copy = false}) async {
    if (_busy) return;
    final request = ++_request;
    setState(() {
      _busy = true;
      _feedback = null;
    });
    try {
      final value = await secondaryPages.invokeMethod<String>(
        copy ? 'login.copy' : 'login.show',
        widget.instanceId,
      );
      if (!mounted || request != _request) return;
      setState(() {
        _busy = false;
        if (copy) {
          _feedback = '已复制初始密码。请在使用后清空剪贴板。';
        } else {
          _password = value;
          if (value == null) _feedback = '未记录初始密码。可在实例终端用 passwd 设置。';
        }
      });
    } on Exception {
      if (!mounted || request != _request) return;
      setState(() {
        _busy = false;
        _feedback = copy ? '未能复制密码，请重试。' : '未能读取登录信息，请核对实例后重试。';
      });
    }
  }

  @override
  Widget build(BuildContext context) => prism.AlertDialog(
    title: '实例登录信息',
    actions: [
      prism.TextButton(
        onPressed: () => Navigator.of(context).pop(),
        child: const Text('关闭'),
      ),
      if (_busy)
        const prism.TextButton(onPressed: null, child: Text('处理中…'))
      else
        prism.FilledButton(
          key: const ValueKey('login_show'),
          onPressed: _password == null ? () => _read() : () => setState(_hide),
          child: Text(_password == null ? '显示密码' : '隐藏密码'),
        ),
    ],
    child: SingleChildScrollView(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        spacing: 10,
        children: [
          Text('${widget.username}@${widget.hostname}'),
          Text('实例 ID  ${widget.instanceId}'),
          const Text('这里只保存创建时的初始密码。若已在 Linux 中改密，请使用新密码。'),
          if (_password != null) ...[
            Semantics(
              label: '已显示初始密码',
              excludeSemantics: true,
              child: Text(
                _password!,
                style: const TextStyle(fontFamily: 'JetBrains Mono NL'),
              ),
            ),
            OutlinedButton(
              key: const ValueKey('login_copy'),
              onPressed: _busy ? null : () => _read(copy: true),
              child: const Text('复制初始密码'),
            ),
          ],
          if (_feedback != null)
            Semantics(liveRegion: true, child: Text(_feedback!)),
        ],
      ),
    ),
  );
}
