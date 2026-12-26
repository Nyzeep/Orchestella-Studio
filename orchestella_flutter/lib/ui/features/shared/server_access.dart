import '../../../data/bridge/orchestella_bridge.g.dart';
import 'lan_port_forward.dart';

extension ServerEntry on InstanceSummary {
  bool get isUmlSession => engineId == 'user_mode_kernel' || engineId == 'uml';

  bool get usesTerminalEditor => isUmlSession;
}

/// Detail and forwarding rules arrive separately. A stale detail must never
/// offer a command for a paused listener, a different guest, or a LAN rule.
({String? command, String hint}) localSshAccess(
  InstanceDetailData detail,
  List<PortForwardRuleData> rules,
) {
  final instance = detail.summary;
  final local = rules.where(
    (rule) =>
        rule.instanceId == instance.id &&
        rule.protocol == PortProtocolValue.tcp &&
        rule.guestPort == 22 &&
        rule.bindAddress == '127.0.0.1' &&
        !rule.usesLan,
  );
  if (local.isEmpty) {
    return (command: null, hint: '尚未配置本机 SSH 转发。请在下方添加本机 TCP 规则，实例端口填 22。');
  }
  final command = detail.sshCommand;
  final uml = instance.isUmlSession;
  if (uml && instance.status != InstanceStatus.running) {
    return (command: null, hint: '已保存本机 SSH 转发。请等待实例启动，再检查监听状态。');
  }
  if (uml && !local.any((rule) => rule.enabled)) {
    return (command: null, hint: '已保存本机 SSH 转发，尚未监听。请在下方查看原因并开启规则。');
  }
  final matches = local.any(
    (rule) =>
        (!uml || rule.enabled) &&
        command == 'ssh -p ${rule.hostPort} ${detail.defaultUser}@127.0.0.1',
  );
  if (!matches || command == null) {
    return (command: null, hint: '暂未确认本机 SSH 命令。请复查实例转发通道和登录账号。');
  }
  return (command: command, hint: '转发规则无法验证登录。连接时请核对主机密钥，再完成认证。');
}
