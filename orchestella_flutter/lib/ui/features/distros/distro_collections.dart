import '../../../data/bridge/orchestella_bridge.g.dart';

part 'distro_collections.g.dart';

enum DistroGroup {
  primary('主推'),
  community('社区'),
  compatibility('兼容');

  const DistroGroup(this.label);
  final String label;
}

/// Catalog order and support notices only. The host owns every engine flag,
/// image identity, and installation decision.
class DistroCollections {
  const DistroCollections._(this.groups, this.retired);

  final Map<String, DistroGroup> groups;
  final Map<String, String> retired;

  bool isRetired(DistroCatalogEntryData entry) =>
      retired[entry.id] == entry.version;

  List<DistroCatalogEntryData> ordered(Iterable<DistroCatalogEntryData> entries) {
    // Keep native order within each group. Never filter out an unknown ID.
    final result = <DistroCatalogEntryData>[];
    for (final ready in [true, false]) {
      for (final group in [...DistroGroup.values, null]) {
        result.addAll(entries.where(
          (e) => e.creatable == ready && groups[e.id] == group,
        ));
      }
    }
    return result;
  }
}
