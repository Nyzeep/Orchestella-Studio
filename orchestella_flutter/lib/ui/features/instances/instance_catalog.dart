import '../../../data/bridge/orchestella_bridge.g.dart';

enum InstanceFilter { all, running, stopped, abnormal }

String _shortUniqueId(String id, Iterable<InstanceSummary> peers) {
  if (id.length <= 8) return id;
  final prefix = id.substring(0, 8);
  final prefixLower = prefix.toLowerCase();
  final prefixCollision = peers.any((p) {
    final other = p.id.length > 8 ? p.id.substring(0, 8) : p.id;
    return other.toLowerCase() == prefixLower;
  });
  if (!prefixCollision) return prefix;
  final suffix = id.substring(id.length - 8);
  final suffixLower = suffix.toLowerCase();
  final suffixCollision = peers.any((p) {
    final other = p.id.length > 8 ? p.id.substring(p.id.length - 8) : p.id;
    return other.toLowerCase() == suffixLower;
  });
  if (!suffixCollision) return '…$suffix';
  return id;
}

/// Returns a compact, unique label for [item] when another instance in [all]
/// shares the same trimmed case-insensitive name.
String disambiguatedInstanceLabel(
  InstanceSummary item,
  Iterable<InstanceSummary> all,
) {
  final normalized = item.name.trim().toLowerCase();
  final peers = [
    for (final other in all)
      if (other.id != item.id && other.name.trim().toLowerCase() == normalized)
        other,
  ];
  if (peers.isEmpty) return item.name;
  final host = item.hostname.trim();
  if (host.isNotEmpty) {
    final hostLower = host.toLowerCase();
    final hostCollision = peers.any(
      (p) => p.hostname.trim().toLowerCase() == hostLower,
    );
    if (!hostCollision) return '${item.name} · $host';
  }
  final engine = item.engineLabel.trim();
  if (engine.isNotEmpty) {
    final hostLower = host.toLowerCase();
    final engineLower = engine.toLowerCase();
    final engineCollision = peers.any(
      (p) =>
          p.hostname.trim().toLowerCase() == hostLower &&
          p.engineLabel.trim().toLowerCase() == engineLower,
    );
    if (!engineCollision) {
      return host.isNotEmpty
          ? '${item.name} · $host · $engine'
          : '${item.name} · $engine';
    }
  }
  final shortId = _shortUniqueId(item.id, peers);
  return host.isNotEmpty
      ? '${item.name} · $host · $shortId'
      : '${item.name} · $shortId';
}

/// Session-only state. Keep the search and offset when the detail route
/// replaces the tab, not the text field, focus node, or hundreds of widgets.
class InstanceCatalog {
  String query = '';
  String? distro;
  InstanceFilter status = InstanceFilter.all;
  bool byName = false;
  double offset = 0;

  bool get hasOptions => distro != null || byName;

  void reset() {
    query = '';
    status = InstanceFilter.all;
    distro = null;
    byName = false;
    offset = 0;
  }

  List<InstanceSummary>? _source;
  List<InstanceSummary> _visible = const [];
  final _duplicateNames = <String>{};
  final _lookup = <String, String>{};
  final _distros = <String>{};
  Record? _last;

  bool disambiguate(InstanceSummary item) =>
      _duplicateNames.contains(item.name.trim().toLowerCase());

  List<String> get distros => _distros.toList()..sort();

  List<InstanceSummary> results(List<InstanceSummary> source) {
    if (!identical(_source, source)) {
      _source = source;
      _last = null;
      _duplicateNames.clear();
      _lookup.clear();
      _distros.clear();
      final names = <String>{};
      for (final item in source) {
        final name = item.name.trim().toLowerCase();
        if (!names.add(name)) _duplicateNames.add(name);
        if (item.distroId.isNotEmpty) _distros.add(item.distroId);
      }
      if (source.isNotEmpty && !_distros.contains(distro)) distro = null;
    }

    final q = query.trim().toLowerCase();
    final next = (q, status, distro, byName);
    if (_last == next) return _visible;
    _last = next;
    if (status == InstanceFilter.all && q.isEmpty && !hasOptions) {
      return _visible = source;
    }
    // Prepare searchable labels only when someone actually searches.
    final words = q.isEmpty ? const <String>[] : q.split(RegExp(r'\s+'));
    final filtered = source.where((item) {
      if (distro != null && item.distroId != distro) return false;
      final category = switch (item.status) {
        InstanceStatus.running ||
        InstanceStatus.preparing ||
        InstanceStatus.stopping => InstanceFilter.running,
        InstanceStatus.stopped ||
        InstanceStatus.suspended => InstanceFilter.stopped,
        _ => InstanceFilter.abnormal,
      };
      if (status != InstanceFilter.all && status != category) return false;
      if (words.isEmpty) return true;
      final label = _lookup[item.id] ??= [
        item.name,
        item.hostname,
        item.id,
        item.distroId,
        item.engineId,
        item.engineLabel,
      ].join(' ').toLowerCase();
      return words.every(label.contains);
    }).toList();
    if (byName) {
      filtered.sort((a, b) {
        final result = a.name.toLowerCase().compareTo(b.name.toLowerCase());
        return result != 0 ? result : a.id.compareTo(b.id);
      });
    }
    return _visible = filtered;
  }
}
