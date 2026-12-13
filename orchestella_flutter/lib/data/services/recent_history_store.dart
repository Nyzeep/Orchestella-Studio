import 'package:flutter/services.dart';

/// Only IDs used for home shortcuts. null = no migration yet, [] = cleared.
/// Never infer an empty timeline from the installation list after a clear.
abstract interface class RecentHistoryStore {
  Future<List<String>?> read();
  Future<void> write(List<String> ids);
}

class AndroidRecentHistoryStore implements RecentHistoryStore {
  const AndroidRecentHistoryStore();
  static const _channel = MethodChannel('orchestella/recent_instances/v1');

  @override
  Future<List<String>?> read() => _channel.invokeListMethod<String>('read');

  @override
  Future<void> write(List<String> ids) =>
      _channel.invokeMethod<void>('write', ids);
}
