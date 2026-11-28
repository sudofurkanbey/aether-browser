import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'aether_i18n.dart';
import 'aether_theme.dart';
import 'aether_widgets.dart';

class ControlCenterSheet extends StatefulWidget {
  final int initialTab;
  final bool isRunning;
  final int listenPort;
  final int fragmentedCount;
  final int autoHealCount;
  final int cacheHitCount;
  final String lastDnsDebug;
  final String strategyId;
  final String dohProviderId;
  final bool isSystemVpnActive;
  final bool strictShield;
  final bool blockApk;
  final String searchEngine;
  final List<Map<String, dynamic>> streams;
  final List<Map<String, dynamic>> downloads;
  final List<Map<String, dynamic>> auditEvents;
  final Function(String id, String label) onSelectStrategy;
  final Function(String id, String label) onSelectDoh;
  final Function(String engine) onSelectSearchEngine;
  final VoidCallback onClearBrowserData;
  final Function(bool val) onToggleSystemVpn;
  final Function(bool strict, bool blockApk) onUpdateSecurityFlags;
  final Function(String streamId) onDownloadStream;

  const ControlCenterSheet({
    super.key,
    required this.initialTab,
    required this.isRunning,
    required this.listenPort,
    required this.fragmentedCount,
    required this.autoHealCount,
    required this.cacheHitCount,
    required this.lastDnsDebug,
    required this.strategyId,
    required this.dohProviderId,
    required this.isSystemVpnActive,
    required this.strictShield,
    required this.blockApk,
    required this.searchEngine,
    required this.streams,
    required this.downloads,
    required this.auditEvents,
    required this.onSelectStrategy,
    required this.onSelectDoh,
    required this.onSelectSearchEngine,
    required this.onClearBrowserData,
    required this.onToggleSystemVpn,
    required this.onUpdateSecurityFlags,
    required this.onDownloadStream,
  });

  @override
  State<ControlCenterSheet> createState() => _ControlCenterSheetState();
}

class _ControlCenterSheetState extends State<ControlCenterSheet> {
  late int _tabIndex;
  late String _selectedStrategy;
  late String _selectedDoh;
  late String _selectedEngine;
  late bool _vpnEnabled;
  late bool _strictEnabled;
  late bool _blockApkEnabled;

  @override
  void initState() {
    super.initState();
    _tabIndex = widget.initialTab;
    _selectedStrategy = widget.strategyId;
    _selectedDoh = widget.dohProviderId;
    _selectedEngine = widget.searchEngine;
    _vpnEnabled = widget.isSystemVpnActive;
    _strictEnabled = widget.strictShield;
    _blockApkEnabled = widget.blockApk;
  }

  @override
  void didUpdateWidget(covariant ControlCenterSheet oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.isSystemVpnActive != oldWidget.isSystemVpnActive) {
      _vpnEnabled = widget.isSystemVpnActive;
    }
    if (widget.strategyId != oldWidget.strategyId) {
      _selectedStrategy = widget.strategyId;
    }
    if (widget.dohProviderId != oldWidget.dohProviderId) {
      _selectedDoh = widget.dohProviderId;
    }
    if (widget.searchEngine != oldWidget.searchEngine) {
      _selectedEngine = widget.searchEngine;
    }
    if (widget.strictShield != oldWidget.strictShield) {
      _strictEnabled = widget.strictShield;
    }
    if (widget.blockApk != oldWidget.blockApk) {
      _blockApkEnabled = widget.blockApk;
    }
  }

  @override
  Widget build(BuildContext context) {
    final tabs = [
      tr('Tunnel', 'Tünel'),
      tr('Settings', 'Ayarlar'),
      tr('Media (${widget.streams.length})', 'Medya (${widget.streams.length})'),
      tr('Downloads (${widget.downloads.length})', 'İndirilenler (${widget.downloads.length})'),
      tr('Security', 'Güvenlik'),
    ];

    return FractionallySizedBox(
      heightFactor: 0.82,
      child: Container(
        decoration: const BoxDecoration(
          color: AetherColors.consoleBg,
          borderRadius: BorderRadius.vertical(top: Radius.circular(AetherRadius.xl)),
        ),
        padding: const EdgeInsets.fromLTRB(18, 12, 18, 16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Center(
              child: Container(
                width: 36,
                height: 4,
                decoration: BoxDecoration(
                  color: AetherColors.hairlineStrong,
                  borderRadius: BorderRadius.circular(2),
                ),
              ),
            ),
            const SizedBox(height: 16),
            SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Row(
                children: List.generate(tabs.length, (i) {
                  final selected = i == _tabIndex;
                  return Padding(
                    padding: const EdgeInsets.only(right: 8),
                    child: AetherPressable(
                      enableHaptics: true,
                      onTap: () => setState(() => _tabIndex = i),
                      child: AnimatedContainer(
                        duration: AetherMotion.ui,
                        curve: AetherMotion.easeOut,
                        height: 36,
                        alignment: Alignment.center,
                        padding: const EdgeInsets.symmetric(horizontal: 14),
                        decoration: BoxDecoration(
                          color: selected
                              ? AetherColors.primaryAction
                              : AetherColors.graphiteSurface,
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                          border: Border.all(
                            color: selected
                                ? AetherColors.primaryAction
                                : AetherColors.glassBorder,
                          ),
                        ),
                        child: Text(
                          tabs[i],
                          style: TextStyle(
                            fontSize: 13,
                            fontWeight: FontWeight.w600,
                            color: selected
                                ? AetherColors.primaryActionInk
                                : AetherColors.mutedSlateText,
                          ),
                        ),
                      ),
                    ),
                  );
                }),
              ),
            ),
            const SizedBox(height: 16),
            Expanded(
              child: AnimatedSwitcher(
                duration: const Duration(milliseconds: 200),
                child: _buildActiveTab(),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildActiveTab() {
    switch (_tabIndex) {
      case 0:
        return _buildDpiTab();
      case 1:
        return _buildSettingsTab();
      case 2:
        return _buildStreamsTab();
      case 3:
        return _buildDownloadsTab();
      default:
        return _buildSecurityTab();
    }
  }

  Widget _buildDpiTab() {
    final strategies = [
      (
        'adaptive_sni',
        tr('SNI & TLS Record Split (Recommended)', 'SNI ve TLS Record Parçalama (Önerilen)'),
        tr('Splits ClientHello across two TLS handshake records around the SNI host and separate TCP packets.',
            'ClientHello kaydını alan adı ortasından 2 ayrı TLS kaydına ve ayrık TCP paketlerine böler.'),
      ),
      (
        'aggressive_micro',
        tr('Pure TCP Micro-Chunk Split (Deep DPI)', 'Saf TCP Mikro Parçalama (Derin DPI)'),
        tr('Slices ClientHello around the SNI offset into 4 micro TCP segments without modifying TLS headers.',
            'TLS başlığını değiştirmeden paketi SNI etrafında 4 mikro TCP segmentine bölerek iletir.'),
      ),
      (
        'passive_doh',
        tr('Encrypted DNS Only (DoH)', 'Yalnızca Şifreli DNS (DoH)'),
        tr('Disables packet splitting; bypasses DNS blocking strictly via DoH.',
            'Paket bölme uygulamaz; yalnızca DNS engellemesini DoH üzerinden aşar.'),
      ),
    ];

    final dohProviders = [
      ('cloudflare', 'Cloudflare 1.1.1.1', 'DoH · 1.1.1.1 & 1.0.0.1'),
      ('quad9', 'Quad9 9.9.9.9', tr('DoH · Malware protection', 'DoH · Zararlı yazılım korumalı')),
      ('google', 'Google 8.8.8.8', 'DoH · 8.8.8.8 & 8.8.4.4'),
    ];

    return ListView(
      key: const ValueKey('tab_dpi'),
      children: [
        // System-wide VPN Toggle Row
        Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.lg),
            border: Border.all(
              color: _vpnEnabled
                  ? AetherColors.sageProtected.withOpacity(0.55)
                  : AetherColors.glassBorder,
            ),
          ),
          child: Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      _vpnEnabled
                          ? tr('Device-wide tunnel active', 'Sistem geneli VPN açık')
                          : tr('Device-wide tunnel off', 'Sistem geneli VPN kapalı'),
                      style: TextStyle(
                        fontSize: 15,
                        fontWeight: FontWeight.w600,
                        color: _vpnEnabled
                            ? AetherColors.sageProtected
                            : AetherColors.alabasterText,
                      ),
                    ),
                    const SizedBox(height: 3),
                    Text(
                      tr(
                        'Enables local DoH + SNI splitting across Chrome, Discord and all apps.',
                        'Chrome, Discord ve tüm uygulamalarda DoH + SNI parçalamayı açar.',
                      ),
                      style: const TextStyle(
                        fontSize: 12.5,
                        color: AetherColors.mutedSlateText,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 12),
              AetherSwitch(
                value: _vpnEnabled,
                onChanged: (v) {
                  setState(() => _vpnEnabled = v);
                  widget.onToggleSystemVpn(v);
                },
              ),
            ],
          ),
        ),

        const SizedBox(height: 12),

        // In-App Tunnel Status
        Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.md),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                tr('Local browser engine', 'Yerel tarayıcı motoru'),
                style: const TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.w600,
                  color: AetherColors.alabasterText,
                ),
              ),
              const SizedBox(height: 4),
              Text(
                '127.0.0.1:${widget.listenPort} · ${widget.fragmentedCount} ${tr('pkts', 'paket')} · ${widget.lastDnsDebug}',
                style: const TextStyle(
                  fontFamily: 'monospace',
                  fontSize: 11.5,
                  color: AetherColors.mutedSlateText,
                ),
              ),
            ],
          ),
        ),

        const SizedBox(height: 18),
        Text(
          tr('DPI splitting method', 'DPI parçalama yöntemi'),
          style: const TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w500,
            color: AetherColors.mutedSlateText,
          ),
        ),
        const SizedBox(height: 8),

        // Grouped 1px hairline list
        Container(
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.md),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Column(
            children: List.generate(strategies.length, (i) {
              final s = strategies[i];
              final isSel = _selectedStrategy == s.$1;
              return Column(
                children: [
                  if (i > 0) Container(height: 1, color: AetherColors.glassBorder),
                  AetherPressable(
                    enableHaptics: true,
                    onTap: () {
                      setState(() => _selectedStrategy = s.$1);
                      widget.onSelectStrategy(s.$1, s.$2);
                    },
                    child: Padding(
                      padding: const EdgeInsets.all(13),
                      child: Row(
                        children: [
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  s.$2,
                                  style: TextStyle(
                                    fontSize: 13.5,
                                    fontWeight: FontWeight.w600,
                                    color: isSel
                                        ? AetherColors.alabasterText
                                        : AetherColors.mutedSlateText,
                                  ),
                                ),
                                const SizedBox(height: 3),
                                Text(
                                  s.$3,
                                  style: const TextStyle(
                                    fontSize: 12,
                                    color: AetherColors.mutedSlateText,
                                  ),
                                ),
                              ],
                            ),
                          ),
                          const SizedBox(width: 10),
                          Icon(
                            isSel
                                ? Icons.radio_button_checked_rounded
                                : Icons.radio_button_off_rounded,
                            size: 18,
                            color: isSel
                                ? AetherColors.sageProtected
                                : AetherColors.subtleText,
                          ),
                        ],
                      ),
                    ),
                  ),
                ],
              );
            }),
          ),
        ),

        const SizedBox(height: 18),
        Text(
          tr('Encrypted DNS provider · ${widget.cacheHitCount} cached',
              'Şifreli DNS sağlayıcısı · ${widget.cacheHitCount} önbellek'),
          style: const TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w500,
            color: AetherColors.mutedSlateText,
          ),
        ),
        const SizedBox(height: 8),

        Container(
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.md),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Column(
            children: List.generate(dohProviders.length, (i) {
              final p = dohProviders[i];
              final isSel = _selectedDoh == p.$1;
              return Column(
                children: [
                  if (i > 0) Container(height: 1, color: AetherColors.glassBorder),
                  AetherPressable(
                    enableHaptics: true,
                    onTap: () {
                      setState(() => _selectedDoh = p.$1);
                      widget.onSelectDoh(p.$1, p.$2);
                    },
                    child: Padding(
                      padding: const EdgeInsets.all(13),
                      child: Row(
                        children: [
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  p.$2,
                                  style: TextStyle(
                                    fontSize: 13.5,
                                    fontWeight: FontWeight.w600,
                                    color: isSel
                                        ? AetherColors.alabasterText
                                        : AetherColors.mutedSlateText,
                                  ),
                                ),
                                const SizedBox(height: 2),
                                Text(
                                  p.$3,
                                  style: const TextStyle(
                                    fontFamily: 'monospace',
                                    fontSize: 11,
                                    color: AetherColors.mutedSlateText,
                                  ),
                                ),
                              ],
                            ),
                          ),
                          if (isSel)
                            const Icon(
                              Icons.check_rounded,
                              size: 18,
                              color: AetherColors.sageProtected,
                            ),
                        ],
                      ),
                    ),
                  ),
                ],
              );
            }),
          ),
        ),
        const SizedBox(height: 12),
      ],
    );
  }

  Widget _buildSettingsTab() {
    final searchEngines = [
      ('google', 'Google', tr('Global search index', 'Global arama dizini')),
      ('duckduckgo', 'DuckDuckGo', tr('Private tracker-free search', 'İzleyicisiz gizli arama')),
      ('brave', 'Brave Search', tr('Independent search index', 'Bağımsız arama dizini')),
      ('yandex', 'Yandex', tr('Alternative search engine', 'Alternatif arama dizini')),
    ];

    return ListView(
      key: const ValueKey('tab_settings'),
      children: [
        Text(
          tr('Default search engine', 'Varsayılan arama motoru'),
          style: const TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w500,
            color: AetherColors.mutedSlateText,
          ),
        ),
        const SizedBox(height: 8),

        Container(
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.md),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Column(
            children: List.generate(searchEngines.length, (i) {
              final e = searchEngines[i];
              final isSel = _selectedEngine == e.$1;
              return Column(
                children: [
                  if (i > 0) Container(height: 1, color: AetherColors.glassBorder),
                  AetherPressable(
                    enableHaptics: true,
                    onTap: () {
                      setState(() => _selectedEngine = e.$1);
                      widget.onSelectSearchEngine(e.$1);
                    },
                    child: Padding(
                      padding: const EdgeInsets.all(13),
                      child: Row(
                        children: [
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  e.$2,
                                  style: TextStyle(
                                    fontSize: 14,
                                    fontWeight: FontWeight.w600,
                                    color: isSel
                                        ? AetherColors.alabasterText
                                        : AetherColors.mutedSlateText,
                                  ),
                                ),
                                Text(
                                  e.$3,
                                  style: const TextStyle(
                                    fontSize: 12,
                                    color: AetherColors.mutedSlateText,
                                  ),
                                ),
                              ],
                            ),
                          ),
                          if (isSel)
                            const Icon(
                              Icons.check_rounded,
                              size: 18,
                              color: AetherColors.alabasterText,
                            ),
                        ],
                      ),
                    ),
                  ),
                ],
              );
            }),
          ),
        ),

        const SizedBox(height: 18),

        Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.lg),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                tr('Privacy & cache cleanup', 'Gizlilik ve önbellek temizliği'),
                style: const TextStyle(
                  fontSize: 14,
                  fontWeight: FontWeight.w600,
                  color: AetherColors.alabasterText,
                ),
              ),
              const SizedBox(height: 4),
              Text(
                tr('Clears WebView cache, cookies, and DNS resolution history in one tap.',
                    'WebView önbelleğini, site çerezlerini ve DNS çözümleme geçmişini tek dokunuşla sıfırlar.'),
                style: const TextStyle(
                  fontSize: 12.5,
                  color: AetherColors.mutedSlateText,
                ),
              ),
              const SizedBox(height: 12),
              AetherPressable(
                enableHaptics: true,
                onTap: widget.onClearBrowserData,
                child: Container(
                  width: double.infinity,
                  height: 44,
                  alignment: Alignment.center,
                  decoration: BoxDecoration(
                    color: AetherColors.ochreWarningSoft,
                    borderRadius: BorderRadius.circular(AetherRadius.md),
                    border: Border.all(
                      color: AetherColors.ochreWarning.withOpacity(0.5),
                    ),
                  ),
                  child: Text(
                    tr('Clear data and cache', 'Verileri ve önbelleği temizle'),
                    style: const TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.w600,
                      color: AetherColors.ochreWarning,
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),

        const SizedBox(height: 14),

        Container(
          padding: const EdgeInsets.all(13),
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.md),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Text(
            tr(
              'You can also toggle the device-wide tunnel from the Android Quick Settings tile or Home Screen widget without opening the browser.',
              'Bildirim panelindeki Aether Kalkan düğmesinden veya ana ekran araç takımından tarayıcıyı açmadan da sistem geneli VPN\'i açıp kapatabilirsin.',
            ),
            style: const TextStyle(
              fontSize: 12,
              height: 1.45,
              color: AetherColors.mutedSlateText,
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildStreamsTab() {
    if (widget.streams.isEmpty) {
      return Center(
        key: const ValueKey('tab_streams_empty'),
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Text(
            tr(
              'No media streams detected on this page yet. Play a video to capture streams here.',
              'Bu sayfada henüz medya akışı yakalanmadı. Bir video oynattığında akışlar burada listelenir.',
            ),
            textAlign: TextAlign.center,
            style: const TextStyle(color: AetherColors.mutedSlateText, fontSize: 13.5),
          ),
        ),
      );
    }

    return ListView.separated(
      key: const ValueKey('tab_streams'),
      itemCount: widget.streams.length,
      separatorBuilder: (_, __) => const SizedBox(height: 10),
      itemBuilder: (context, index) {
        final s = widget.streams[index];
        return Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.md),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Text(
                          '${s['badge']}',
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            fontWeight: FontWeight.w600,
                            color: AetherColors.alabasterText,
                          ),
                        ),
                        const SizedBox(width: 8),
                        Text(
                          '${s['quality']}',
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            color: AetherColors.sageProtected,
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      '${s['title']}',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w600,
                        color: AetherColors.alabasterText,
                      ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      '${s['url']}',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontSize: 11.5,
                        color: AetherColors.mutedSlateText,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 12),
              AetherPressable(
                enableHaptics: true,
                onTap: () => widget.onDownloadStream('${s['id']}'),
                child: Container(
                  height: 38,
                  padding: const EdgeInsets.symmetric(horizontal: 14),
                  alignment: Alignment.center,
                  decoration: BoxDecoration(
                    color: AetherColors.primaryAction,
                    borderRadius: BorderRadius.circular(AetherRadius.md),
                  ),
                  child: Text(
                    tr('Download', 'İndir'),
                    style: const TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w600,
                      color: AetherColors.primaryActionInk,
                    ),
                  ),
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildDownloadsTab() {
    if (widget.downloads.isEmpty) {
      return Center(
        key: const ValueKey('tab_dl_empty'),
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Text(
            tr(
              'No downloads yet. Files are saved with SHA-256 verification into Downloads/Aether with zero storage permissions.',
              'Henüz indirme yok. İndirilen dosyalar depolama izni istemeden doğrudan Downloads/Aether klasörüne SHA-256 doğrulamasıyla kaydedilir.',
            ),
            textAlign: TextAlign.center,
            style: const TextStyle(color: AetherColors.mutedSlateText, fontSize: 13.5),
          ),
        ),
      );
    }

    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.only(bottom: 10),
          child: Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(
                tr('Downloaded media', 'İndirilen medyalar'),
                style: const TextStyle(
                  fontSize: 14,
                  fontWeight: FontWeight.w600,
                  color: AetherColors.alabasterText,
                ),
              ),
              AetherPressable(
                onTap: () {
                  const MethodChannel('com.aether.browser/engine')
                      .invokeMethod('openDownloadsFolder');
                },
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                  decoration: BoxDecoration(
                    color: AetherColors.graphiteSurface,
                    borderRadius: BorderRadius.circular(AetherRadius.sm),
                    border: Border.all(color: AetherColors.glassBorder),
                  ),
                  child: Row(
                    children: [
                      const Icon(
                        Icons.folder_open_rounded,
                        size: 14,
                        color: AetherColors.mutedSlateText,
                      ),
                      const SizedBox(width: 5),
                      Text(
                        tr('Open folder', 'Klasörü aç'),
                        style: const TextStyle(
                          fontSize: 12,
                          color: AetherColors.alabasterText,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ],
          ),
        ),
        Expanded(
          child: ListView.separated(
            key: const ValueKey('tab_dl'),
            itemCount: widget.downloads.length,
            separatorBuilder: (_, __) => const SizedBox(height: 10),
            itemBuilder: (context, index) {
              final d = widget.downloads[index];
              final pct = (d['progressPercent'] as num?)?.toInt() ?? 0;
              final isErr = d['isQuarantinedOrFailed'] == true;
              final isDone = d['isCompleted'] == true;
              final sha = d['sha256Short'] as String?;

              return Container(
                padding: const EdgeInsets.all(14),
                decoration: BoxDecoration(
                  color: AetherColors.graphiteSurface,
                  borderRadius: BorderRadius.circular(AetherRadius.md),
                  border: Border.all(color: AetherColors.glassBorder),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        Expanded(
                          child: Text(
                            '${d['fileName']}',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(
                              fontSize: 13.5,
                              fontWeight: FontWeight.w600,
                              color: AetherColors.alabasterText,
                            ),
                          ),
                        ),
                        const SizedBox(width: 8),
                        Text(
                          '$pct%',
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11.5,
                            color: AetherColors.sageProtected,
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 6),
                    ClipRRect(
                      borderRadius: BorderRadius.circular(3),
                      child: LinearProgressIndicator(
                        value: (pct / 100.0).clamp(0.0, 1.0),
                        backgroundColor: AetherColors.obsidianBg,
                        color: isErr
                            ? AetherColors.terracottaDanger
                            : (isDone
                                ? AetherColors.sageProtected
                                : AetherColors.alabasterText),
                        minHeight: 4,
                      ),
                    ),
                    const SizedBox(height: 8),
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        Expanded(
                          child: Text(
                            '${d['statusLabel']}${sha != null ? ' · SHA-256: $sha…' : ''}',
                            style: const TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11,
                              color: AetherColors.mutedSlateText,
                            ),
                          ),
                        ),
                        if (isDone) ...[
                          const SizedBox(width: 8),
                          AetherPressable(
                            enableHaptics: true,
                            onTap: () {
                              const MethodChannel('com.aether.browser/engine')
                                  .invokeMethod('openDownloadedFile', {'id': d['id']});
                            },
                            child: Container(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 12,
                                vertical: 6,
                              ),
                              decoration: BoxDecoration(
                                color: AetherColors.primaryAction,
                                borderRadius:
                                    BorderRadius.circular(AetherRadius.sm),
                              ),
                              child: Text(
                                tr('Play', 'Oynat'),
                                style: const TextStyle(
                                  fontSize: 12,
                                  fontWeight: FontWeight.w600,
                                  color: AetherColors.primaryActionInk,
                                ),
                              ),
                            ),
                          ),
                        ],
                      ],
                    ),
                  ],
                ),
              );
            },
          ),
        ),
      ],
    );
  }

  Widget _buildSecurityTab() {
    return ListView(
      key: const ValueKey('tab_sec'),
      children: [
        Container(
          decoration: BoxDecoration(
            color: AetherColors.graphiteSurface,
            borderRadius: BorderRadius.circular(AetherRadius.md),
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: Column(
            children: [
              Padding(
                padding: const EdgeInsets.all(14),
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            tr('Automatic .APK & executable lock',
                                'Otomatik .APK ve zararlı paket kilidi'),
                            style: const TextStyle(
                              fontSize: 13.5,
                              fontWeight: FontWeight.w600,
                              color: AetherColors.alabasterText,
                            ),
                          ),
                          const SizedBox(height: 2),
                          Text(
                            tr('Blocks sites from silently downloading .apk, .dex or .sh files.',
                                'Sitelerin habersiz .apk, .dex veya .sh indirmesini engeller.'),
                            style: const TextStyle(
                              fontSize: 12,
                              color: AetherColors.mutedSlateText,
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(width: 10),
                    AetherSwitch(
                      value: _blockApkEnabled,
                      onChanged: (v) {
                        setState(() => _blockApkEnabled = v);
                        widget.onUpdateSecurityFlags(_strictEnabled, v);
                      },
                    ),
                  ],
                ),
              ),
              Container(height: 1, color: AetherColors.glassBorder),
              Padding(
                padding: const EdgeInsets.all(14),
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            tr('Socket-level ad & miner shield',
                                'Soket seviyesi reklam ve madenci kalkanı'),
                            style: const TextStyle(
                              fontSize: 13.5,
                              fontWeight: FontWeight.w600,
                              color: AetherColors.alabasterText,
                            ),
                          ),
                          const SizedBox(height: 2),
                          Text(
                            tr('Drops malicious domains locally before wasting bandwidth.',
                                'Zararlı alan adlarını veri harcamadan yerel katmanda düşürür.'),
                            style: const TextStyle(
                              fontSize: 12,
                              color: AetherColors.mutedSlateText,
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(width: 10),
                    AetherSwitch(
                      value: _strictEnabled,
                      onChanged: (v) {
                        setState(() => _strictEnabled = v);
                        widget.onUpdateSecurityFlags(v, _blockApkEnabled);
                      },
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 18),
        Text(
          tr('Security audit log (${widget.auditEvents.length})',
              'Güvenlik denetim kaydı (${widget.auditEvents.length})'),
          style: const TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w500,
            color: AetherColors.mutedSlateText,
          ),
        ),
        const SizedBox(height: 8),
        ...widget.auditEvents.map((ev) {
          return Padding(
            padding: const EdgeInsets.only(bottom: 8),
            child: Container(
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: AetherColors.graphiteSurface,
                borderRadius: BorderRadius.circular(AetherRadius.md),
                border: Border.all(
                  color: AetherColors.terracottaDanger.withOpacity(0.4),
                ),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    '${ev['category']} · ${ev['target']}',
                    style: const TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w600,
                      color: AetherColors.terracottaDanger,
                    ),
                  ),
                  const SizedBox(height: 2),
                  Text(
                    '${ev['action']}',
                    style: const TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 11,
                      color: AetherColors.mutedSlateText,
                    ),
                  ),
                ],
              ),
            ),
          );
        }),
      ],
    );
  }
}
