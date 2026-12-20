import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../core/overlays/optical_overlays.dart';

/// The wire value is a saved scope. Only the runtime knows the current address.
const lanPortScope = '0.0.0.0';

extension ForwardEndpoint on PortForwardRuleData {
  bool get usesLan => lanExposed || bindAddress == lanPortScope;

  String get endpointLabel =>
      usesLan && (!enabled || bindAddress == lanPortScope) ? '局域网' : bindAddress;
}

Future<bool> confirmLanForward(
  BuildContext context,
  PortProtocolValue protocol,
  int hostPort,
  int guestPort,
) async {
  final answer = await OpticalConfirmDialog.show(
    context,
    title: '允许当前局域网访问？',
    message:
        '手机 ${protocol.name.toUpperCase()} 端口 ${hostPort > 0 ? hostPort : '?'} '
        '将转发到实例端口 ${guestPort > 0 ? guestPort : '?'}。同一私网子网内的其他设备都可连接，请确保服务已启用身份验证。\n\n'
        '切换网络或重启实例会关闭访问。规则会保留，再次开启时需要确认。',
    confirmLabel: '允许访问',
    destructive: true,
  );
  return answer != null;
}
