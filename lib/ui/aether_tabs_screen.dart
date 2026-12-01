import 'dart:convert';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'aether_i18n.dart';
import 'aether_theme.dart';
import 'aether_widgets.dart';

class AetherTabsGridScreen extends StatelessWidget {
  final List<BrowserTab> tabs;
  final int activeTabIndex;
  final Map<String, String> tabPreviews;
  final Function(int) onSelectTab;
  final Function(int) onCloseTab;
  final VoidCallback onNewTab;
  final VoidCallback? onNewIncognitoTab;
  final VoidCallback onCloseAll;
  final VoidCallback onCloseView;
  final VoidCallback onOpenSettings;

  const AetherTabsGridScreen({
    super.key,
    required this.tabs,
    required this.activeTabIndex,
    this.tabPreviews = const {},
    required this.onSelectTab,
    required this.onCloseTab,
    required this.onNewTab,
    this.onNewIncognitoTab,
    required this.onCloseAll,
    required this.onCloseView,
    required this.onOpenSettings,
  });

  String _cleanHost(String url) {
    final fallback = tr('New tab', 'Yeni sekme');
    if (url.trim().isEmpty) return fallback;
    try {
      final uri = Uri.parse(url);
      final host = uri.host.replaceFirst(RegExp(r'^www\.'), '');
      return host.isNotEmpty ? host : fallback;
    } catch (_) {
      return fallback;
    }
  }

  String _displayTabTitle(BrowserTab tab, String host) {
    if (tab.isHomePage || tab.title == 'Yeni Sekme' || tab.title == 'New Tab') {
      return tr('New Tab', 'Yeni Sekme');
    }
    return tab.title.isNotEmpty ? tab.title : host;
  }

  @override
  Widget build(BuildContext context) {
    return Container(
      color: AetherColors.obsidianBg,
      child: SafeArea(
        child: Column(
          children: [
            // Editorial Top Header
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 14),
              decoration: const BoxDecoration(
                color: AetherColors.consoleBg,
                border: Border(
                  bottom: BorderSide(color: AetherColors.glassBorder, width: 1),
                ),
              ),
              child: Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Row(
                    children: [
                      Text(
                        tr('Tabs', 'Sekmeler'),
                        style: const TextStyle(
                          fontSize: 18,
                          fontWeight: FontWeight.w700,
                          letterSpacing: -0.3,
                          color: AetherColors.alabasterText,
                        ),
                      ),
                      const SizedBox(width: 8),
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 8,
                          vertical: 2,
                        ),
                        decoration: BoxDecoration(
                          color: AetherColors.elevatedCard,
                          borderRadius: BorderRadius.circular(10),
                          border: Border.all(color: AetherColors.glassBorder),
                        ),
                        child: Text(
                          '${tabs.length}',
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            fontWeight: FontWeight.w600,
                            color: AetherColors.mutedSlateText,
                          ),
                        ),
                      ),
                    ],
                  ),
                  Row(
                    children: [
                      if (tabs.length > 1) ...[
                        AetherPressable(
                          onTap: onCloseAll,
                          child: Padding(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 10,
                              vertical: 8,
                            ),
                            child: Text(
                              tr('Close all', 'Tümünü kapat'),
                              style: const TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w500,
                                color: AetherColors.terracottaDanger,
                              ),
                            ),
                          ),
                        ),
                        const SizedBox(width: 4),
                      ],
                      AetherPressable(
                        onTap: onCloseView,
                        child: Container(
                          width: 36,
                          height: 36,
                          decoration: BoxDecoration(
                            color: AetherColors.elevatedCard,
                            shape: BoxShape.circle,
                            border: Border.all(color: AetherColors.glassBorder),
                          ),
                          child: const Icon(
                            Icons.close_rounded,
                            size: 18,
                            color: AetherColors.alabasterText,
                          ),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),

            // Tab Grid Body
            Expanded(
              child: Stack(
                children: [
                  LayoutBuilder(
                    builder: (context, constraints) {
                      final cols = constraints.maxWidth >= 600 ? 3 : 2;
                      return GridView.builder(
                        padding: const EdgeInsets.fromLTRB(16, 16, 16, 88),
                        gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                          crossAxisCount: cols,
                          crossAxisSpacing: 12,
                          mainAxisSpacing: 12,
                          childAspectRatio: 0.80,
                        ),
                        itemCount: tabs.length,
                        itemBuilder: (context, index) {
                          final tab = tabs[index];
                          final isActive = index == activeTabIndex;
                          final isIncognito = tab.id.startsWith('incognito_');
                          final host = _cleanHost(tab.url);

                          return Dismissible(
                            key: ValueKey('dismiss_${tab.id}'),
                            direction: DismissDirection.horizontal,
                            onDismissed: (_) => onCloseTab(index),
                            background: Container(
                              decoration: BoxDecoration(
                                color: AetherColors.terracottaDangerSoft,
                                borderRadius:
                                    BorderRadius.circular(AetherRadius.lg),
                                border: Border.all(
                                  color: AetherColors.terracottaDanger
                                      .withOpacity(0.45),
                                ),
                              ),
                              alignment: Alignment.centerLeft,
                              padding: const EdgeInsets.only(left: 16),
                              child: const Icon(
                                Icons.close_rounded,
                                color: AetherColors.terracottaDanger,
                                size: 22,
                              ),
                            ),
                            secondaryBackground: Container(
                              decoration: BoxDecoration(
                                color: AetherColors.terracottaDangerSoft,
                                borderRadius:
                                    BorderRadius.circular(AetherRadius.lg),
                                border: Border.all(
                                  color: AetherColors.terracottaDanger
                                      .withOpacity(0.45),
                                ),
                              ),
                              alignment: Alignment.centerRight,
                              padding: const EdgeInsets.only(right: 16),
                              child: const Icon(
                                Icons.close_rounded,
                                color: AetherColors.terracottaDanger,
                                size: 22,
                              ),
                            ),
                            child: AetherPressable(
                              enableHaptics: true,
                              onTap: () => onSelectTab(index),
                              child: AnimatedContainer(
                                duration: AetherMotion.ui,
                                curve: AetherMotion.easeOut,
                                decoration: BoxDecoration(
                                  color: AetherColors.graphiteSurface,
                                  borderRadius: BorderRadius.circular(
                                    AetherRadius.lg,
                                  ),
                                  border: Border.all(
                                    color: isActive
                                        ? (isIncognito
                                            ? AetherColors.sageProtected
                                            : AetherColors.alabasterText)
                                        : (isIncognito
                                            ? AetherColors.sageProtected
                                                .withOpacity(0.42)
                                            : AetherColors.glassBorder),
                                    width: isActive ? 1.5 : 1.0,
                                  ),
                                ),
                                child: ClipRRect(
                                  borderRadius: BorderRadius.circular(
                                    AetherRadius.lg - 1,
                                  ),
                                  child: Column(
                                    crossAxisAlignment:
                                        CrossAxisAlignment.stretch,
                                    children: [
                                      // Card Top Header
                                      Container(
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 10,
                                          vertical: 9,
                                        ),
                                        decoration: BoxDecoration(
                                          color: isIncognito
                                              ? AetherColors.sageProtectedSoft
                                              : AetherColors.elevatedCard,
                                          border: const Border(
                                            bottom: BorderSide(
                                              color: AetherColors.glassBorder,
                                            ),
                                          ),
                                        ),
                                        child: Row(
                                          children: [
                                            Icon(
                                              isIncognito
                                                  ? Icons.visibility_off_outlined
                                                  : tab.isHomePage
                                                      ? Icons.home_outlined
                                                      : Icons.public_rounded,
                                              size: 14,
                                              color: isIncognito
                                                  ? AetherColors.sageProtected
                                                  : isActive
                                                      ? AetherColors
                                                          .alabasterText
                                                      : AetherColors
                                                          .mutedSlateText,
                                            ),
                                            const SizedBox(width: 6),
                                            Expanded(
                                              child: Text(
                                                _displayTabTitle(tab, host),
                                                maxLines: 1,
                                                overflow: TextOverflow.ellipsis,
                                                style: TextStyle(
                                                  fontSize: 12,
                                                  fontWeight: isActive
                                                      ? FontWeight.w600
                                                      : FontWeight.w500,
                                                  color: AetherColors
                                                      .alabasterText,
                                                ),
                                              ),
                                            ),
                                            if (isIncognito) ...[
                                              const SizedBox(width: 4),
                                              Container(
                                                padding:
                                                    const EdgeInsets.symmetric(
                                                  horizontal: 5,
                                                  vertical: 1.5,
                                                ),
                                                decoration: BoxDecoration(
                                                  color: AetherColors
                                                      .sageProtected
                                                      .withOpacity(0.18),
                                                  borderRadius:
                                                      BorderRadius.circular(5),
                                                ),
                                                child: Text(
                                                  tr('Private', 'Gizli'),
                                                  style: const TextStyle(
                                                    fontSize: 9.5,
                                                    fontWeight: FontWeight.w600,
                                                    color: AetherColors
                                                        .sageProtected,
                                                  ),
                                                ),
                                              ),
                                            ],
                                            const SizedBox(width: 4),
                                            AetherPressable(
                                              onTap: () => onCloseTab(index),
                                              child: const Padding(
                                                padding: EdgeInsets.all(4),
                                                child: Icon(
                                                  Icons.close_rounded,
                                                  size: 14,
                                                  color: AetherColors
                                                      .mutedSlateText,
                                                ),
                                              ),
                                            ),
                                          ],
                                        ),
                                      ),

                                      // Preview Surface (Static Snapshot or Clean Fallback)
                                      Expanded(
                                        child: _buildTabPreviewBody(
                                          tab: tab,
                                          host: host,
                                          previewB64: isIncognito
                                              ? null
                                              : tabPreviews[tab.id],
                                        ),
                                      ),

                                      if (isActive)
                                        Container(
                                          padding: const EdgeInsets.symmetric(
                                            vertical: 5,
                                          ),
                                          color: AetherColors.elevatedCard,
                                          alignment: Alignment.center,
                                          child: Text(
                                            tr('Active tab', 'Etkin sekme'),
                                            style: const TextStyle(
                                              fontSize: 11,
                                              fontWeight: FontWeight.w600,
                                              color: AetherColors.alabasterText,
                                            ),
                                          ),
                                        ),
                                    ],
                                  ),
                                ),
                              ),
                            ),
                          );
                        },
                      );
                    },
                  ),

                  // Bottom Floating Action Buttons (New tab + New private tab)
                  Positioned(
                    left: 0,
                    right: 0,
                    bottom: 20,
                    child: Center(
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          AetherPressable(
                            enableHaptics: true,
                            onTap: onNewTab,
                            child: Container(
                              height: 44,
                              padding:
                                  const EdgeInsets.symmetric(horizontal: 20),
                              decoration: BoxDecoration(
                                color: AetherColors.primaryAction,
                                borderRadius:
                                    BorderRadius.circular(AetherRadius.xl),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  const Icon(
                                    Icons.add_rounded,
                                    size: 18,
                                    color: AetherColors.primaryActionInk,
                                  ),
                                  const SizedBox(width: 6),
                                  Text(
                                    tr('New tab', 'Yeni sekme'),
                                    style: const TextStyle(
                                      fontSize: 14,
                                      fontWeight: FontWeight.w600,
                                      color: AetherColors.primaryActionInk,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                          if (onNewIncognitoTab != null) ...[
                            const SizedBox(width: 10),
                            AetherPressable(
                              enableHaptics: true,
                              onTap: onNewIncognitoTab!,
                              child: Container(
                                height: 44,
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 16,
                                ),
                                decoration: BoxDecoration(
                                  color: AetherColors.consoleBg,
                                  borderRadius:
                                      BorderRadius.circular(AetherRadius.xl),
                                  border: Border.all(
                                    color: AetherColors.sageProtected
                                        .withOpacity(0.55),
                                  ),
                                ),
                                child: Row(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    const Icon(
                                      Icons.visibility_off_outlined,
                                      size: 17,
                                      color: AetherColors.sageProtected,
                                    ),
                                    const SizedBox(width: 6),
                                    Text(
                                      tr('Private', 'Gizli'),
                                      style: const TextStyle(
                                        fontSize: 13.5,
                                        fontWeight: FontWeight.w600,
                                        color: AetherColors.alabasterText,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            ),
                          ],
                        ],
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildTabPreviewBody({
    required BrowserTab tab,
    required String host,
    required String? previewB64,
  }) {
    if (!tab.isHomePage && previewB64 != null && previewB64.isNotEmpty) {
      try {
        final Uint8List bytes = base64Decode(previewB64);
        return Stack(
          fit: StackFit.expand,
          children: [
            Image.memory(
              bytes,
              fit: BoxFit.cover,
              alignment: Alignment.topCenter,
              gaplessPlayback: true,
              errorBuilder: (_, __, ___) => _buildFallbackPreview(tab, host),
            ),
            Positioned(
              left: 0,
              right: 0,
              bottom: 0,
              child: Container(
                padding: const EdgeInsets.fromLTRB(8, 16, 8, 6),
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: [
                      Colors.transparent,
                      AetherColors.obsidianBg.withOpacity(0.85),
                    ],
                  ),
                ),
                child: Text(
                  host,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(
                    fontSize: 10.5,
                    fontWeight: FontWeight.w600,
                    color: AetherColors.alabasterText,
                  ),
                ),
              ),
            ),
          ],
        );
      } catch (_) {}
    }
    return _buildFallbackPreview(tab, host);
  }

  Widget _buildFallbackPreview(BrowserTab tab, String host) {
    final isIncognito = tab.id.startsWith('incognito_');
    return Container(
      padding: const EdgeInsets.all(14),
      color: AetherColors.obsidianBg,
      child: Column(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          if (isIncognito)
            const Padding(
              padding: EdgeInsets.only(bottom: 8),
              child: Icon(
                Icons.visibility_off_outlined,
                size: 24,
                color: AetherColors.sageProtected,
              ),
            )
          else if (tab.isHomePage)
            const Padding(
              padding: EdgeInsets.only(bottom: 8),
              child: Icon(
                Icons.explore_outlined,
                size: 24,
                color: AetherColors.mutedSlateText,
              ),
            ),
          Text(
            host,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            textAlign: TextAlign.center,
            style: const TextStyle(
              fontSize: 13.5,
              fontWeight: FontWeight.w600,
              color: AetherColors.alabasterText,
            ),
          ),
          if (tab.url.isNotEmpty) ...[
            const SizedBox(height: 6),
            Text(
              tab.url,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              textAlign: TextAlign.center,
              style: const TextStyle(
                fontFamily: 'monospace',
                fontSize: 10,
                color: AetherColors.mutedSlateText,
              ),
            ),
          ],
        ],
      ),
    );
  }
}
