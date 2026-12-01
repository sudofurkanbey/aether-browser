import 'dart:async';
import 'package:flutter/material.dart';
import 'aether_i18n.dart';
import 'aether_theme.dart';
import 'aether_widgets.dart';

class AetherHomeScreen extends StatefulWidget {
  final Function(String) onOpenUrl;
  final VoidCallback onFocusSearch;
  final bool isShieldRunning;
  final bool isSystemVpnActive;
  final ValueChanged<bool> onToggleSystemVpn;
  final int fragmentedCount;
  final int blockedCount;
  final int usedHeapMb;
  final List<FrequentDomainEntry> frequentDomains;
  final ValueChanged<String> onRemoveFrequentDomain;
  final VoidCallback onOpenSettings;
  final List<Map<String, dynamic>> bookmarks;
  final VoidCallback onAddBookmark;
  final VoidCallback onManageBookmarks;

  const AetherHomeScreen({
    super.key,
    required this.onOpenUrl,
    required this.onFocusSearch,
    required this.isShieldRunning,
    required this.isSystemVpnActive,
    required this.onToggleSystemVpn,
    required this.fragmentedCount,
    required this.blockedCount,
    required this.usedHeapMb,
    required this.frequentDomains,
    required this.onRemoveFrequentDomain,
    required this.onOpenSettings,
    this.bookmarks = const [],
    required this.onAddBookmark,
    required this.onManageBookmarks,
  });

  @override
  State<AetherHomeScreen> createState() => _AetherHomeScreenState();
}

class _AetherHomeScreenState extends State<AetherHomeScreen>
    with SingleTickerProviderStateMixin {
  late final AnimationController _enterController;
  late final Animation<double> _headerFade;
  late final Animation<Offset> _headerSlide;
  late final Animation<double> _gridFade;
  late final Animation<Offset> _gridSlide;
  late final Animation<double> _cardFade;
  late final Animation<Offset> _cardSlide;
  Timer? _clockTimer;
  DateTime _now = DateTime.now();

  static const List<String> _trDays = [
    'Pzt',
    'Sal',
    'Çar',
    'Per',
    'Cum',
    'Cmt',
    'Paz',
  ];

  static const List<String> _trMonths = [
    'Oca',
    'Şub',
    'Mar',
    'Nis',
    'May',
    'Haz',
    'Tem',
    'Ağu',
    'Eyl',
    'Eki',
    'Kas',
    'Ara',
  ];

  static const List<String> _enDays = [
    'Mon',
    'Tue',
    'Wed',
    'Thu',
    'Fri',
    'Sat',
    'Sun',
  ];

  static const List<String> _enMonths = [
    'Jan',
    'Feb',
    'Mar',
    'Apr',
    'May',
    'Jun',
    'Jul',
    'Aug',
    'Sep',
    'Oct',
    'Nov',
    'Dec',
  ];

  String _formattedDateTime() {
    final String hh = _now.hour.toString().padLeft(2, '0');
    final String mm = _now.minute.toString().padLeft(2, '0');
    final days = AetherI18n.isTr ? _trDays : _enDays;
    final months = AetherI18n.isTr ? _trMonths : _enMonths;
    final String dayName = days[(_now.weekday - 1).clamp(0, 6)];
    final String monthName = months[(_now.month - 1).clamp(0, 11)];
    return '$hh:$mm · $dayName, ${_now.day} $monthName';
  }

  String _greetingLabel() {
    final h = _now.hour;
    if (h >= 5 && h < 12) return tr('Good morning', 'Günaydın');
    if (h >= 12 && h < 18) return tr('Good afternoon', 'İyi günler');
    if (h >= 18 && h < 22) return tr('Good evening', 'İyi akşamlar');
    return tr('Good night', 'İyi geceler');
  }

  String? _brandIdForUrl(String url) {
    try {
      final host = Uri.parse(url).host.toLowerCase().replaceFirst(RegExp(r'^www\.'), '');
      if (host == 'temu.com' || host.endsWith('.temu.com')) return 'temu';
      if (host == 'discord.com' || host.endsWith('.discord.com')) return 'discord';
      if (host == 'youtube.com' || host.endsWith('.youtube.com') || host == 'youtu.be') return 'youtube';
      if (host == 'x.com' || host == 'twitter.com' || host.endsWith('.x.com')) return 'x';
      if (host == 'google.com' || host.endsWith('.google.com')) return 'google';
      if (host == 'github.com' || host.endsWith('.github.com')) return 'github';
      if (host == 'reddit.com' || host.endsWith('.reddit.com')) return 'reddit';
      if (host == 'twitch.tv' || host.endsWith('.twitch.tv')) return 'twitch';
    } catch (_) {}
    return null;
  }

  String _monogramLetter(String title, String url) {
    final t = title.trim();
    if (t.isNotEmpty) return t[0].toUpperCase();
    try {
      final h = Uri.parse(url).host.replaceFirst(RegExp(r'^www\.'), '');
      if (h.isNotEmpty) return h[0].toUpperCase();
    } catch (_) {}
    return 'A';
  }

  @override
  void initState() {
    super.initState();
    _enterController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 680),
    );

    final headerCurve = CurvedAnimation(
      parent: _enterController,
      curve: const Interval(0.0, 0.50, curve: AetherMotion.easeEnter),
    );
    _headerFade = Tween<double>(begin: 0.88, end: 1.0).animate(headerCurve);
    _headerSlide = Tween<Offset>(
      begin: const Offset(0, 0.035),
      end: Offset.zero,
    ).animate(headerCurve);

    final gridCurve = CurvedAnimation(
      parent: _enterController,
      curve: const Interval(0.14, 0.78, curve: AetherMotion.easeEnter),
    );
    _gridFade = Tween<double>(begin: 0.88, end: 1.0).animate(gridCurve);
    _gridSlide = Tween<Offset>(
      begin: const Offset(0, 0.03),
      end: Offset.zero,
    ).animate(gridCurve);

    final cardCurve = CurvedAnimation(
      parent: _enterController,
      curve: const Interval(0.28, 1.0, curve: AetherMotion.easeEnter),
    );
    _cardFade = Tween<double>(begin: 0.88, end: 1.0).animate(cardCurve);
    _cardSlide = Tween<Offset>(
      begin: const Offset(0, 0.025),
      end: Offset.zero,
    ).animate(cardCurve);

    _enterController.forward();
    _clockTimer = Timer.periodic(const Duration(seconds: 30), (_) {
      if (mounted) {
        setState(() => _now = DateTime.now());
      }
    });
  }

  @override
  void dispose() {
    _clockTimer?.cancel();
    _enterController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final bool isSystemVpn = widget.isSystemVpnActive;
    final bool isInApp = widget.isShieldRunning;
    final visibleDomains = widget.frequentDomains.take(6).toList();

    return Container(
      color: AetherColors.obsidianBg,
      child: Stack(
        children: [
          Positioned.fill(
            child: AetherAtmosphereBackdrop(
              isSystemVpnActive: isSystemVpn,
            ),
          ),
          LayoutBuilder(
            builder: (context, constraints) {
              final double maxContentWidth =
                  constraints.maxWidth > 540 ? 540 : constraints.maxWidth;
              final int gridCols = constraints.maxWidth >= 520 ? 4 : 4;

              return SingleChildScrollView(
                physics: const BouncingScrollPhysics(),
                padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 18),
                child: Center(
                  child: SizedBox(
                    width: maxContentWidth,
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        // 1. Top Utility Bar + Welcome Identity Hero
                        SlideTransition(
                          position: _headerSlide,
                          child: FadeTransition(
                            opacity: _headerFade,
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Row(
                                  mainAxisAlignment:
                                      MainAxisAlignment.spaceBetween,
                                  children: [
                                    Text(
                                      _formattedDateTime(),
                                      style: const TextStyle(
                                        fontFamily: 'monospace',
                                        fontSize: 11.5,
                                        fontWeight: FontWeight.w500,
                                        letterSpacing: 0.2,
                                        color: AetherColors.mutedSlateText,
                                      ),
                                    ),
                                    AetherPressable(
                                      onTap: widget.onOpenSettings,
                                      child: Container(
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 11,
                                          vertical: 6,
                                        ),
                                        decoration: BoxDecoration(
                                          color: isSystemVpn
                                              ? AetherColors.sageProtectedSoft
                                              : AetherColors.graphiteSurface
                                                  .withOpacity(0.92),
                                          borderRadius: BorderRadius.circular(
                                              AetherRadius.xl),
                                          border: Border.all(
                                            color: isSystemVpn
                                                ? AetherColors.sageProtected
                                                    .withOpacity(0.55)
                                                : AetherColors.glassBorder,
                                          ),
                                        ),
                                        child: Row(
                                          mainAxisSize: MainAxisSize.min,
                                          children: [
                                            Container(
                                              width: 6,
                                              height: 6,
                                              decoration: BoxDecoration(
                                                color: isSystemVpn
                                                    ? AetherColors.sageProtected
                                                    : (isInApp
                                                        ? AetherColors
                                                            .alabasterText
                                                        : AetherColors
                                                            .ochreWarning),
                                                shape: BoxShape.circle,
                                              ),
                                            ),
                                            const SizedBox(width: 7),
                                            Text(
                                              isSystemVpn
                                                  ? tr('Device-wide', 'Tüm cihaz')
                                                  : (isInApp
                                                      ? tr('Shield active', 'Kalkan aktif')
                                                      : tr('Shield off', 'Kalkan kapalı')),
                                              style: TextStyle(
                                                fontSize: 12,
                                                fontWeight: FontWeight.w600,
                                                color: isSystemVpn
                                                    ? AetherColors.sageProtected
                                                    : AetherColors
                                                        .alabasterText,
                                              ),
                                            ),
                                          ],
                                        ),
                                      ),
                                    ),
                                  ],
                                ),

                                const SizedBox(height: 20),

                                Row(
                                  crossAxisAlignment: CrossAxisAlignment.center,
                                  children: [
                                    AetherMonogramMark(
                                      size: 46,
                                      isSystemVpnActive: isSystemVpn,
                                    ),
                                    const SizedBox(width: 14),
                                    Expanded(
                                      child: Column(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.start,
                                        children: [
                                          Text(
                                            _greetingLabel().toUpperCase(),
                                            style: const TextStyle(
                                              fontFamily: 'monospace',
                                              fontSize: 10.5,
                                              fontWeight: FontWeight.w600,
                                              letterSpacing: 1.1,
                                              color: AetherColors.mutedSlateText,
                                            ),
                                          ),
                                          const SizedBox(height: 3),
                                          Text(
                                            tr('Welcome to Aether', "Aether'e Hoş Geldiniz"),
                                            style: const TextStyle(
                                              fontSize: 22,
                                              fontWeight: FontWeight.w700,
                                              letterSpacing: -0.7,
                                              height: 1.1,
                                              color: AetherColors.alabasterText,
                                            ),
                                          ),
                                          const SizedBox(height: 4),
                                          AnimatedSwitcher(
                                            duration: const Duration(
                                                milliseconds: 220),
                                            child: Text(
                                              isSystemVpn
                                                  ? tr('All device traffic is protected by the local tunnel.',
                                                      'Tüm cihaz trafiği şifreli tünelden geçiyor.')
                                                  : tr('Lightweight, private & uncensored browsing ready.',
                                                      'Hafif, izsiz ve sansürsüz gezinti hazır.'),
                                              key: ValueKey<String>('${isSystemVpn}_${AetherI18n.lang}'),
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: const TextStyle(
                                                fontSize: 12.5,
                                                color:
                                                    AetherColors.mutedSlateText,
                                              ),
                                            ),
                                          ),
                                        ],
                                      ),
                                    ),
                                  ],
                                ),
                              ],
                            ),
                          ),
                        ),

                        const SizedBox(height: 24),

                        // 2. Popüler Siteler (4x2 Kutu Grid: Temu, Discord, YouTube, X...)
                        SlideTransition(
                          position: _gridSlide,
                          child: FadeTransition(
                            opacity: _gridFade,
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Row(
                                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                                  children: [
                                    Text(
                                      tr('Popular sites', 'Popüler siteler'),
                                      style: const TextStyle(
                                        fontSize: 13,
                                        fontWeight: FontWeight.w500,
                                        color: AetherColors.mutedSlateText,
                                      ),
                                    ),
                                    AetherPressable(
                                      enableHaptics: true,
                                      onTap: widget.onManageBookmarks,
                                      child: Container(
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 10,
                                          vertical: 5,
                                        ),
                                        decoration: BoxDecoration(
                                          color: AetherColors.graphiteSurface,
                                          borderRadius: BorderRadius.circular(AetherRadius.xl),
                                          border: Border.all(
                                            color: AetherColors.glassBorder,
                                          ),
                                        ),
                                        child: Row(
                                          mainAxisSize: MainAxisSize.min,
                                          children: [
                                            const Icon(
                                              Icons.tune_rounded,
                                              size: 13,
                                              color: AetherColors.mutedSlateText,
                                            ),
                                            const SizedBox(width: 5),
                                            Text(
                                              tr('Edit', 'Düzenle'),
                                              style: const TextStyle(
                                                fontSize: 11.5,
                                                fontWeight: FontWeight.w600,
                                                color: AetherColors.alabasterText,
                                              ),
                                            ),
                                          ],
                                        ),
                                      ),
                                    ),
                                  ],
                                ),
                                const SizedBox(height: 11),
                                GridView.builder(
                                  shrinkWrap: true,
                                  physics:
                                      const NeverScrollableScrollPhysics(),
                                  gridDelegate:
                                      SliverGridDelegateWithFixedCrossAxisCount(
                                    crossAxisCount: gridCols,
                                    crossAxisSpacing: 11,
                                    mainAxisSpacing: 11,
                                    childAspectRatio: 0.94,
                                  ),
                                  itemCount: widget.bookmarks.length + 1,
                                  itemBuilder: (context, idx) {
                                    if (idx == widget.bookmarks.length) {
                                      return AetherPressable(
                                        enableHaptics: true,
                                        onTap: widget.onAddBookmark,
                                        child: Container(
                                          decoration: BoxDecoration(
                                            color: AetherColors.graphiteSurface
                                                .withOpacity(0.55),
                                            borderRadius: BorderRadius.circular(
                                                AetherRadius.md),
                                            border: Border.all(
                                              color: AetherColors.glassBorder,
                                            ),
                                          ),
                                          padding: const EdgeInsets.symmetric(
                                            horizontal: 6,
                                            vertical: 10,
                                          ),
                                          child: Column(
                                            mainAxisAlignment:
                                                MainAxisAlignment.center,
                                            children: [
                                              Container(
                                                width: 28,
                                                height: 28,
                                                decoration: BoxDecoration(
                                                  color: AetherColors.elevatedCard,
                                                  borderRadius:
                                                      BorderRadius.circular(8),
                                                  border: Border.all(
                                                    color: AetherColors
                                                        .hairlineStrong,
                                                  ),
                                                ),
                                                child: const Icon(
                                                  Icons.add_rounded,
                                                  size: 18,
                                                  color: AetherColors
                                                      .alabasterText,
                                                ),
                                              ),
                                              const SizedBox(height: 8),
                                              Text(
                                                tr('Add site', 'Site ekle'),
                                                maxLines: 1,
                                                overflow: TextOverflow.ellipsis,
                                                style: const TextStyle(
                                                  fontSize: 12,
                                                  fontWeight: FontWeight.w500,
                                                  color: AetherColors
                                                      .mutedSlateText,
                                                ),
                                              ),
                                            ],
                                          ),
                                        ),
                                      );
                                    }
                                    final item = widget.bookmarks[idx];
                                    final url = (item['url'] as String?) ?? '';
                                    final title = (item['title'] as String?) ?? url;
                                    final brandId = _brandIdForUrl(url);
                                    return AetherPressable(
                                      enableHaptics: true,
                                      onTap: () => widget.onOpenUrl(url),
                                      child: Container(
                                        decoration: BoxDecoration(
                                          color: AetherColors.graphiteSurface
                                              .withOpacity(0.94),
                                          borderRadius: BorderRadius.circular(
                                              AetherRadius.md),
                                          border: Border.all(
                                            color: AetherColors.glassBorder,
                                          ),
                                        ),
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 6,
                                          vertical: 10,
                                        ),
                                        child: Column(
                                          mainAxisAlignment:
                                              MainAxisAlignment.center,
                                          children: [
                                            if (brandId != null)
                                              AetherBrandLogo(
                                                brandId: brandId,
                                                size: 27,
                                              )
                                            else
                                              Container(
                                                width: 28,
                                                height: 28,
                                                alignment: Alignment.center,
                                                decoration: BoxDecoration(
                                                  color:
                                                      AetherColors.elevatedCard,
                                                  borderRadius:
                                                      BorderRadius.circular(8),
                                                  border: Border.all(
                                                    color: AetherColors
                                                        .glassBorder,
                                                  ),
                                                ),
                                                child: Text(
                                                  _monogramLetter(title, url),
                                                  style: const TextStyle(
                                                    fontSize: 13.5,
                                                    fontWeight: FontWeight.w700,
                                                    color: AetherColors
                                                        .alabasterText,
                                                  ),
                                                ),
                                              ),
                                            const SizedBox(height: 8),
                                            Text(
                                              title,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: const TextStyle(
                                                fontSize: 12,
                                                fontWeight: FontWeight.w500,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ),
                                          ],
                                        ),
                                      ),
                                    );
                                  },
                                ),

                                const SizedBox(height: 22),

                                // 3. Sık Gidilen Alan Adları (Locally Persisted)
                                Row(
                                  mainAxisAlignment:
                                      MainAxisAlignment.spaceBetween,
                                  children: [
                                    Text(
                                      tr('Frequent domains', 'Sık gidilen alan adları'),
                                      style: const TextStyle(
                                        fontSize: 13,
                                        fontWeight: FontWeight.w500,
                                        color: AetherColors.mutedSlateText,
                                      ),
                                    ),
                                    if (visibleDomains.isNotEmpty)
                                      Text(
                                        tr('${visibleDomains.length} domains', '${visibleDomains.length} alan adı'),
                                        style: const TextStyle(
                                          fontFamily: 'monospace',
                                          fontSize: 11,
                                          color: AetherColors.subtleText,
                                        ),
                                      ),
                                  ],
                                ),
                                const SizedBox(height: 10),
                                if (visibleDomains.isEmpty)
                                  Container(
                                    width: double.infinity,
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 14,
                                      vertical: 14,
                                    ),
                                    decoration: BoxDecoration(
                                      color: AetherColors.graphiteSurface
                                          .withOpacity(0.72),
                                      borderRadius: BorderRadius.circular(
                                          AetherRadius.md),
                                      border: Border.all(
                                        color: AetherColors.glassBorder,
                                      ),
                                    ),
                                    child: Row(
                                      children: [
                                        const Icon(
                                          Icons.history_toggle_off_rounded,
                                          size: 18,
                                          color: AetherColors.subtleText,
                                        ),
                                        const SizedBox(width: 10),
                                        Expanded(
                                          child: Text(
                                            tr(
                                              'Your frequently visited sites appear here automatically as you browse.',
                                              'Gezindikçe sık ziyaret ettiğin siteler burada otomatik listelenir.',
                                            ),
                                            style: const TextStyle(
                                              fontSize: 12.5,
                                              color:
                                                  AetherColors.mutedSlateText,
                                            ),
                                          ),
                                        ),
                                      ],
                                    ),
                                  )
                                else
                                  Container(
                                    decoration: BoxDecoration(
                                      color: AetherColors.graphiteSurface
                                          .withOpacity(0.92),
                                      borderRadius: BorderRadius.circular(
                                          AetherRadius.lg),
                                      border: Border.all(
                                        color: AetherColors.glassBorder,
                                      ),
                                    ),
                                    child: Column(
                                      children: List.generate(
                                        visibleDomains.length,
                                        (idx) {
                                          final d = visibleDomains[idx];
                                          final isLast =
                                              idx == visibleDomains.length - 1;
                                          final initial = d.host.isNotEmpty
                                              ? d.host[0].toUpperCase()
                                              : 'W';
                                          return Column(
                                            children: [
                                              InkWell(
                                                borderRadius:
                                                    BorderRadius.vertical(
                                                  top: idx == 0
                                                      ? const Radius.circular(
                                                          AetherRadius.lg)
                                                      : Radius.zero,
                                                  bottom: isLast
                                                      ? const Radius.circular(
                                                          AetherRadius.lg)
                                                      : Radius.zero,
                                                ),
                                                onTap: () =>
                                                    widget.onOpenUrl(d.url),
                                                child: Padding(
                                                  padding: const EdgeInsets
                                                      .symmetric(
                                                    horizontal: 13,
                                                    vertical: 11,
                                                  ),
                                                  child: Row(
                                                    children: [
                                                      Container(
                                                        width: 30,
                                                        height: 30,
                                                        alignment:
                                                            Alignment.center,
                                                        decoration:
                                                            BoxDecoration(
                                                          color: AetherColors
                                                              .elevatedCard,
                                                          borderRadius:
                                                              BorderRadius
                                                                  .circular(8),
                                                          border: Border.all(
                                                            color: AetherColors
                                                                .glassBorder,
                                                          ),
                                                        ),
                                                        child: Text(
                                                          initial,
                                                          style:
                                                              const TextStyle(
                                                            fontSize: 13,
                                                            fontWeight:
                                                                FontWeight.w700,
                                                            color: AetherColors
                                                                .alabasterText,
                                                          ),
                                                        ),
                                                      ),
                                                      const SizedBox(width: 11),
                                                      Expanded(
                                                        child: Column(
                                                          crossAxisAlignment:
                                                              CrossAxisAlignment
                                                                  .start,
                                                          children: [
                                                            Text(
                                                              d.host,
                                                              maxLines: 1,
                                                              overflow:
                                                                  TextOverflow
                                                                      .ellipsis,
                                                              style:
                                                                  const TextStyle(
                                                                fontSize: 13,
                                                                fontWeight:
                                                                    FontWeight
                                                                        .w600,
                                                                color: AetherColors
                                                                    .alabasterText,
                                                              ),
                                                            ),
                                                            if (d.title
                                                                    .isNotEmpty &&
                                                                d.title !=
                                                                    d.host)
                                                              Text(
                                                                d.title,
                                                                maxLines: 1,
                                                                overflow:
                                                                    TextOverflow
                                                                        .ellipsis,
                                                                style:
                                                                    const TextStyle(
                                                                  fontSize:
                                                                      11.5,
                                                                  color: AetherColors
                                                                      .mutedSlateText,
                                                                ),
                                                              ),
                                                          ],
                                                        ),
                                                      ),
                                                      const SizedBox(width: 8),
                                                      Container(
                                                        padding:
                                                            const EdgeInsets
                                                                .symmetric(
                                                          horizontal: 7,
                                                          vertical: 3,
                                                        ),
                                                        decoration:
                                                            BoxDecoration(
                                                          color: AetherColors
                                                              .elevatedCard,
                                                          borderRadius:
                                                              BorderRadius
                                                                  .circular(6),
                                                        ),
                                                        child: Text(
                                                          '${d.visitCount}×',
                                                          style:
                                                              const TextStyle(
                                                            fontFamily:
                                                                'monospace',
                                                            fontSize: 10.5,
                                                            color: AetherColors
                                                                .mutedSlateText,
                                                          ),
                                                        ),
                                                      ),
                                                      const SizedBox(width: 4),
                                                      AetherPressable(
                                                        onTap: () => widget
                                                            .onRemoveFrequentDomain(
                                                          d.host,
                                                        ),
                                                        child: const Padding(
                                                          padding:
                                                              EdgeInsets.all(4),
                                                          child: Icon(
                                                            Icons.close_rounded,
                                                            size: 15,
                                                            color: AetherColors
                                                                .subtleText,
                                                          ),
                                                        ),
                                                      ),
                                                    ],
                                                  ),
                                                ),
                                              ),
                                              if (!isLast)
                                                const Divider(
                                                  height: 1,
                                                  color:
                                                      AetherColors.glassBorder,
                                                ),
                                            ],
                                          );
                                        },
                                      ),
                                    ),
                                  ),
                              ],
                            ),
                          ),
                        ),

                        const SizedBox(height: 22),

                        // 4. Centerpiece System VPN + Live 2-Lane Signal Card
                        SlideTransition(
                          position: _cardSlide,
                          child: FadeTransition(
                            opacity: _cardFade,
                            child: Container(
                              decoration: BoxDecoration(
                                color: AetherColors.graphiteSurface
                                    .withOpacity(0.92),
                                borderRadius:
                                    BorderRadius.circular(AetherRadius.lg),
                                border: Border.all(
                                  color: isSystemVpn
                                      ? AetherColors.sageProtected
                                          .withOpacity(0.45)
                                      : AetherColors.glassBorder,
                                ),
                              ),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Padding(
                                    padding: const EdgeInsets.fromLTRB(
                                        16, 15, 16, 12),
                                    child: Row(
                                      children: [
                                        Expanded(
                                          child: Column(
                                            crossAxisAlignment:
                                                CrossAxisAlignment.start,
                                            children: [
                                              Text(
                                                isSystemVpn
                                                    ? tr('Device-wide tunnel', 'Sistem geneli VPN')
                                                    : tr('Browser shield', 'Tarayıcı kalkanı'),
                                                style: const TextStyle(
                                                  fontSize: 15.5,
                                                  fontWeight: FontWeight.w600,
                                                  letterSpacing: -0.2,
                                                  color: AetherColors
                                                      .alabasterText,
                                                ),
                                              ),
                                              const SizedBox(height: 3),
                                              Text(
                                                isSystemVpn
                                                    ? tr('Active across Chrome, Discord & all apps',
                                                        'Chrome, Discord ve tüm uygulamalar')
                                                    : tr('Active automatically inside Aether only',
                                                        'Yalnızca Aether içinde otomatik aktif'),
                                                style: const TextStyle(
                                                  fontSize: 12.5,
                                                  color: AetherColors
                                                      .mutedSlateText,
                                                ),
                                              ),
                                            ],
                                          ),
                                        ),
                                        const SizedBox(width: 12),
                                        AetherSwitch(
                                          value: isSystemVpn,
                                          onChanged: widget.onToggleSystemVpn,
                                        ),
                                      ],
                                    ),
                                  ),

                                  Padding(
                                    padding: const EdgeInsets.symmetric(
                                        horizontal: 16),
                                    child: AetherTunnelSignalDiagram(
                                      isInAppActive: isInApp,
                                      isSystemVpnActive: isSystemVpn,
                                    ),
                                  ),

                                  const SizedBox(height: 12),
                                  Container(
                                    height: 1,
                                    color: AetherColors.glassBorder,
                                  ),

                                  Padding(
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 16,
                                      vertical: 11,
                                    ),
                                    child: Row(
                                      mainAxisAlignment:
                                          MainAxisAlignment.spaceBetween,
                                      children: [
                                        Flexible(
                                          child: Text(
                                            tr(
                                              '${widget.fragmentedCount} pkts · ${widget.blockedCount} blocked · ${widget.usedHeapMb} MB',
                                              '${widget.fragmentedCount} paket · ${widget.blockedCount} engel · ${widget.usedHeapMb} MB',
                                            ),
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: const TextStyle(
                                              fontFamily: 'monospace',
                                              fontSize: 11.5,
                                              color:
                                                  AetherColors.mutedSlateText,
                                            ),
                                          ),
                                        ),
                                        const SizedBox(width: 10),
                                        AetherPressable(
                                          onTap: widget.onOpenSettings,
                                          child: Row(
                                            mainAxisSize: MainAxisSize.min,
                                            children: [
                                              Text(
                                                tr('Settings', 'Ayarlar'),
                                                style: const TextStyle(
                                                  fontSize: 12.5,
                                                  fontWeight: FontWeight.w600,
                                                  color: AetherColors
                                                      .alabasterText,
                                                ),
                                              ),
                                              const SizedBox(width: 4),
                                              const Icon(
                                                Icons.arrow_forward_rounded,
                                                size: 14,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ],
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        ),

                        const SizedBox(height: 24),
                      ],
                    ),
                  ),
                ),
              );
            },
          ),
        ],
      ),
    );
  }
}
