import 'dart:async';
import 'package:flutter/material.dart';
import 'aether_i18n.dart';
import 'aether_theme.dart';
import 'aether_widgets.dart';

class AetherSettingsScreen extends StatefulWidget {
  final bool isRunning;
  final int listenPort;
  final int fragmentedCount;
  final int blockedCount;
  final int autoHealCount;
  final int cacheHitCount;
  final String lastDnsDebug;
  final int usedHeapMb;
  final String strategyId;
  final String dohProviderId;
  final bool isSystemVpnActive;
  final bool strictShield;
  final bool blockApk;
  final String searchEngine;
  final bool clearTabsOnExit;
  final int autoCloseInactiveDays;
  final bool clearHistoryOnExit;
  final bool downloadToVaultByDefault;
  final String language;
  final List<Map<String, dynamic>> auditEvents;

  final Future<void> Function(bool val) onToggleSystemVpn;
  final Future<void> Function(String id, String label) onSelectStrategy;
  final Future<void> Function(String id, String label) onSelectDoh;
  final Future<void> Function(String engine) onSelectSearchEngine;
  final Future<void> Function(String lang) onSelectLanguage;
  final Future<void> Function({
    bool? clearTabsOnExit,
    int? autoCloseInactiveDays,
    bool? clearHistoryOnExit,
    bool? downloadToVaultByDefault,
  }) onUpdateRetentionSettings;
  final Future<void> Function(bool strict, bool blockApk) onUpdateSecurityFlags;
  final Future<void> Function() onClearBrowserData;
  final Future<void> Function() onTrimRam;

  const AetherSettingsScreen({
    super.key,
    required this.isRunning,
    required this.listenPort,
    required this.fragmentedCount,
    required this.blockedCount,
    required this.autoHealCount,
    required this.cacheHitCount,
    required this.lastDnsDebug,
    required this.usedHeapMb,
    required this.strategyId,
    required this.dohProviderId,
    required this.isSystemVpnActive,
    required this.strictShield,
    required this.blockApk,
    required this.searchEngine,
    required this.clearTabsOnExit,
    required this.autoCloseInactiveDays,
    required this.clearHistoryOnExit,
    required this.downloadToVaultByDefault,
    required this.language,
    required this.auditEvents,
    required this.onToggleSystemVpn,
    required this.onSelectStrategy,
    required this.onSelectDoh,
    required this.onSelectSearchEngine,
    required this.onSelectLanguage,
    required this.onUpdateRetentionSettings,
    required this.onUpdateSecurityFlags,
    required this.onClearBrowserData,
    required this.onTrimRam,
  });

  @override
  State<AetherSettingsScreen> createState() => _AetherSettingsScreenState();
}

class _AetherSettingsScreenState extends State<AetherSettingsScreen> {
  late String _strategyId;
  late String _dohProviderId;
  late bool _isSystemVpn;
  late bool _strictShield;
  late bool _blockApk;
  late String _searchEngine;
  late bool _clearTabsOnExit;
  late int _autoCloseInactiveDays;
  late bool _clearHistoryOnExit;
  late bool _downloadToVaultByDefault;
  late String _language;

  AetherToastMessage? _localToast;
  Timer? _toastTimer;

  @override
  void initState() {
    super.initState();
    _strategyId = widget.strategyId;
    _dohProviderId = widget.dohProviderId;
    _isSystemVpn = widget.isSystemVpnActive;
    _strictShield = widget.strictShield;
    _blockApk = widget.blockApk;
    _searchEngine = widget.searchEngine;
    _clearTabsOnExit = widget.clearTabsOnExit;
    _autoCloseInactiveDays = widget.autoCloseInactiveDays;
    _clearHistoryOnExit = widget.clearHistoryOnExit;
    _downloadToVaultByDefault = widget.downloadToVaultByDefault;
    _language = widget.language;
  }

  @override
  void dispose() {
    _toastTimer?.cancel();
    super.dispose();
  }

  void _notify(
    String title,
    String subtitle, {
    ToastTone tone = ToastTone.shieldSuccess,
  }) {
    _toastTimer?.cancel();
    if (!mounted) return;
    setState(() {
      _localToast = AetherToastMessage(
        title: title,
        subtitle: subtitle,
        tone: tone,
      );
    });
    _toastTimer = Timer(const Duration(seconds: 3), () {
      if (mounted) setState(() => _localToast = null);
    });
  }

  @override
  Widget build(BuildContext context) {
    final strategies = [
      (
        'adaptive_sni',
        tr('SNI & TLS Record Split', 'SNI ve TLS Record Parçalama'),
        tr(
          'Splits the domain across two TLS records and separate TCP packets (Recommended).',
          'Alan adını 2 ayrı TLS kaydına ve ayrık TCP paketlerine böler (Önerilen).',
        ),
      ),
      (
        'aggressive_micro',
        tr('Pure TCP Micro-Chunk Split', 'Saf TCP Mikro Parçalama'),
        tr(
          'Slices packets around the SNI host into 4 micro TCP segments for strict ISP walls.',
          'Katı ISS duvarları için paketi SNI etrafında 4 mikro segmente böler.',
        ),
      ),
      (
        'passive_doh',
        tr('Encrypted DNS Only (DoH)', 'Yalnızca Şifreli DNS (DoH)'),
        tr(
          'Disables packet splitting; bypasses DNS blocking strictly via DoH.',
          'Paket bölme uygulamaz; yalnızca DNS engellemesini DoH üzerinden aşar.',
        ),
      ),
    ];

    final dohProviders = [
      ('cloudflare', 'Cloudflare 1.1.1.1'),
      ('quad9', 'Quad9 9.9.9.9'),
      ('google', 'Google 8.8.8.8'),
    ];

    final searchEngines = [
      ('google', 'Google'),
      ('duckduckgo', 'DuckDuckGo'),
      ('brave', 'Brave Search'),
      ('yandex', 'Yandex'),
      ('bing', 'Bing'),
    ];

    final dayOptions = [
      (0, tr('Never', 'Asla')),
      (1, tr('1 day', '1 gün')),
      (3, tr('3 days', '3 gün')),
      (7, tr('7 days', '7 gün')),
      (30, tr('30 days', '30 gün')),
    ];

    final languages = [
      ('en', 'English', 'Default'),
      ('tr', 'Türkçe', 'Turkish'),
    ];

    return Scaffold(
      backgroundColor: AetherColors.obsidianBg,
      body: SafeArea(
        child: Stack(
          children: [
            Column(
              children: [
                // Top App Header
                Container(
                  padding: const EdgeInsets.fromLTRB(12, 10, 16, 10),
                  decoration: const BoxDecoration(
                    color: AetherColors.consoleBg,
                    border: Border(
                      bottom: BorderSide(color: AetherColors.glassBorder),
                    ),
                  ),
                  child: Row(
                    children: [
                      AetherPressable(
                        enableHaptics: true,
                        onTap: () => Navigator.of(context).pop(),
                        child: Container(
                          width: 38,
                          height: 38,
                          decoration: BoxDecoration(
                            color: AetherColors.graphiteSurface,
                            shape: BoxShape.circle,
                            border: Border.all(color: AetherColors.glassBorder),
                          ),
                          child: const Icon(
                            Icons.arrow_back_ios_new_rounded,
                            size: 16,
                            color: AetherColors.alabasterText,
                          ),
                        ),
                      ),
                      const SizedBox(width: 12),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              tr('Settings', 'Ayarlar'),
                              style: const TextStyle(
                                fontSize: 18,
                                fontWeight: FontWeight.w700,
                                letterSpacing: -0.4,
                                color: AetherColors.alabasterText,
                              ),
                            ),
                            Text(
                              tr(
                                'Language, session, privacy & local DPI tunnel',
                                'Dil, oturum, gizlilik ve yerel DPI tüneli',
                              ),
                              style: const TextStyle(
                                fontSize: 12,
                                color: AetherColors.mutedSlateText,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),

                Expanded(
                  child: LayoutBuilder(
                    builder: (context, constraints) {
                      final maxW = constraints.maxWidth > 580
                          ? 580.0
                          : constraints.maxWidth;
                      return SingleChildScrollView(
                        physics: const BouncingScrollPhysics(),
                        padding: const EdgeInsets.symmetric(
                          horizontal: 16,
                          vertical: 18,
                        ),
                        child: Center(
                          child: SizedBox(
                            width: maxW,
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                // SECTION 0: LANGUAGE / DİL
                                _buildSectionTitle(tr('LANGUAGE', 'UYGULAMA DİLİ')),
                                const SizedBox(height: 8),
                                _buildCardContainer(
                                  child: Padding(
                                    padding: const EdgeInsets.all(14),
                                    child: Row(
                                      children: languages.map((langOpt) {
                                        final selected = _language == langOpt.$1;
                                        return Expanded(
                                          child: Padding(
                                            padding: EdgeInsets.only(
                                              right: langOpt.$1 == 'en' ? 6 : 0,
                                              left: langOpt.$1 == 'tr' ? 6 : 0,
                                            ),
                                            child: AetherPressable(
                                              enableHaptics: true,
                                              onTap: () async {
                                                setState(() => _language = langOpt.$1);
                                                await widget.onSelectLanguage(langOpt.$1);
                                                _notify(
                                                  tr('Language Updated', 'Dil Güncellendi'),
                                                  langOpt.$2,
                                                );
                                              },
                                              child: AnimatedContainer(
                                                duration: AetherMotion.ui,
                                                padding: const EdgeInsets.symmetric(
                                                  horizontal: 12,
                                                  vertical: 11,
                                                ),
                                                decoration: BoxDecoration(
                                                  color: selected
                                                      ? AetherColors.primaryAction
                                                      : AetherColors.elevatedCard,
                                                  borderRadius: BorderRadius.circular(AetherRadius.md),
                                                  border: Border.all(
                                                    color: selected
                                                        ? AetherColors.primaryAction
                                                        : AetherColors.glassBorder,
                                                  ),
                                                ),
                                                child: Row(
                                                  mainAxisAlignment: MainAxisAlignment.center,
                                                  children: [
                                                    Icon(
                                                      Icons.translate_rounded,
                                                      size: 16,
                                                      color: selected
                                                          ? AetherColors.primaryActionInk
                                                          : AetherColors.mutedSlateText,
                                                    ),
                                                    const SizedBox(width: 7),
                                                    Text(
                                                      langOpt.$2,
                                                      style: TextStyle(
                                                        fontSize: 13.5,
                                                        fontWeight: FontWeight.w600,
                                                        color: selected
                                                            ? AetherColors.primaryActionInk
                                                            : AetherColors.alabasterText,
                                                      ),
                                                    ),
                                                  ],
                                                ),
                                              ),
                                            ),
                                          ),
                                        );
                                      }).toList(),
                                    ),
                                  ),
                                ),

                                const SizedBox(height: 22),

                                // SECTION 1: SEKMELER VE OTURUM YÖNETİMİ
                                _buildSectionTitle(tr('TABS & SESSION', 'SEKMELER VE OTURUM')),
                                const SizedBox(height: 8),
                                _buildCardContainer(
                                  child: Column(
                                    children: [
                                      _buildSwitchRow(
                                        title: tr('Clear open tabs on exit',
                                            'Çıkışta açık sekmeleri temizle'),
                                        subtitle: tr(
                                          'When enabled, open tabs are reset whenever the app is closed and reopened.',
                                          'Açık bırakılırsa uygulama tamamen kapatılıp açıldığında sekmeler sıfırlanır.',
                                        ),
                                        value: _clearTabsOnExit,
                                        onChanged: (val) async {
                                          setState(() => _clearTabsOnExit = val);
                                          await widget.onUpdateRetentionSettings(
                                            clearTabsOnExit: val,
                                          );
                                          _notify(
                                            tr('Tab Policy', 'Sekme Politikası'),
                                            val
                                                ? tr('Tabs will reset on next launch.',
                                                    'Sonraki açılışta sekmeler temizlenecek.')
                                                : tr('Open tabs will be kept locally.',
                                                    'Açık sekmeler yerel olarak korunacak.'),
                                          );
                                        },
                                      ),
                                      const Divider(
                                        height: 1,
                                        color: AetherColors.glassBorder,
                                      ),
                                      _buildSwitchRow(
                                        title: tr('Reset frequent sites on exit',
                                            'Çıkışta sık gidilenleri sıfırla'),
                                        subtitle: tr(
                                          'Clears the home screen frequent domains list at startup.',
                                          'Ana ekrandaki sık ziyaret edilen alan adı geçmişini her açılışta temizler.',
                                        ),
                                        value: _clearHistoryOnExit,
                                        onChanged: (val) async {
                                          setState(
                                              () => _clearHistoryOnExit = val);
                                          await widget.onUpdateRetentionSettings(
                                            clearHistoryOnExit: val,
                                          );
                                          _notify(
                                            tr('History Policy', 'Geçmiş Politikası'),
                                            val
                                                ? tr('Domain history will clear on launch.',
                                                    'Açılışta alan adı geçmişi sıfırlanacak.')
                                                : tr('Frequent domains will be saved locally.',
                                                    'Sık gidilen alan adları kaydedilecek.'),
                                          );
                                        },
                                      ),
                                      const Divider(
                                        height: 1,
                                        color: AetherColors.glassBorder,
                                      ),
                                      Padding(
                                        padding: const EdgeInsets.all(14),
                                        child: Column(
                                          crossAxisAlignment:
                                              CrossAxisAlignment.start,
                                          children: [
                                            Text(
                                              tr('Auto-close inactive tabs',
                                                  'Kullanılmayan sekmeleri otomatik kapat'),
                                              style: const TextStyle(
                                                fontSize: 14,
                                                fontWeight: FontWeight.w600,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ),
                                            const SizedBox(height: 3),
                                            Text(
                                              tr(
                                                'Automatically closes tabs untouched longer than the chosen period.',
                                                'Belirlenen süreden uzun süre açılmayan sekmeler otomatik temizlenir.',
                                              ),
                                              style: const TextStyle(
                                                fontSize: 12,
                                                color:
                                                    AetherColors.mutedSlateText,
                                              ),
                                            ),
                                            const SizedBox(height: 10),
                                            Wrap(
                                              spacing: 8,
                                              runSpacing: 8,
                                              children: dayOptions.map((opt) {
                                                final selected =
                                                    _autoCloseInactiveDays ==
                                                        opt.$1;
                                                return AetherPressable(
                                                  enableHaptics: true,
                                                  onTap: () async {
                                                    setState(() =>
                                                        _autoCloseInactiveDays =
                                                            opt.$1);
                                                    await widget
                                                        .onUpdateRetentionSettings(
                                                      autoCloseInactiveDays:
                                                          opt.$1,
                                                    );
                                                    _notify(
                                                      tr('Tab Retention', 'Sekme Süresi'),
                                                      opt.$1 == 0
                                                          ? tr('Inactive tabs are kept indefinitely.',
                                                              'Kullanılmayan sekmeler süresiz korunur.')
                                                          : tr('Tabs inactive for ${opt.$2} will close.',
                                                              '${opt.$2} kullanılmayan sekmeler kapatılacak.'),
                                                    );
                                                  },
                                                  child: AnimatedContainer(
                                                    duration: AetherMotion.ui,
                                                    padding: const EdgeInsets
                                                        .symmetric(
                                                      horizontal: 12,
                                                      vertical: 7,
                                                    ),
                                                    decoration: BoxDecoration(
                                                      color: selected
                                                          ? AetherColors
                                                              .primaryAction
                                                          : AetherColors
                                                              .elevatedCard,
                                                      borderRadius:
                                                          BorderRadius.circular(
                                                              AetherRadius.sm),
                                                      border: Border.all(
                                                        color: selected
                                                            ? AetherColors
                                                                .primaryAction
                                                            : AetherColors
                                                                .glassBorder,
                                                      ),
                                                    ),
                                                    child: Text(
                                                      opt.$2,
                                                      style: TextStyle(
                                                        fontSize: 12.5,
                                                        fontWeight:
                                                            FontWeight.w600,
                                                        color: selected
                                                            ? AetherColors
                                                                .primaryActionInk
                                                            : AetherColors
                                                                .alabasterText,
                                                      ),
                                                    ),
                                                  ),
                                                );
                                              }).toList(),
                                            ),
                                          ],
                                        ),
                                      ),
                                    ],
                                  ),
                                ),

                                const SizedBox(height: 22),

                                // SECTION 2: SİSTEM GENELİ TÜNEL & DPI MOTORU
                                _buildSectionTitle(
                                    tr('NETWORK & DPI TUNNEL', 'AĞ VE DPI TÜNELİ')),
                                const SizedBox(height: 8),
                                _buildCardContainer(
                                  child: Column(
                                    crossAxisAlignment:
                                        CrossAxisAlignment.start,
                                    children: [
                                      _buildSwitchRow(
                                        title: _isSystemVpn
                                            ? tr('Device-wide tunnel on',
                                                'Sistem geneli VPN açık')
                                            : tr('Device-wide tunnel off',
                                                'Sistem geneli VPN kapalı'),
                                        subtitle: tr(
                                          'Routes Chrome, Discord and other apps through the local on-device DPI + DoH tunnel (no remote VPN servers).',
                                          'Açıldığında Chrome, Discord ve diğer uygulamalar da yerel DPI + DoH tünelinden geçer.',
                                        ),
                                        value: _isSystemVpn,
                                        onChanged: (val) async {
                                          setState(() => _isSystemVpn = val);
                                          await widget.onToggleSystemVpn(val);
                                        },
                                      ),
                                      const Divider(
                                        height: 1,
                                        color: AetherColors.glassBorder,
                                      ),
                                      Padding(
                                        padding: const EdgeInsets.all(14),
                                        child: Column(
                                          crossAxisAlignment:
                                              CrossAxisAlignment.start,
                                          children: [
                                            Text(
                                              tr('DPI splitting strategy',
                                                  'DPI parçalama stratejisi'),
                                              style: const TextStyle(
                                                fontSize: 13.5,
                                                fontWeight: FontWeight.w600,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ),
                                            const SizedBox(height: 10),
                                            ...strategies.map((s) {
                                              final active =
                                                  _strategyId == s.$1;
                                              return Padding(
                                                padding: const EdgeInsets.only(
                                                    bottom: 8),
                                                child: AetherPressable(
                                                  enableHaptics: true,
                                                  onTap: () async {
                                                    setState(() =>
                                                        _strategyId = s.$1);
                                                    await widget
                                                        .onSelectStrategy(
                                                            s.$1, s.$2);
                                                    _notify(
                                                      tr('Strategy Updated',
                                                          'Strateji Güncellendi'),
                                                      s.$2,
                                                    );
                                                  },
                                                  child: AnimatedContainer(
                                                    duration: AetherMotion.ui,
                                                    width: double.infinity,
                                                    padding:
                                                        const EdgeInsets.all(
                                                            12),
                                                    decoration: BoxDecoration(
                                                      color: active
                                                          ? AetherColors
                                                              .elevatedCard
                                                          : AetherColors
                                                              .obsidianBg,
                                                      borderRadius:
                                                          BorderRadius.circular(
                                                              AetherRadius.md),
                                                      border: Border.all(
                                                        color: active
                                                            ? AetherColors
                                                                .alabasterText
                                                            : AetherColors
                                                                .glassBorder,
                                                      ),
                                                    ),
                                                    child: Row(
                                                      children: [
                                                        Expanded(
                                                          child: Column(
                                                            crossAxisAlignment:
                                                                CrossAxisAlignment
                                                                    .start,
                                                            children: [
                                                              Text(
                                                                s.$2,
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
                                                              const SizedBox(
                                                                  height: 3),
                                                              Text(
                                                                s.$3,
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
                                                        const SizedBox(
                                                            width: 10),
                                                        Icon(
                                                          active
                                                              ? Icons
                                                                  .radio_button_checked_rounded
                                                              : Icons
                                                                  .radio_button_off_rounded,
                                                          size: 18,
                                                          color: active
                                                              ? AetherColors
                                                                  .alabasterText
                                                              : AetherColors
                                                                  .subtleText,
                                                        ),
                                                      ],
                                                    ),
                                                  ),
                                                ),
                                              );
                                            }),
                                            const SizedBox(height: 6),
                                            Text(
                                              tr('Encrypted DNS (DoH) provider',
                                                  'Şifreli DNS (DoH) sağlayıcısı'),
                                              style: const TextStyle(
                                                fontSize: 13.5,
                                                fontWeight: FontWeight.w600,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ),
                                            const SizedBox(height: 8),
                                            Wrap(
                                              spacing: 8,
                                              runSpacing: 8,
                                              children: dohProviders.map((d) {
                                                final selected =
                                                    _dohProviderId == d.$1;
                                                return AetherPressable(
                                                  enableHaptics: true,
                                                  onTap: () async {
                                                    setState(() =>
                                                        _dohProviderId = d.$1);
                                                    await widget.onSelectDoh(
                                                        d.$1, d.$2);
                                                    _notify(
                                                      tr('DNS Updated',
                                                          'DNS Güncellendi'),
                                                      d.$2,
                                                    );
                                                  },
                                                  child: AnimatedContainer(
                                                    duration: AetherMotion.ui,
                                                    padding: const EdgeInsets
                                                        .symmetric(
                                                      horizontal: 12,
                                                      vertical: 8,
                                                    ),
                                                    decoration: BoxDecoration(
                                                      color: selected
                                                          ? AetherColors
                                                              .primaryAction
                                                          : AetherColors
                                                              .elevatedCard,
                                                      borderRadius:
                                                          BorderRadius.circular(
                                                              AetherRadius.sm),
                                                      border: Border.all(
                                                        color: selected
                                                            ? AetherColors
                                                                .primaryAction
                                                            : AetherColors
                                                                .glassBorder,
                                                      ),
                                                    ),
                                                    child: Text(
                                                      d.$2,
                                                      style: TextStyle(
                                                        fontSize: 12.5,
                                                        fontWeight:
                                                            FontWeight.w600,
                                                        color: selected
                                                            ? AetherColors
                                                                .primaryActionInk
                                                            : AetherColors
                                                                .alabasterText,
                                                      ),
                                                    ),
                                                  ),
                                                );
                                              }).toList(),
                                            ),
                                            const SizedBox(height: 12),
                                            Text(
                                              tr(
                                                'Tunnel: ${widget.isRunning ? "127.0.0.1:${widget.listenPort}" : "Idle"} · ${widget.fragmentedCount} pkts · ${widget.cacheHitCount} DNS cache · ${widget.lastDnsDebug}',
                                                'Tünel: ${widget.isRunning ? "127.0.0.1:${widget.listenPort}" : "Pasif"} · ${widget.fragmentedCount} paket · ${widget.cacheHitCount} DNS önbellek · ${widget.lastDnsDebug}',
                                              ),
                                              style: const TextStyle(
                                                fontFamily: 'monospace',
                                                fontSize: 11,
                                                color:
                                                    AetherColors.mutedSlateText,
                                              ),
                                            ),
                                          ],
                                        ),
                                      ),
                                    ],
                                  ),
                                ),

                                const SizedBox(height: 22),

                                // SECTION 3: TARAYICI İÇİ KORUMA
                                _buildSectionTitle(tr('IN-BROWSER PROTECTION',
                                    'TARAYICI İÇİ KORUMA')),
                                const SizedBox(height: 8),
                                _buildCardContainer(
                                  child: Column(
                                    children: [
                                      _buildSwitchRow(
                                        title: tr('In-browser ad & tracker blocker',
                                            'Tarayıcı içi reklam ve izleyici engeli'),
                                        subtitle: tr(
                                          'Blocks ad networks, trackers, and crypto miners strictly inside Aether.',
                                          'Yalnızca Aether tarayıcı içinde reklam ağlarını, takipçileri ve kripto madencilerini engeller.',
                                        ),
                                        value: _strictShield,
                                        onChanged: (val) async {
                                          setState(() => _strictShield = val);
                                          await widget.onUpdateSecurityFlags(
                                            val,
                                            _blockApk,
                                          );
                                          _notify(
                                            tr('Ad & Tracker Shield',
                                                'Reklam & İzleyici Kalkanı'),
                                            val
                                                ? tr('In-browser blocking enabled.',
                                                    'Tarayıcı içi engelleme açıldı.')
                                                : tr('Blocking disabled.',
                                                    'Engelleme devre dışı bırakıldı.'),
                                          );
                                        },
                                      ),
                                      const Divider(
                                        height: 1,
                                        color: AetherColors.glassBorder,
                                      ),
                                      _buildSwitchRow(
                                        title: tr('.APK & executable lock',
                                            '.APK ve çalıştırılabilir dosya kilidi'),
                                        subtitle: tr(
                                          'Quarantines unauthorized .apk / .dex / .sh downloads automatically.',
                                          'İzinsiz .apk / .dex / .sh indirmelerini karantinaya alır.',
                                        ),
                                        value: _blockApk,
                                        onChanged: (val) async {
                                          setState(() => _blockApk = val);
                                          await widget.onUpdateSecurityFlags(
                                            _strictShield,
                                            val,
                                          );
                                          _notify(
                                            tr('Executable Security Lock',
                                                'Dosya Güvenlik Kilidi'),
                                            val
                                                ? tr('.APK protection lock enabled.',
                                                    '.APK koruma kilidi açıldı.')
                                                : tr('File lock disabled.',
                                                    'Dosya kilidi kapatıldı.'),
                                          );
                                        },
                                      ),
                                      if (widget.auditEvents.isNotEmpty) ...[
                                        const Divider(
                                          height: 1,
                                          color: AetherColors.glassBorder,
                                        ),
                                        Padding(
                                          padding: const EdgeInsets.all(14),
                                          child: Row(
                                            mainAxisAlignment:
                                                MainAxisAlignment.spaceBetween,
                                            children: [
                                              Text(
                                                tr('Blocked this session: ${widget.blockedCount}',
                                                    'Bu oturumda engellenen: ${widget.blockedCount}'),
                                                style: const TextStyle(
                                                  fontFamily: 'monospace',
                                                  fontSize: 11.5,
                                                  color: AetherColors
                                                      .sageProtected,
                                                ),
                                              ),
                                              Text(
                                                tr('${widget.auditEvents.length} events',
                                                    '${widget.auditEvents.length} kayıt'),
                                                style: const TextStyle(
                                                  fontFamily: 'monospace',
                                                  fontSize: 11.5,
                                                  color: AetherColors
                                                      .mutedSlateText,
                                                ),
                                              ),
                                            ],
                                          ),
                                        ),
                                      ],
                                    ],
                                  ),
                                ),

                                const SizedBox(height: 22),

                                // SECTION 4: ARAMA MOTORU
                                _buildSectionTitle(
                                    tr('SEARCH ENGINE', 'ARAMA MOTORU')),
                                const SizedBox(height: 8),
                                _buildCardContainer(
                                  child: Padding(
                                    padding: const EdgeInsets.all(14),
                                    child: Wrap(
                                      spacing: 8,
                                      runSpacing: 8,
                                      children: searchEngines.map((e) {
                                        final selected = _searchEngine == e.$1;
                                        return AetherPressable(
                                          enableHaptics: true,
                                          onTap: () async {
                                            setState(
                                                () => _searchEngine = e.$1);
                                            await widget
                                                .onSelectSearchEngine(e.$1);
                                            _notify(
                                              tr('Search Engine', 'Arama Motoru'),
                                              tr('${e.$2} selected.',
                                                  '${e.$2} seçildi.'),
                                            );
                                          },
                                          child: AnimatedContainer(
                                            duration: AetherMotion.ui,
                                            padding: const EdgeInsets.symmetric(
                                              horizontal: 13,
                                              vertical: 8,
                                            ),
                                            decoration: BoxDecoration(
                                              color: selected
                                                  ? AetherColors.primaryAction
                                                  : AetherColors.elevatedCard,
                                              borderRadius:
                                                  BorderRadius.circular(
                                                      AetherRadius.sm),
                                              border: Border.all(
                                                color: selected
                                                    ? AetherColors.primaryAction
                                                    : AetherColors.glassBorder,
                                              ),
                                            ),
                                            child: Text(
                                              e.$2,
                                              style: TextStyle(
                                                fontSize: 12.5,
                                                fontWeight: FontWeight.w600,
                                                color: selected
                                                    ? AetherColors
                                                        .primaryActionInk
                                                    : AetherColors
                                                        .alabasterText,
                                              ),
                                            ),
                                          ),
                                        );
                                      }).toList(),
                                    ),
                                  ),
                                ),

                                const SizedBox(height: 22),

                                // SECTION 5: DEPOLAMA, KASA VE TEMİZLİK
                                _buildSectionTitle(tr(
                                    'STORAGE, PRIVATE VAULT & MEMORY',
                                    'DEPOLAMA, GİZLİ KASA VE BELLEK')),
                                const SizedBox(height: 8),
                                _buildCardContainer(
                                  child: Column(
                                    children: [
                                      _buildSwitchRow(
                                        title: tr(
                                            'Save downloads to Private Vault by default',
                                            'İndirmeleri varsayılan olarak Gizli Kasa\'ya al'),
                                        subtitle: tr(
                                          'When enabled, new media downloads are encrypted with AES-256 and hidden from the gallery.',
                                          'Etkinleştirildiğinde tüm yeni medya indirmeleri galeriden gizli AES-256 kasaya kaydedilir.',
                                        ),
                                        value: _downloadToVaultByDefault,
                                        onChanged: (val) async {
                                          setState(() =>
                                              _downloadToVaultByDefault = val);
                                          await widget
                                              .onUpdateRetentionSettings(
                                            downloadToVaultByDefault: val,
                                          );
                                          _notify(
                                            tr('Default Vault', 'Varsayılan Kasa'),
                                            val
                                                ? tr('New downloads will encrypt into Private Vault.',
                                                    'Yeni indirmeler Gizli Kasa\'ya şifrelenecek.')
                                                : tr('New downloads will save to Downloads/Aether.',
                                                    'Yeni indirmeler Downloads/Aether\'a kaydedilecek.'),
                                          );
                                        },
                                      ),
                                      const Divider(
                                        height: 1,
                                        color: AetherColors.glassBorder,
                                      ),
                                      Padding(
                                        padding: const EdgeInsets.all(14),
                                        child: Row(
                                          children: [
                                            Expanded(
                                              child: AetherPressable(
                                                enableHaptics: true,
                                                onTap: () async {
                                                  await widget.onTrimRam();
                                                  _notify(
                                                    tr('Memory Freed',
                                                        'Bellek Rahatlatıldı'),
                                                    tr('WebView and DNS caches trimmed.',
                                                        'WebView ve DNS önbelleği hafifletildi.'),
                                                  );
                                                },
                                                child: Container(
                                                  padding: const EdgeInsets
                                                      .symmetric(vertical: 11),
                                                  alignment: Alignment.center,
                                                  decoration: BoxDecoration(
                                                    color: AetherColors
                                                        .elevatedCard,
                                                    borderRadius:
                                                        BorderRadius.circular(
                                                            AetherRadius.md),
                                                    border: Border.all(
                                                      color: AetherColors
                                                          .glassBorder,
                                                    ),
                                                  ),
                                                  child: Text(
                                                    tr('Free RAM (${widget.usedHeapMb} MB)',
                                                        'RAM Rahatlat (${widget.usedHeapMb} MB)'),
                                                    style: const TextStyle(
                                                      fontSize: 12.5,
                                                      fontWeight:
                                                          FontWeight.w600,
                                                      color: AetherColors
                                                          .alabasterText,
                                                    ),
                                                  ),
                                                ),
                                              ),
                                            ),
                                            const SizedBox(width: 10),
                                            Expanded(
                                              child: AetherPressable(
                                                enableHaptics: true,
                                                onTap: () async {
                                                  await widget
                                                      .onClearBrowserData();
                                                  _notify(
                                                    tr('Data Cleared',
                                                        'Veriler Temizlendi'),
                                                    tr('Cookies, cache & frequent sites cleared.',
                                                        'Çerezler, önbellek ve sık gidilenler sıfırlandı.'),
                                                    tone: ToastTone
                                                        .securityWarning,
                                                  );
                                                },
                                                child: Container(
                                                  padding: const EdgeInsets
                                                      .symmetric(vertical: 11),
                                                  alignment: Alignment.center,
                                                  decoration: BoxDecoration(
                                                    color: AetherColors
                                                        .terracottaDangerSoft,
                                                    borderRadius:
                                                        BorderRadius.circular(
                                                            AetherRadius.md),
                                                    border: Border.all(
                                                      color: AetherColors
                                                          .terracottaDanger
                                                          .withOpacity(0.5),
                                                    ),
                                                  ),
                                                  child: Text(
                                                    tr('Clear Browsing Data',
                                                        'Tarama Verilerini Sil'),
                                                    style: const TextStyle(
                                                      fontSize: 12.5,
                                                      fontWeight:
                                                          FontWeight.w600,
                                                      color: AetherColors
                                                          .terracottaDanger,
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

                                const SizedBox(height: 28),
                              ],
                            ),
                          ),
                        ),
                      );
                    },
                  ),
                ),
              ],
            ),

            // Custom Floating Notification
            Align(
              alignment: Alignment.topCenter,
              child: Padding(
                padding:
                    const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
                child: AnimatedSwitcher(
                  duration: const Duration(milliseconds: 240),
                  child: _localToast != null
                      ? AetherCustomToastCard(
                          key: ValueKey(_localToast!.timestamp),
                          toast: _localToast!,
                          onDismiss: () => setState(() => _localToast = null),
                        )
                      : const SizedBox.shrink(),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildSectionTitle(String label) {
    return Text(
      label,
      style: const TextStyle(
        fontFamily: 'monospace',
        fontSize: 11,
        fontWeight: FontWeight.w600,
        letterSpacing: 0.9,
        color: AetherColors.mutedSlateText,
      ),
    );
  }

  Widget _buildCardContainer({required Widget child}) {
    return Container(
      width: double.infinity,
      decoration: BoxDecoration(
        color: AetherColors.graphiteSurface,
        borderRadius: BorderRadius.circular(AetherRadius.lg),
        border: Border.all(color: AetherColors.glassBorder),
      ),
      child: child,
    );
  }

  Widget _buildSwitchRow({
    required String title,
    required String subtitle,
    required bool value,
    required ValueChanged<bool> onChanged,
  }) {
    return Padding(
      padding: const EdgeInsets.all(14),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  title,
                  style: const TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.w600,
                    color: AetherColors.alabasterText,
                  ),
                ),
                const SizedBox(height: 3),
                Text(
                  subtitle,
                  style: const TextStyle(
                    fontSize: 12,
                    color: AetherColors.mutedSlateText,
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(width: 12),
          AetherSwitch(value: value, onChanged: onChanged),
        ],
      ),
    );
  }
}
