import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'aether_i18n.dart';
import 'aether_theme.dart';
import 'aether_widgets.dart';

class _CachedPreview {
  final String raw;
  final Uint8List bytes;

  const _CachedPreview(this.raw, this.bytes);
}

class _TabGridEntry {
  final int index;
  final BrowserTab tab;

  const _TabGridEntry({required this.index, required this.tab});
}

class _DragTelemetry {
  final double progress;
  final double dir;
  final bool reached;

  const _DragTelemetry({
    this.progress = 0.0,
    this.dir = 0.0,
    this.reached = false,
  });
}

class AetherTabsGridScreen extends StatefulWidget {
  final List<BrowserTab> tabs;
  final int activeTabIndex;
  final Map<String, String> tabPreviews;
  final Function(int) onSelectTab;
  final Function(int) onCloseTab;
  final VoidCallback onNewTab;
  final VoidCallback? onNewIncognitoTab;
  final VoidCallback onCloseAll;
  final VoidCallback? onCloseAllPrivate;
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
    this.onCloseAllPrivate,
    required this.onCloseView,
    required this.onOpenSettings,
  });

  @override
  State<AetherTabsGridScreen> createState() => _AetherTabsGridScreenState();
}

class _AetherTabsGridScreenState extends State<AetherTabsGridScreen> {
  late bool _showPrivatePage;
  final Map<String, _CachedPreview> _previewCache = {};

  bool _isIncognito(BrowserTab tab) => tab.id.startsWith('incognito_');

  @override
  void initState() {
    super.initState();
    final safeIdx = widget.tabs.isEmpty
        ? -1
        : widget.activeTabIndex.clamp(0, widget.tabs.length - 1);
    _showPrivatePage = safeIdx >= 0 && _isIncognito(widget.tabs[safeIdx]);
  }

  @override
  void didUpdateWidget(covariant AetherTabsGridScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    final activeIds = widget.tabs.map((t) => t.id).toSet();
    _previewCache.removeWhere((id, _) => !activeIds.contains(id));

    // If active tab switched into incognito via creation or selection, keep header aligned
    if (oldWidget.activeTabIndex != widget.activeTabIndex &&
        widget.activeTabIndex >= 0 &&
        widget.activeTabIndex < widget.tabs.length) {
      final activeIsPrivate = _isIncognito(widget.tabs[widget.activeTabIndex]);
      if (oldWidget.tabs.length != widget.tabs.length && activeIsPrivate) {
        _showPrivatePage = true;
      }
    }
  }

  Uint8List? _decodedPreviewFor(BrowserTab tab) {
    if (tab.isHomePage || _isIncognito(tab)) return null;
    final raw = widget.tabPreviews[tab.id];
    if (raw == null || raw.isEmpty) return null;
    final cached = _previewCache[tab.id];
    if (cached != null && identical(cached.raw, raw)) {
      return cached.bytes;
    }
    if (cached != null && cached.raw == raw) {
      return cached.bytes;
    }
    try {
      final decoded = base64Decode(raw);
      _previewCache[tab.id] = _CachedPreview(raw, decoded);
      return decoded;
    } catch (_) {
      return null;
    }
  }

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

  void _switchPage(bool toPrivate) {
    if (_showPrivatePage == toPrivate) return;
    HapticFeedback.selectionClick();
    setState(() => _showPrivatePage = toPrivate);
  }

  @override
  Widget build(BuildContext context) {
    final normalEntries = <_TabGridEntry>[];
    final privateEntries = <_TabGridEntry>[];

    for (var i = 0; i < widget.tabs.length; i++) {
      final tab = widget.tabs[i];
      final entry = _TabGridEntry(index: i, tab: tab);
      if (_isIncognito(tab)) {
        privateEntries.add(entry);
      } else {
        normalEntries.add(entry);
      }
    }

    final currentEntries = _showPrivatePage ? privateEntries : normalEntries;
    final canCloseAllCurrent = _showPrivatePage
        ? (privateEntries.isNotEmpty && widget.onCloseAllPrivate != null)
        : normalEntries.length > 1;

    return Container(
      color: AetherColors.obsidianBg,
      child: SafeArea(
        child: Column(
          children: [
            // Top Header with Segmented Switcher (Normal | Private)
            Container(
              padding: const EdgeInsets.fromLTRB(16, 12, 16, 12),
              decoration: const BoxDecoration(
                color: AetherColors.consoleBg,
                border: Border(
                  bottom: BorderSide(color: AetherColors.glassBorder, width: 1),
                ),
              ),
              child: Row(
                children: [
                  Expanded(
                    child: _TabsModeSegmentedBar(
                      showPrivate: _showPrivatePage,
                      normalCount: normalEntries.length,
                      privateCount: privateEntries.length,
                      onSelectNormal: () => _switchPage(false),
                      onSelectPrivate: () => _switchPage(true),
                    ),
                  ),
                  const SizedBox(width: 10),
                  AnimatedSwitcher(
                    duration: const Duration(milliseconds: 180),
                    child: canCloseAllCurrent
                        ? AetherPressable(
                            key: ValueKey('close_all_$_showPrivatePage'),
                            onTap: _showPrivatePage
                                ? widget.onCloseAllPrivate!
                                : widget.onCloseAll,
                            child: Padding(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 8,
                                vertical: 8,
                              ),
                              child: Text(
                                _showPrivatePage
                                    ? tr('Close private', 'Gizlileri kapat')
                                    : tr('Close all', 'Tümünü kapat'),
                                style: const TextStyle(
                                  fontSize: 12.5,
                                  fontWeight: FontWeight.w500,
                                  color: AetherColors.terracottaDanger,
                                ),
                              ),
                            ),
                          )
                        : const SizedBox.shrink(),
                  ),
                  const SizedBox(width: 4),
                  AetherPressable(
                    onTap: widget.onCloseView,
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
            ),

            // Separated Normal / Private Tab Screen Body
            Expanded(
              child: Stack(
                children: [
                  AnimatedSwitcher(
                    duration: const Duration(milliseconds: 240),
                    switchInCurve: AetherMotion.easeOut,
                    switchOutCurve: Curves.easeInCubic,
                    transitionBuilder: (child, anim) {
                      final isPrivateKey =
                          child.key == const ValueKey('private_tabs_page');
                      final beginOffset = isPrivateKey
                          ? const Offset(0.06, 0.0)
                          : const Offset(-0.06, 0.0);
                      return FadeTransition(
                        opacity: anim,
                        child: SlideTransition(
                          position: Tween<Offset>(
                            begin: beginOffset,
                            end: Offset.zero,
                          ).animate(anim),
                          child: child,
                        ),
                      );
                    },
                    child: _showPrivatePage && privateEntries.isEmpty
                        ? _PrivateTabsEmptyState(
                            key: const ValueKey('private_tabs_page'),
                            onCreatePrivateTab: widget.onNewIncognitoTab,
                          )
                        : KeyedSubtree(
                            key: ValueKey(
                              _showPrivatePage
                                  ? 'private_tabs_page'
                                  : 'normal_tabs_page',
                            ),
                            child: LayoutBuilder(
                              builder: (context, constraints) {
                                final cols = constraints.maxWidth >= 600 ? 3 : 2;
                                return GridView.builder(
                                  padding: const EdgeInsets.fromLTRB(
                                    16,
                                    16,
                                    16,
                                    94,
                                  ),
                                  gridDelegate:
                                      SliverGridDelegateWithFixedCrossAxisCount(
                                    crossAxisCount: cols,
                                    crossAxisSpacing: 12,
                                    mainAxisSpacing: 12,
                                    childAspectRatio: 0.80,
                                  ),
                                  itemCount: currentEntries.length,
                                  itemBuilder: (context, gridIdx) {
                                    final entry = currentEntries[gridIdx];
                                    final tab = entry.tab;
                                    final isActive =
                                        entry.index == widget.activeTabIndex;
                                    final host = _cleanHost(tab.url);

                                    return _SwipeableTabCard(
                                      key: ValueKey('card_${tab.id}'),
                                      tab: tab,
                                      displayTitle: _displayTabTitle(tab, host),
                                      host: host,
                                      isActive: isActive,
                                      isIncognito: _showPrivatePage,
                                      previewBytes: _decodedPreviewFor(tab),
                                      onSelect: () =>
                                          widget.onSelectTab(entry.index),
                                      onClose: () =>
                                          widget.onCloseTab(entry.index),
                                    );
                                  },
                                );
                              },
                            ),
                          ),
                  ),

                  // Contextual Bottom Floating Action Button
                  if (!_showPrivatePage || privateEntries.isNotEmpty)
                    Positioned(
                      left: 0,
                      right: 0,
                      bottom: 20,
                      child: Center(
                        child: AnimatedSwitcher(
                          duration: AetherMotion.ui,
                          switchInCurve: AetherMotion.easeOut,
                          child: _showPrivatePage
                              ? (widget.onNewIncognitoTab != null
                                  ? AetherPressable(
                                      key: const ValueKey('fab_private'),
                                      enableHaptics: true,
                                      onTap: widget.onNewIncognitoTab!,
                                      child: Container(
                                        height: 44,
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 20,
                                        ),
                                        decoration: BoxDecoration(
                                          color: AetherColors.consoleBg,
                                          borderRadius: BorderRadius.circular(
                                            AetherRadius.xl,
                                          ),
                                          border: Border.all(
                                            color: AetherColors.sageProtected
                                                .withValues(alpha: 0.65),
                                            width: 1.2,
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
                                            const SizedBox(width: 8),
                                            Text(
                                              tr(
                                                'New private tab',
                                                'Yeni gizli sekme',
                                              ),
                                              style: const TextStyle(
                                                fontSize: 13.5,
                                                fontWeight: FontWeight.w600,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ),
                                          ],
                                        ),
                                      ),
                                    )
                                  : const SizedBox.shrink())
                              : AetherPressable(
                                  key: const ValueKey('fab_normal'),
                                  enableHaptics: true,
                                  onTap: widget.onNewTab,
                                  child: Container(
                                    height: 44,
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 22,
                                    ),
                                    decoration: BoxDecoration(
                                      color: AetherColors.primaryAction,
                                      borderRadius: BorderRadius.circular(
                                        AetherRadius.xl,
                                      ),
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
                                            color:
                                                AetherColors.primaryActionInk,
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                ),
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
}

class _TabsModeSegmentedBar extends StatelessWidget {
  final bool showPrivate;
  final int normalCount;
  final int privateCount;
  final VoidCallback onSelectNormal;
  final VoidCallback onSelectPrivate;

  const _TabsModeSegmentedBar({
    required this.showPrivate,
    required this.normalCount,
    required this.privateCount,
    required this.onSelectNormal,
    required this.onSelectPrivate,
  });

  @override
  Widget build(BuildContext context) {
    return Container(
      height: 40,
      padding: const EdgeInsets.all(3),
      decoration: BoxDecoration(
        color: AetherColors.graphiteSurface,
        borderRadius: BorderRadius.circular(AetherRadius.md),
        border: Border.all(color: AetherColors.glassBorder),
      ),
      child: LayoutBuilder(
        builder: (context, constraints) {
          final halfWidth = constraints.maxWidth / 2;
          return Stack(
            children: [
              AnimatedAlign(
                duration: const Duration(milliseconds: 220),
                curve: AetherMotion.easeOut,
                alignment:
                    showPrivate ? Alignment.centerRight : Alignment.centerLeft,
                child: AnimatedContainer(
                  duration: const Duration(milliseconds: 220),
                  curve: AetherMotion.easeOut,
                  width: halfWidth,
                  height: double.infinity,
                  decoration: BoxDecoration(
                    color: showPrivate
                        ? AetherColors.sageProtectedSoft
                        : AetherColors.elevatedCard,
                    borderRadius: BorderRadius.circular(AetherRadius.sm + 1),
                    border: Border.all(
                      color: showPrivate
                          ? AetherColors.sageProtected.withValues(alpha: 0.45)
                          : AetherColors.hairlineStrong.withValues(alpha: 0.55),
                    ),
                  ),
                ),
              ),
              Row(
                children: [
                  Expanded(
                    child: GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: onSelectNormal,
                      child: Center(
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Icon(
                              Icons.layers_outlined,
                              size: 14,
                              color: !showPrivate
                                  ? AetherColors.alabasterText
                                  : AetherColors.mutedSlateText,
                            ),
                            const SizedBox(width: 5),
                            Flexible(
                              child: Text(
                                tr('Tabs', 'Sekmeler'),
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(
                                  fontSize: 12.5,
                                  fontWeight: !showPrivate
                                      ? FontWeight.w600
                                      : FontWeight.w500,
                                  color: !showPrivate
                                      ? AetherColors.alabasterText
                                      : AetherColors.mutedSlateText,
                                ),
                              ),
                            ),
                            const SizedBox(width: 5),
                            Text(
                              '$normalCount',
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11,
                                fontWeight: FontWeight.w600,
                                color: !showPrivate
                                    ? AetherColors.alabasterText
                                    : AetherColors.subtleText,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                  Expanded(
                    child: GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: onSelectPrivate,
                      child: Center(
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Icon(
                              Icons.visibility_off_outlined,
                              size: 14,
                              color: showPrivate
                                  ? AetherColors.sageProtected
                                  : AetherColors.mutedSlateText,
                            ),
                            const SizedBox(width: 5),
                            Flexible(
                              child: Text(
                                tr('Private', 'Gizli'),
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(
                                  fontSize: 12.5,
                                  fontWeight: showPrivate
                                      ? FontWeight.w600
                                      : FontWeight.w500,
                                  color: showPrivate
                                      ? AetherColors.alabasterText
                                      : AetherColors.mutedSlateText,
                                ),
                              ),
                            ),
                            const SizedBox(width: 5),
                            Text(
                              '$privateCount',
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11,
                                fontWeight: FontWeight.w600,
                                color: showPrivate
                                    ? AetherColors.sageProtected
                                    : AetherColors.subtleText,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ],
              ),
            ],
          );
        },
      ),
    );
  }
}

class _PrivateTabsEmptyState extends StatelessWidget {
  final VoidCallback? onCreatePrivateTab;

  const _PrivateTabsEmptyState({super.key, required this.onCreatePrivateTab});

  @override
  Widget build(BuildContext context) {
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.symmetric(horizontal: 28, vertical: 24),
        child: Container(
          constraints: const BoxConstraints(maxWidth: 380),
          padding: const EdgeInsets.all(24),
          decoration: BoxDecoration(
            color: AetherColors.consoleBg,
            borderRadius: BorderRadius.circular(AetherRadius.xl),
            border: Border.all(
              color: AetherColors.sageProtected.withValues(alpha: 0.28),
            ),
          ),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Container(
                width: 54,
                height: 54,
                decoration: BoxDecoration(
                  color: AetherColors.sageProtectedSoft,
                  shape: BoxShape.circle,
                  border: Border.all(
                    color: AetherColors.sageProtected.withValues(alpha: 0.45),
                  ),
                ),
                child: const Icon(
                  Icons.visibility_off_outlined,
                  size: 24,
                  color: AetherColors.sageProtected,
                ),
              ),
              const SizedBox(height: 16),
              Text(
                tr('Private Browsing', 'Gizli Sekme Alanı'),
                textAlign: TextAlign.center,
                style: const TextStyle(
                  fontSize: 17,
                  fontWeight: FontWeight.w700,
                  letterSpacing: -0.2,
                  color: AetherColors.alabasterText,
                ),
              ),
              const SizedBox(height: 8),
              Text(
                tr(
                  'Isolated WebView profile: cookies, history and DOM storage wipe when closed. Downloads route encrypted into Private Vault.',
                  'Yalıtılmış WebView profili: çerezler, geçmiş ve yerel depolama kapatılınca silinir. İndirmeler şifreli olarak Gizli Kasa’ya kaydedilir.',
                ),
                textAlign: TextAlign.center,
                style: const TextStyle(
                  fontSize: 12.5,
                  height: 1.48,
                  color: AetherColors.mutedSlateText,
                ),
              ),
              if (onCreatePrivateTab != null) ...[
                const SizedBox(height: 20),
                AetherPressable(
                  enableHaptics: true,
                  onTap: onCreatePrivateTab!,
                  child: Container(
                    height: 44,
                    padding: const EdgeInsets.symmetric(horizontal: 20),
                    decoration: BoxDecoration(
                      color: AetherColors.sageProtectedSoft,
                      borderRadius: BorderRadius.circular(AetherRadius.md),
                      border: Border.all(
                        color:
                            AetherColors.sageProtected.withValues(alpha: 0.60),
                      ),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        const Icon(
                          Icons.add_rounded,
                          size: 18,
                          color: AetherColors.sageProtected,
                        ),
                        const SizedBox(width: 6),
                        Text(
                          tr('Open private tab', 'Gizli sekme aç'),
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
    );
  }
}

class _SwipeableTabCard extends StatefulWidget {
  final BrowserTab tab;
  final String displayTitle;
  final String host;
  final bool isActive;
  final bool isIncognito;
  final Uint8List? previewBytes;
  final VoidCallback onSelect;
  final VoidCallback onClose;

  const _SwipeableTabCard({
    super.key,
    required this.tab,
    required this.displayTitle,
    required this.host,
    required this.isActive,
    required this.isIncognito,
    required this.previewBytes,
    required this.onSelect,
    required this.onClose,
  });

  @override
  State<_SwipeableTabCard> createState() => _SwipeableTabCardState();
}

class _SwipeableTabCardState extends State<_SwipeableTabCard> {
  final ValueNotifier<_DragTelemetry> _drag =
      ValueNotifier(const _DragTelemetry());
  bool _lastReached = false;
  bool _isTapClosing = false;
  bool _closeDispatched = false;

  @override
  void dispose() {
    _drag.dispose();
    super.dispose();
  }

  void _triggerAnimatedClose() {
    if (_isTapClosing || _closeDispatched) return;
    HapticFeedback.lightImpact();
    setState(() => _isTapClosing = true);
    Future.delayed(const Duration(milliseconds: 145), () {
      if (!mounted || _closeDispatched) return;
      _closeDispatched = true;
      widget.onClose();
    });
  }

  @override
  Widget build(BuildContext context) {
    return RepaintBoundary(
      child: AnimatedScale(
        scale: _isTapClosing ? 0.86 : 1.0,
        duration: const Duration(milliseconds: 145),
        curve: Curves.easeInCubic,
        child: AnimatedOpacity(
          opacity: _isTapClosing ? 0.0 : 1.0,
          duration: const Duration(milliseconds: 145),
          child: Dismissible(
            key: ValueKey('dismiss_${widget.tab.id}'),
            direction: DismissDirection.horizontal,
            dismissThresholds: const {DismissDirection.horizontal: 0.34},
            movementDuration: const Duration(milliseconds: 220),
            resizeDuration: const Duration(milliseconds: 220),
            onUpdate: (details) {
              final reached = details.reached;
              if (reached && !_lastReached) {
                HapticFeedback.selectionClick();
              }
              _lastReached = reached;
              final dir = details.direction == DismissDirection.startToEnd
                  ? 1.0
                  : details.direction == DismissDirection.endToStart
                      ? -1.0
                      : 0.0;
              _drag.value = _DragTelemetry(
                progress: details.progress.clamp(0.0, 1.0),
                dir: dir,
                reached: reached,
              );
            },
            onDismissed: (_) {
              if (_closeDispatched) return;
              _closeDispatched = true;
              HapticFeedback.mediumImpact();
              widget.onClose();
            },
            background: _SwipeDismissBackdrop(
              alignment: Alignment.centerLeft,
              telemetry: _drag,
            ),
            secondaryBackground: _SwipeDismissBackdrop(
              alignment: Alignment.centerRight,
              telemetry: _drag,
            ),
            child: ValueListenableBuilder<_DragTelemetry>(
              valueListenable: _drag,
              builder: (context, t, child) {
                final scale = 1.0 - (t.progress * 0.055);
                final angle = t.dir * t.progress * 0.055;
                final opacity = (1.0 - t.progress * 0.32).clamp(0.62, 1.0);
                return Transform.rotate(
                  angle: angle,
                  child: Transform.scale(
                    scale: scale,
                    child: Opacity(opacity: opacity, child: child),
                  ),
                );
              },
              child: AetherPressable(
                enableHaptics: true,
                onTap: widget.onSelect,
                child: AnimatedContainer(
                  duration: AetherMotion.ui,
                  curve: AetherMotion.easeOut,
                  decoration: BoxDecoration(
                    color: AetherColors.graphiteSurface,
                    borderRadius: BorderRadius.circular(AetherRadius.lg),
                    border: Border.all(
                      color: widget.isActive
                          ? (widget.isIncognito
                              ? AetherColors.sageProtected
                              : AetherColors.alabasterText)
                          : (widget.isIncognito
                              ? AetherColors.sageProtected
                                  .withValues(alpha: 0.42)
                              : AetherColors.glassBorder),
                      width: widget.isActive ? 1.5 : 1.0,
                    ),
                  ),
                  child: ClipRRect(
                    borderRadius: BorderRadius.circular(AetherRadius.lg - 1),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        // Card Top Header
                        Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 10,
                            vertical: 9,
                          ),
                          decoration: BoxDecoration(
                            color: widget.isIncognito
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
                                widget.isIncognito
                                    ? Icons.visibility_off_outlined
                                    : widget.tab.isHomePage
                                        ? Icons.home_outlined
                                        : Icons.public_rounded,
                                size: 14,
                                color: widget.isIncognito
                                    ? AetherColors.sageProtected
                                    : widget.isActive
                                        ? AetherColors.alabasterText
                                        : AetherColors.mutedSlateText,
                              ),
                              const SizedBox(width: 6),
                              Expanded(
                                child: Text(
                                  widget.displayTitle,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    fontSize: 12,
                                    fontWeight: widget.isActive
                                        ? FontWeight.w600
                                        : FontWeight.w500,
                                    color: AetherColors.alabasterText,
                                  ),
                                ),
                              ),
                              if (widget.isIncognito) ...[
                                const SizedBox(width: 4),
                                Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 5,
                                    vertical: 1.5,
                                  ),
                                  decoration: BoxDecoration(
                                    color: AetherColors.sageProtected
                                        .withValues(alpha: 0.18),
                                    borderRadius: BorderRadius.circular(5),
                                  ),
                                  child: Text(
                                    tr('Private', 'Gizli'),
                                    style: const TextStyle(
                                      fontSize: 9.5,
                                      fontWeight: FontWeight.w600,
                                      color: AetherColors.sageProtected,
                                    ),
                                  ),
                                ),
                              ],
                              const SizedBox(width: 4),
                              AetherPressable(
                                onTap: _triggerAnimatedClose,
                                child: const Padding(
                                  padding: EdgeInsets.all(4),
                                  child: Icon(
                                    Icons.close_rounded,
                                    size: 14,
                                    color: AetherColors.mutedSlateText,
                                  ),
                                ),
                              ),
                            ],
                          ),
                        ),

                        // Preview Surface (Cached Bytes or Clean Fallback)
                        Expanded(
                          child: _TabPreviewSurface(
                            tab: widget.tab,
                            host: widget.host,
                            isIncognito: widget.isIncognito,
                            previewBytes: widget.previewBytes,
                          ),
                        ),

                        if (widget.isActive)
                          Container(
                            padding: const EdgeInsets.symmetric(vertical: 5),
                            color: widget.isIncognito
                                ? AetherColors.sageProtectedSoft
                                : AetherColors.elevatedCard,
                            alignment: Alignment.center,
                            child: Text(
                              tr('Active tab', 'Etkin sekme'),
                              style: TextStyle(
                                fontSize: 11,
                                fontWeight: FontWeight.w600,
                                color: widget.isIncognito
                                    ? AetherColors.sageProtected
                                    : AetherColors.alabasterText,
                              ),
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _SwipeDismissBackdrop extends StatelessWidget {
  final Alignment alignment;
  final ValueNotifier<_DragTelemetry> telemetry;

  const _SwipeDismissBackdrop({
    required this.alignment,
    required this.telemetry,
  });

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<_DragTelemetry>(
      valueListenable: telemetry,
      builder: (context, t, _) {
        final normalized = (t.progress / 0.34).clamp(0.0, 1.0);
        final iconScale = t.reached ? 1.06 : (0.76 + normalized * 0.24);
        return Container(
          decoration: BoxDecoration(
            color: AetherColors.terracottaDangerSoft.withValues(
              alpha: 0.45 + normalized * 0.55,
            ),
            borderRadius: BorderRadius.circular(AetherRadius.lg),
            border: Border.all(
              color: AetherColors.terracottaDanger.withValues(
                alpha: t.reached ? 0.72 : (0.20 + normalized * 0.30),
              ),
            ),
          ),
          alignment: alignment,
          padding: const EdgeInsets.symmetric(horizontal: 16),
          child: Transform.scale(
            scale: iconScale,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  width: 36,
                  height: 36,
                  decoration: BoxDecoration(
                    color: t.reached
                        ? AetherColors.terracottaDanger
                        : AetherColors.terracottaDanger.withValues(alpha: 0.16),
                    shape: BoxShape.circle,
                  ),
                  child: Icon(
                    Icons.delete_outline_rounded,
                    size: 18,
                    color: t.reached
                        ? AetherColors.primaryActionInk
                        : AetherColors.terracottaDanger,
                  ),
                ),
                const SizedBox(height: 4),
                Text(
                  tr('Close', 'Kapat'),
                  style: TextStyle(
                    fontSize: 10,
                    fontWeight: FontWeight.w600,
                    color: AetherColors.terracottaDanger.withValues(
                      alpha: 0.6 + normalized * 0.4,
                    ),
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }
}

class _TabPreviewSurface extends StatelessWidget {
  final BrowserTab tab;
  final String host;
  final bool isIncognito;
  final Uint8List? previewBytes;

  const _TabPreviewSurface({
    required this.tab,
    required this.host,
    required this.isIncognito,
    required this.previewBytes,
  });

  @override
  Widget build(BuildContext context) {
    final bytes = previewBytes;
    if (!tab.isHomePage && bytes != null && bytes.isNotEmpty) {
      return Stack(
        fit: StackFit.expand,
        children: [
          Image.memory(
            bytes,
            fit: BoxFit.cover,
            alignment: Alignment.topCenter,
            gaplessPlayback: true,
            errorBuilder: (_, __, ___) => _FallbackPreview(
              tab: tab,
              host: host,
              isIncognito: isIncognito,
            ),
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
                    AetherColors.obsidianBg.withValues(alpha: 0.85),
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
    }
    return _FallbackPreview(tab: tab, host: host, isIncognito: isIncognito);
  }
}

class _FallbackPreview extends StatelessWidget {
  final BrowserTab tab;
  final String host;
  final bool isIncognito;

  const _FallbackPreview({
    required this.tab,
    required this.host,
    required this.isIncognito,
  });

  @override
  Widget build(BuildContext context) {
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
