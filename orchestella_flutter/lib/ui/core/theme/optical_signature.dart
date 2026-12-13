import '../../../data/bridge/orchestella_bridge.g.dart';
import 'optical_tokens.dart';
import 'theme_catalog.dart';

/// Resolve a saved or imported slot before falling back to the catalog.
abstract final class OpticalSignature {
  static String nameOf(OpticalThemeData theme, ThemeTokens? tokens) {
    final id = theme.themeId;
    if (id.startsWith('custom:') && tokens != null) {
      final slot = (int.tryParse(id.substring(7)) ?? 0) - 1;
      if (slot >= 0 && slot < tokens.customSlots.length) {
        final name = tokens.customSlots[slot]?.name.trim();
        if (name != null && name.isNotEmpty) return name;
      }
    }
    return OrchestellaThemeCatalog.byId(id)?.displayName ?? '自定义配色';
  }
}
