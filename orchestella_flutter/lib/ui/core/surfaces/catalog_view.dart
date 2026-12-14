import 'package:material_ui/material_ui.dart';

import '../glass/traveling_glass_tabs.dart';
import '../theme/optical_tokens.dart';

/// Lazy rows let long names, error explanations and scaled text set card height.
class CatalogView extends StatelessWidget {
  const CatalogView({
    super.key,
    required this.scrollKey,
    required this.compact,
    required this.dockHeightReserve,
    required this.header,
    this.controller,
    this.beforeSearch,
    this.pinnedSearch,
    required this.itemCount,
    required this.itemBuilder,
  });

  final Key scrollKey;
  final bool compact;
  final double dockHeightReserve;
  final Widget header;
  final ScrollController? controller;
  final Widget? beforeSearch;
  final Widget? pinnedSearch;
  final int itemCount;
  final IndexedWidgetBuilder itemBuilder;

  @override
  Widget build(BuildContext context) {
    final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
    return LayoutBuilder(
      builder: (context, constraints) {
        final inset = ((constraints.maxWidth - 960) / 2).clamp(
          16.0,
          double.infinity,
        );
        final columns =
            constraints.maxWidth - 2 * inset >= 724 * scale.clamp(1, 2) ? 2 : 1;
        return CustomScrollView(
          key: scrollKey,
          controller: controller,
          keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
          slivers: [
            if (beforeSearch != null)
              SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.fromLTRB(
                    inset,
                    compact ? 8 : 14,
                    inset,
                    8,
                  ),
                  child: beforeSearch,
                ),
              ),
            if (pinnedSearch != null)
              PinnedHeaderSliver(
                child: RepaintBoundary(
                  child: Padding(
                    padding: EdgeInsets.symmetric(horizontal: inset),
                    child: pinnedSearch,
                  ),
                ),
              ),
            SliverPadding(
              padding: EdgeInsets.fromLTRB(
                inset,
                pinnedSearch != null
                    ? 8
                    : compact
                    ? 8
                    : 14,
                inset,
                0,
              ),
              sliver: SliverToBoxAdapter(child: header),
            ),
            SliverPadding(
              padding: EdgeInsets.fromLTRB(
                inset,
                0,
                inset,
                dockHeightReserve + 18,
              ),
              sliver: SliverList.builder(
                itemCount: (itemCount + columns - 1) ~/ columns,
                itemBuilder: (context, row) {
                  final first = row * columns;
                  return Padding(
                    padding: const EdgeInsets.only(bottom: 12),
                    child: columns == 1
                        ? itemBuilder(context, first)
                        : Row(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            spacing: 20,
                            children: [
                              Expanded(child: itemBuilder(context, first)),
                              Expanded(
                                child: first + 1 < itemCount
                                    ? itemBuilder(context, first + 1)
                                    : const SizedBox.shrink(),
                              ),
                            ],
                          ),
                  );
                },
              ),
            ),
          ],
        );
      },
    );
  }
}

class CatalogSearch extends StatelessWidget {
  const CatalogSearch({
    super.key,
    required this.fieldKey,
    this.clearKey,
    this.trailing,
    this.focusNode,
    required this.controller,
    required this.hint,
    required this.onQueryChanged,
    required this.filters,
  });

  final Key fieldKey;
  final Key? clearKey;
  final Widget? trailing;
  final FocusNode? focusNode;
  final TextEditingController controller;
  final String hint;
  final ValueChanged<String> onQueryChanged;
  final List<CatalogFilter> filters;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final outline = OutlineInputBorder(
      borderRadius: BorderRadius.circular(28),
      borderSide: OpticalTheme.plainSurfacesOf(context)
          ? BorderSide(color: theme.controlBorder)
          : BorderSide.none,
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        TextField(
          key: fieldKey,
          controller: controller,
          focusNode: focusNode,
          onChanged: onQueryChanged,
          textInputAction: TextInputAction.search,
          decoration: InputDecoration(
            hintText: hint,
            hintStyle: TextStyle(color: theme.textDim, fontSize: 14),
            prefixIcon: Icon(Icons.search_rounded, color: theme.textDim),
            suffixIcon: controller.text.isEmpty && trailing == null
                ? null
                : Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      if (controller.text.isNotEmpty)
                        Tooltip(
                          message: '清空搜索',
                          child: Semantics(
                            button: true,
                            child: InkWell(
                              key: clearKey,
                              customBorder: const CircleBorder(),
                              onTap: () {
                                controller.clear();
                                onQueryChanged('');
                                focusNode?.requestFocus();
                              },
                              child: SizedBox.square(
                                dimension: 48,
                                child: Icon(
                                  Icons.close_rounded,
                                  size: 20,
                                  color: theme.bubbleInk,
                                ),
                              ),
                            ),
                          ),
                        ),
                      ?trailing,
                    ],
                  ),
            filled: true,
            fillColor: theme.bubble,
            contentPadding: const EdgeInsets.symmetric(
              vertical: 12,
              horizontal: 18,
            ),
            border: outline,
            enabledBorder: outline,
            focusedBorder: outline.copyWith(
              borderSide: BorderSide(color: theme.focusRing, width: 2),
            ),
          ),
        ),
        if (filters.isNotEmpty) ...[
          const SizedBox(height: 8),
          CatalogFilterBar(children: filters),
        ],
      ],
    );
  }
}

/// Keep the glass in the section that owns the list. There is only one
/// indicator and every destination keeps its action, key and logical slot.
class CatalogFilterBar extends StatelessWidget {
  const CatalogFilterBar({super.key, required this.children});

  final List<CatalogFilter> children;

  @override
  Widget build(BuildContext context) {
    if (children.isEmpty) return const SizedBox.shrink();
    final selected = children.indexWhere((item) => item.selected);
    // A conditional filter (e.g. lightweight images) can disappear on reload.
    // Don't imply another filter was selected until the user chooses it.
    return TravelingGlassTabs(
      labels: [for (final entry in children) entry.label],
      itemKeys: [for (final entry in children) entry.key],
      selectedIndex: selected,
      onSelected: (i) => children[i].onTap(),
      compact: true,
    );
  }
}

@immutable
class CatalogFilter {
  const CatalogFilter({
    required this.key,
    required this.label,
    required this.selected,
    required this.onTap,
  });

  final Key key;
  final String label;
  final bool selected;
  final VoidCallback onTap;
}
