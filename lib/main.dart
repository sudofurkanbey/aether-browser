import 'dart:async';
import 'dart:ui';
import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'ui/aether_downloads_screen.dart';
import 'ui/aether_home_screen.dart';
import 'ui/aether_i18n.dart';
import 'ui/aether_settings_screen.dart';
import 'ui/aether_tabs_screen.dart';
import 'ui/aether_theme.dart';
import 'ui/aether_widgets.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  SystemChrome.setSystemUIOverlayStyle(
    const SystemUiOverlayStyle(
      statusBarColor: Colors.transparent,
      statusBarIconBrightness: Brightness.light,
      systemNavigationBarColor: Color(0xFF111113),
      systemNavigationBarIconBrightness: Brightness.light,
    ),
  );
  runApp(const AetherBrowserApp());
}

class AetherBrowserApp extends StatelessWidget {
  const AetherBrowserApp({super.key});

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<String>(
      valueListenable: AetherI18n.languageNotifier,
      builder: (_, __, ___) => MaterialApp(
        title: 'Aether',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(
          brightness: Brightness.dark,
          scaffoldBackgroundColor: AetherColors.obsidianBg,
          colorScheme: const ColorScheme.dark(
            primary: AetherColors.primaryAction,
            secondary: AetherColors.sageProtected,
            surface: AetherColors.graphiteSurface,
            error: AetherColors.terracottaDanger,
          ),
          useMaterial3: true,
        ),
        home: const AetherBrowserShell(),
      ),
    );
  }
}

class AetherBrowserShell extends StatefulWidget {
  const AetherBrowserShell({super.key});

  @override
  State<AetherBrowserShell> createState() => _AetherBrowserShellState();
}

class _AetherBrowserShellState extends State<AetherBrowserShell>
    with SingleTickerProviderStateMixin {
  static const MethodChannel _engineChannel =
      MethodChannel('com.aether.browser/engine');

  final TextEditingController _urlController = TextEditingController(text: '');
  final FocusNode _urlFocusNode = FocusNode();
  final GlobalKey _omniboxFieldKey = GlobalKey();

  Timer? _telemetryTimer;
  Timer? _toastTimer;
  Timer? _debounceTimer;
  Timer? _bootstrapFallbackTimer;

  bool _isHomePage = true;
  bool _bootstrapReady = false;
  List<String> _suggestions = [];
  final Map<String, List<String>> _suggestionCache = {};
  int _suggestionSeq = 0;
  DateTime _lastSuggestFetch = DateTime.fromMillisecondsSinceEpoch(0);
  Map<String, String> _tabPreviews = {};

  bool _isRunning = true;
  int _listenPort = 0;
  int _fragmentedCount = 0;
  int _blockedCount = 0;
  int _autoHealCount = 0;
  int _cacheHitCount = 0;
  String _lastDnsDebug = 'Ready';
  String _strategyId = 'adaptive_sni';
  String _dohProviderId = 'cloudflare';
  bool _isSystemVpnActive = false;
  bool _strictShield = true;
  bool _blockApk = true;
  int _usedHeapMb = 24;
  int _progress = 100;
  String _lastKnownServerUrl = '';

  // Multi-Tab Engine State
  List<BrowserTab> _tabs = [
    BrowserTab(
      id: 'tab_init',
      url: '',
      title: 'New Tab',
      isHomePage: true,
    ),
  ];
  int _activeTabIndex = 0;
  bool _isTabsScreenOpen = false;
  String _searchEngine = 'google';
  bool _clearTabsOnExit = false;
  int _autoCloseInactiveDays = 0;
  bool _clearHistoryOnExit = false;
  bool _downloadToVaultByDefault = false;
  String _language = 'en';
  bool _dismissedMediaForCurrentPage = false;
  Map<String, dynamic>? _activeVideo;
  bool _isCinemaModeActive = false;
  bool _cinemaHudVisible = true;
  bool _cinemaFitCover = false;
  double? _draggingSeekSec;

  // Cinema Touch Gesture States (Double-tap 10s, Left Brightness, Right Volume, Lower-Mid Hold-Speed)
  double _cinemaVolume = 0.65;
  double _cinemaBrightness = 0.65;
  double _baseCinemaSpeed = 1.0;
  double? _tempHoldSpeed;
  double _speedDragStartX = 0.0;
  bool _hDragEngaged = false;
  String? _activeVerticalGesture; // 'volume' | 'brightness'
  double _vDragAccum = 0.0;
  bool _vDragEngaged = false;
  String? _vDragPendingSide;
  Timer? _gestureHudTimer;
  int _doubleTapSeekDeltaSec = 0; // negative = left (-10s), positive = right (+10s)
  Timer? _doubleTapSeekTimer;
  Offset _lastDoubleTapDownPos = Offset.zero;

  List<Map<String, dynamic>> _streams = [];
  List<Map<String, dynamic>> _downloads = [];
  List<Map<String, dynamic>> _auditEvents = [];
  List<FrequentDomainEntry> _frequentDomains = [];
  List<Map<String, dynamic>> _bookmarks = [
    {'url': 'https://www.temu.com', 'title': 'Temu'},
    {'url': 'https://discord.com', 'title': 'Discord'},
    {'url': 'https://www.youtube.com', 'title': 'YouTube'},
    {'url': 'https://x.com', 'title': 'X'},
    {'url': 'https://www.google.com', 'title': 'Google'},
    {'url': 'https://github.com', 'title': 'GitHub'},
    {'url': 'https://www.reddit.com', 'title': 'Reddit'},
    {'url': 'https://www.twitch.tv', 'title': 'Twitch'},
  ];
  List<Map<String, dynamic>> _readingList = [];
  bool _desktopMode = false;
  bool _readerMode = false;
  final Set<String> _desktopTabIds = {};
  final Set<String> _readerTabIds = {};

  bool _isFindBarOpen = false;
  final TextEditingController _findController = TextEditingController();
  final FocusNode _findFocusNode = FocusNode();
  int _findActiveMatch = 0;
  int _findTotalMatches = 0;
  DateTime? _lastBackPressAt;

  bool get _isIncognitoTab =>
      _activeTabIndex < _tabs.length &&
      _tabs[_activeTabIndex].id.startsWith('incognito_');

  AetherToastMessage? _activeToast;
  late final AnimationController _pulseController;

  @override
  void initState() {
    super.initState();
    _pulseController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 950),
    )..repeat(reverse: true);

    // Auto Ctrl+A on Tap/Focus: Select all URL text instantly when search bar gets focus
    _urlFocusNode.addListener(() {
      if (_urlFocusNode.hasFocus) {
        _urlController.selection = TextSelection(
          baseOffset: 0,
          extentOffset: _urlController.text.length,
        );
      }
      if (mounted) setState(() {});
    });

    _engineChannel.setMethodCallHandler(_handleNativeEngineCallback);
    _syncNativeWebViewVisibility();
    _loadBootstrapState();
    _bootstrapFallbackTimer = Timer(const Duration(milliseconds: 650), () {
      if (mounted && !_bootstrapReady) {
        setState(() => _bootstrapReady = true);
      }
    });
    _pollEngineSnapshot();
    _telemetryTimer = Timer.periodic(
      const Duration(milliseconds: 900),
      (_) => _pollEngineSnapshot(),
    );
  }

  Future<dynamic> _handleNativeEngineCallback(MethodCall call) async {
    if (call.method == 'onSiteCinemaEntered') {
      final args = call.arguments is Map
          ? Map<String, dynamic>.from(call.arguments as Map)
          : <String, dynamic>{};
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      if (mounted) {
        setState(() {
          _isCinemaModeActive = true;
          _cinemaHudVisible = true;
          _baseCinemaSpeed =
              (_activeVideo?['playbackRate'] as num?)?.toDouble() ?? 1.0;
          _tempHoldSpeed = null;
          if (args.containsKey('volume')) {
            _cinemaVolume =
                ((args['volume'] as num?)?.toDouble() ?? _cinemaVolume)
                    .clamp(0.0, 1.0);
          }
          if (args.containsKey('brightness')) {
            _cinemaBrightness =
                ((args['brightness'] as num?)?.toDouble() ?? _cinemaBrightness)
                    .clamp(0.02, 1.0);
          }
        });
      }
      _pollEngineSnapshot();
      return true;
    } else if (call.method == 'onCardLongPress') {
      final args = call.arguments is Map
          ? Map<String, dynamic>.from(call.arguments as Map)
          : <String, dynamic>{};
      final url = (args['url'] as String?)?.trim() ?? '';
      final imgUrl = (args['imgUrl'] as String?)?.trim() ?? '';
      final title = (args['title'] as String?)?.trim() ?? '';
      final nx = ((args['nx'] as num?)?.toDouble() ?? 0.5).clamp(0.05, 0.95);
      final ny = ((args['ny'] as num?)?.toDouble() ?? 0.45).clamp(0.08, 0.90);
      if (mounted && (url.isNotEmpty || imgUrl.isNotEmpty)) {
        _showFloatingCardMenu(
          url: url,
          imgUrl: imgUrl,
          title: title,
          nx: nx,
          ny: ny,
        );
      }
      return true;
    } else if (call.method == 'onFindMatches') {
      final args = call.arguments is Map
          ? Map<String, dynamic>.from(call.arguments as Map)
          : <String, dynamic>{};
      if (mounted) {
        setState(() {
          _findActiveMatch = (args['active'] as num?)?.toInt() ?? 0;
          _findTotalMatches = (args['total'] as num?)?.toInt() ?? 0;
        });
      }
      return true;
    } else if (call.method == 'onSharedMediaImported') {
      final args = call.arguments is Map
          ? Map<String, dynamic>.from(call.arguments as Map)
          : <String, dynamic>{};
      final title = (args['title'] as String?) ??
          tr('Added to Private Vault', "Gizli Kasa'ya Eklendi");
      final msg = (args['message'] as String?) ?? '';
      final isWarn = args['isWarning'] == true;
      if (mounted && msg.isNotEmpty) {
        _showCustomToast(
          title,
          msg,
          tone: isWarn ? ToastTone.securityWarning : ToastTone.shieldSuccess,
        );
      }
      return true;
    }
    return null;
  }

  void _closeFindBar() {
    _findFocusNode.unfocus();
    _findController.clear();
    _engineChannel.invokeMethod('clearFind').catchError((_) {});
    if (mounted) {
      setState(() {
        _isFindBarOpen = false;
        _findActiveMatch = 0;
        _findTotalMatches = 0;
      });
    }
  }

  Future<void> _handleInAppBack({bool allowExitOnHome = false}) async {
    if (_isCinemaModeActive) {
      await _exitCinemaMode();
      return;
    }
    if (_isFindBarOpen) {
      _closeFindBar();
      return;
    }
    if (_isTabsScreenOpen) {
      _closeTabsScreen();
      return;
    }
    if (_urlFocusNode.hasFocus) {
      _urlFocusNode.unfocus();
      setState(() => _suggestions = []);
      return;
    }
    if (!_isHomePage) {
      bool wentBack = false;
      try {
        wentBack =
            (await _engineChannel.invokeMethod<bool>('goBack')) == true;
      } catch (_) {}
      if (!wentBack && mounted) {
        _goToHomePage();
      }
      return;
    }
    if (allowExitOnHome) {
      final now = DateTime.now();
      if (_lastBackPressAt != null &&
          now.difference(_lastBackPressAt!) < const Duration(seconds: 2)) {
        await SystemNavigator.pop();
      } else {
        _lastBackPressAt = now;
        _showCustomToast(
          tr('Exit Aether', "Aether'den Çık"),
          tr('Press back again to exit.', 'Çıkmak için geri tuşuna tekrar bas.'),
          tone: ToastTone.downloadInfo,
        );
      }
    }
  }

  String _cleanMenuHost(String url) {
    try {
      final u = Uri.parse(url);
      final host = u.host.replaceFirst(RegExp(r'^www\.'), '');
      return host.isNotEmpty ? host : url;
    } catch (_) {
      return url;
    }
  }

  void _showFloatingCardMenu({
    required String url,
    required String imgUrl,
    required String title,
    required double nx,
    required double ny,
  }) {
    HapticFeedback.mediumImpact();
    final media = MediaQuery.of(context);
    final screenW = media.size.width;
    final screenH = media.size.height;
    final topInset = media.padding.top + 12.0;
    final bottomInset = media.padding.bottom + 16.0;

    final double menuW = (screenW - 32.0).clamp(220.0, 276.0);
    final int actionCount =
        (url.isNotEmpty ? 2 : 0) + 1 + (imgUrl.isNotEmpty ? 1 : 0);
    final double estH = 74.0 + (actionCount * 46.0);

    final double anchorX = nx * screenW;
    final double anchorY = ny * screenH;
    final double left = (anchorX - menuW * 0.5).clamp(
      14.0,
      (screenW - menuW - 14.0).clamp(14.0, screenW),
    );
    final double preferTop = anchorY > screenH * 0.62
        ? anchorY - estH - 12.0
        : anchorY + 12.0;
    final double top = preferTop.clamp(
      topInset,
      (screenH - bottomInset - estH).clamp(topInset, screenH),
    );

    final headerTitle = title.isNotEmpty
        ? title
        : _cleanMenuHost(url.isNotEmpty ? url : imgUrl);
    final copyTarget = url.isNotEmpty ? url : imgUrl;

    showGeneralDialog<void>(
      context: context,
      barrierDismissible: true,
      barrierLabel: tr('Close', 'Kapat'),
      barrierColor: Colors.black.withOpacity(0.28),
      transitionDuration: const Duration(milliseconds: 190),
      pageBuilder: (dialogCtx, _, __) {
        return Stack(
          children: [
            Positioned(
              left: left,
              top: top,
              width: menuW,
              child: Material(
                color: Colors.transparent,
                child: ClipRRect(
                  borderRadius: BorderRadius.circular(AetherRadius.lg),
                  child: BackdropFilter(
                    filter: ImageFilter.blur(sigmaX: 16, sigmaY: 16),
                    child: Container(
                      decoration: BoxDecoration(
                        color: AetherColors.consoleBg.withOpacity(0.92),
                        borderRadius: BorderRadius.circular(AetherRadius.lg),
                        border: Border.all(
                          color: AetherColors.hairlineStrong.withOpacity(0.65),
                        ),
                        boxShadow: [
                          BoxShadow(
                            color: Colors.black.withOpacity(0.50),
                            blurRadius: 24,
                            offset: const Offset(0, 10),
                          ),
                        ],
                      ),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          // Context Header
                          Padding(
                            padding: const EdgeInsets.fromLTRB(12, 11, 12, 10),
                            child: Row(
                              children: [
                                if (imgUrl.isNotEmpty) ...[
                                  ClipRRect(
                                    borderRadius: BorderRadius.circular(8),
                                    child: Image.network(
                                      imgUrl,
                                      width: 38,
                                      height: 38,
                                      fit: BoxFit.cover,
                                      errorBuilder: (_, __, ___) => Container(
                                        width: 38,
                                        height: 38,
                                        color: AetherColors.elevatedCard,
                                        child: const Icon(
                                          Icons.link_rounded,
                                          size: 16,
                                          color: AetherColors.mutedSlateText,
                                        ),
                                      ),
                                    ),
                                  ),
                                  const SizedBox(width: 10),
                                ] else ...[
                                  Container(
                                    width: 34,
                                    height: 34,
                                    decoration: BoxDecoration(
                                      color: AetherColors.elevatedCard,
                                      borderRadius: BorderRadius.circular(8),
                                    ),
                                    child: const Icon(
                                      Icons.link_rounded,
                                      size: 16,
                                      color: AetherColors.alabasterText,
                                    ),
                                  ),
                                  const SizedBox(width: 10),
                                ],
                                Expanded(
                                  child: Column(
                                    crossAxisAlignment:
                                        CrossAxisAlignment.start,
                                    children: [
                                      Text(
                                        headerTitle,
                                        maxLines: 2,
                                        overflow: TextOverflow.ellipsis,
                                        style: const TextStyle(
                                          fontSize: 12.5,
                                          fontWeight: FontWeight.w600,
                                          color: AetherColors.alabasterText,
                                          height: 1.2,
                                        ),
                                      ),
                                      if (url.isNotEmpty) ...[
                                        const SizedBox(height: 2),
                                        Text(
                                          _cleanMenuHost(url),
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: const TextStyle(
                                            fontSize: 10.5,
                                            color: AetherColors.mutedSlateText,
                                          ),
                                        ),
                                      ],
                                    ],
                                  ),
                                ),
                              ],
                            ),
                          ),
                          const Divider(
                            height: 1,
                            color: AetherColors.glassBorder,
                          ),
                          if (url.isNotEmpty) ...[
                            _buildFloatingMenuAction(
                              icon: Icons.tab_rounded,
                              label: tr('Open in background tab',
                                  'Arka planda yeni sekmede aç'),
                              onTap: () {
                                Navigator.of(dialogCtx).pop();
                                _addNewTabInBackground(url);
                              },
                            ),
                            _buildFloatingMenuAction(
                              icon: Icons.open_in_new_rounded,
                              label: tr('Open in new tab', 'Yeni sekmede aç'),
                              onTap: () {
                                Navigator.of(dialogCtx).pop();
                                _addNewTab(url);
                              },
                            ),
                          ],
                          _buildFloatingMenuAction(
                            icon: Icons.copy_rounded,
                            label: tr('Copy link', 'Bağlantıyı kopyala'),
                            onTap: () async {
                              Navigator.of(dialogCtx).pop();
                              await Clipboard.setData(
                                ClipboardData(text: copyTarget),
                              );
                              _showCustomToast(
                                tr('Copied', 'Kopyalandı'),
                                tr('Link copied to clipboard.',
                                    'Bağlantı panoya kopyalandı.'),
                                tone: ToastTone.shieldSuccess,
                              );
                            },
                          ),
                          if (imgUrl.isNotEmpty)
                            _buildFloatingMenuAction(
                              icon: Icons.download_rounded,
                              label: tr('Download image', 'Görseli indir'),
                              onTap: () async {
                                Navigator.of(dialogCtx).pop();
                                final raw =
                                    await _engineChannel.invokeMethod<Map>(
                                  'downloadDirectUrl',
                                  {'url': imgUrl},
                                );
                                final res = Map<String, dynamic>.from(raw ?? {});
                                _showCustomToast(
                                  res['isWarning'] == true
                                      ? tr('Download Failed', 'İndirilemedi')
                                      : tr('Download Started',
                                          'İndirme Başlatıldı'),
                                  (res['message'] as String?) ??
                                      tr('Image added to queue.',
                                          'Görsel kuyruğa alındı.'),
                                  tone: res['isWarning'] == true
                                      ? ToastTone.securityWarning
                                      : ToastTone.downloadInfo,
                                );
                              },
                            ),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ],
        );
      },
      transitionBuilder: (ctx, anim, secAnim, child) {
        final curved = CurvedAnimation(parent: anim, curve: Curves.easeOutCubic);
        return FadeTransition(
          opacity: curved,
          child: ScaleTransition(
            scale: Tween<double>(begin: 0.92, end: 1.0).animate(curved),
            alignment: Alignment(
              (nx * 2.0 - 1.0).clamp(-0.85, 0.85),
              (ny * 2.0 - 1.0).clamp(-0.85, 0.85),
            ),
            child: child,
          ),
        );
      },
    );
  }

  Widget _buildFloatingMenuAction({
    required IconData icon,
    required String label,
    required VoidCallback onTap,
  }) {
    return InkWell(
      onTap: () {
        HapticFeedback.selectionClick();
        onTap();
      },
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
        child: Row(
          children: [
            Icon(icon, size: 17, color: AetherColors.alabasterText),
            const SizedBox(width: 12),
            Expanded(
              child: Text(
                label,
                style: const TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.w500,
                  color: AetherColors.alabasterText,
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  void _focusOmnibox() {
    _engineChannel.invokeMethod('releaseWebViewFocus').catchError((_) {});
    if (!_urlFocusNode.hasFocus) {
      _urlFocusNode.requestFocus();
    }
    _urlController.selection = TextSelection(
      baseOffset: 0,
      extentOffset: _urlController.text.length,
    );
    SystemChannels.textInput.invokeMethod('TextInput.show').catchError((_) {});
  }

  void _syncNativeWebViewVisibility() {
    _engineChannel.invokeMethod('setWebViewVisible', {
      'visible': !_isHomePage && !_isTabsScreenOpen,
    });
  }

  Future<void> _activateNativeTab(BrowserTab tab) async {
    final effectivelyHome = tab.isHomePage || tab.url.isEmpty;
    try {
      await _engineChannel.invokeMethod('activateTab', {
        'tabId': tab.id,
        'url': tab.url,
        'isHomePage': effectivelyHome,
      });
    } catch (_) {}
  }

  Future<void> _loadBootstrapState() async {
    try {
      final raw = await _engineChannel.invokeMethod<Map>('getBootstrapState');
      if (raw == null || !mounted) return;
      final data = Map<String, dynamic>.from(raw);
      final settings = Map<String, dynamic>.from((data['settings'] as Map?) ?? {});
      final rawTabs = ((data['tabs'] as List?) ?? [])
          .map((e) => BrowserTab.fromMap(Map<String, dynamic>.from(e as Map)))
          .toList();
      final rawDomains = ((data['frequentDomains'] as List?) ?? [])
          .map((e) => FrequentDomainEntry.fromMap(Map<String, dynamic>.from(e as Map)))
          .toList();
      final savedActive = (data['activeTabIndex'] as num?)?.toInt() ?? 0;

      final loadedLang = (settings['language'] as String?) == 'tr' ? 'tr' : 'en';
      AetherI18n.setLanguage(loadedLang);

      setState(() {
        _language = loadedLang;
        _searchEngine = (settings['searchEngine'] as String?) ?? 'google';
        _clearTabsOnExit = settings['clearTabsOnExit'] == true;
        _autoCloseInactiveDays =
            (settings['autoCloseInactiveDays'] as num?)?.toInt() ?? 0;
        _clearHistoryOnExit = settings['clearHistoryOnExit'] == true;
        _strictShield = settings['strictShield'] != false;
        _blockApk = settings['blockApk'] != false;
        _downloadToVaultByDefault = settings['downloadToVaultByDefault'] == true;
        _strategyId = (settings['strategyId'] as String?) ?? _strategyId;
        _dohProviderId = (settings['dohProviderId'] as String?) ?? _dohProviderId;
        _frequentDomains = rawDomains;
        _bookmarks = ((data['bookmarks'] as List?) ?? [])
            .map((e) => Map<String, dynamic>.from(e as Map))
            .toList();

        if (rawTabs.isNotEmpty) {
          _tabs = rawTabs;
          _activeTabIndex = savedActive.clamp(0, _tabs.length - 1);
          final cur = _tabs[_activeTabIndex];
          _isHomePage = cur.isHomePage || cur.url.isEmpty;
          cur.isHomePage = _isHomePage;
          _lastKnownServerUrl = _isHomePage ? '' : cur.url;
          if (!_urlFocusNode.hasFocus) {
            _urlController.text = _isHomePage ? '' : cur.url;
          }
        }
        _bootstrapReady = true;
      });

      final cur = _tabs[_activeTabIndex];
      await _activateNativeTab(cur);
      _syncNativeWebViewVisibility();
    } catch (_) {
    } finally {
      if (mounted && !_bootstrapReady) {
        setState(() => _bootstrapReady = true);
      }
    }
  }

  Future<void> _persistTabsState() async {
    try {
      await _engineChannel.invokeMethod('saveTabsState', {
        'tabs': _tabs.where((t) => !t.id.startsWith('incognito_')).map((t) => t.toMap()).toList(),
        'activeTabIndex': _tabs.take(_activeTabIndex).where((t) => !t.id.startsWith('incognito_')).length,
      });
    } catch (_) {}
  }

  Future<void> _reloadBookmarks() async {
    try {
      final rows = await _engineChannel.invokeMethod<List>('getBookmarks');
      if (rows != null && mounted)
        setState(() => _bookmarks =
            rows.map((e) => Map<String, dynamic>.from(e as Map)).toList());
    } catch (_) {}
  }

  Future<void> _addBookmark({String? url, String? title}) async {
    final activeTab = _activeTabIndex < _tabs.length ? _tabs[_activeTabIndex] : null;
    final defaultUrl = url ??
        ((activeTab != null && !activeTab.isHomePage) ? activeTab.url : '');
    final defaultTitle = title ??
        ((activeTab != null && !activeTab.isHomePage) ? activeTab.title : '');
    final urlCtrl = TextEditingController(text: defaultUrl);
    final titleCtrl = TextEditingController(text: defaultTitle);
    String? errorText;

    final saved = await showDialog<bool>(
      context: context,
      barrierColor: Colors.black.withOpacity(0.75),
      builder: (dlgCtx) => StatefulBuilder(
        builder: (context, setDlgState) => AlertDialog(
          backgroundColor: AetherColors.consoleBg,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(AetherRadius.lg),
            side: const BorderSide(color: AetherColors.glassBorder),
          ),
          title: Text(
            tr('Add Quick Access', 'Hızlı Erişim Ekle'),
            style: const TextStyle(
              fontSize: 16,
              fontWeight: FontWeight.w700,
              color: AetherColors.alabasterText,
            ),
          ),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              TextField(
                controller: titleCtrl,
                style: const TextStyle(
                  fontSize: 14,
                  color: AetherColors.alabasterText,
                ),
                decoration: InputDecoration(
                  labelText: tr('Name', 'Ad'),
                  labelStyle: const TextStyle(color: AetherColors.mutedSlateText),
                  filled: true,
                  fillColor: AetherColors.graphiteSurface,
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(AetherRadius.md),
                    borderSide: const BorderSide(color: AetherColors.glassBorder),
                  ),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: urlCtrl,
                keyboardType: TextInputType.url,
                style: const TextStyle(
                  fontSize: 14,
                  color: AetherColors.alabasterText,
                ),
                decoration: InputDecoration(
                  labelText: 'URL',
                  hintText: 'https://...',
                  hintStyle: const TextStyle(color: AetherColors.subtleText),
                  labelStyle: const TextStyle(color: AetherColors.mutedSlateText),
                  filled: true,
                  fillColor: AetherColors.graphiteSurface,
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(AetherRadius.md),
                    borderSide: const BorderSide(color: AetherColors.glassBorder),
                  ),
                ),
              ),
              if (errorText != null) ...[
                const SizedBox(height: 8),
                Text(
                  errorText!,
                  style: const TextStyle(
                    fontSize: 12,
                    color: AetherColors.terracottaDanger,
                  ),
                ),
              ],
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(dlgCtx, false),
              child: Text(
                tr('Cancel', 'İptal'),
                style: const TextStyle(color: AetherColors.mutedSlateText),
              ),
            ),
            ElevatedButton(
              style: ElevatedButton.styleFrom(
                backgroundColor: AetherColors.primaryAction,
                foregroundColor: AetherColors.primaryActionInk,
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(AetherRadius.sm),
                ),
              ),
              onPressed: () {
                if (urlCtrl.text.trim().isEmpty) {
                  setDlgState(() => errorText =
                      tr('Please enter a valid URL.', 'Lütfen geçerli bir URL gir.'));
                  return;
                }
                Navigator.pop(dlgCtx, true);
              },
              child: Text(tr('Save', 'Kaydet')),
            ),
          ],
        ),
      ),
    );
    if (saved == true && urlCtrl.text.trim().isNotEmpty) {
      var bookmarkUrl = urlCtrl.text.trim();
      if (!bookmarkUrl.startsWith('http://') &&
          !bookmarkUrl.startsWith('https://')) {
        bookmarkUrl = 'https://$bookmarkUrl';
      }
      final raw = await _engineChannel.invokeMethod('saveBookmark', {
        'url': bookmarkUrl,
        'title': titleCtrl.text.trim(),
      });
      await _reloadBookmarks();
      final ok = raw is Map ? raw['ok'] == true : true;
      if (mounted) {
        _showCustomToast(
          ok
              ? tr('Saved to Popular Sites', 'Popüler Sitelere Eklendi')
              : tr('Invalid URL', 'Geçersiz URL'),
          ok
              ? (titleCtrl.text.trim().isNotEmpty
                  ? titleCtrl.text.trim()
                  : bookmarkUrl)
              : tr('Please enter a valid web address.',
                  'Lütfen geçerli bir web adresi gir.'),
          tone: ok ? ToastTone.shieldSuccess : ToastTone.securityWarning,
        );
      }
    }
    urlCtrl.dispose();
    titleCtrl.dispose();
  }

  Future<void> _manageBookmarks() async {
    await _reloadBookmarks();
    if (!mounted) return;
    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: AetherColors.consoleBg,
      barrierColor: Colors.black.withOpacity(0.75),
      shape: const RoundedRectangleBorder(
        borderRadius:
            BorderRadius.vertical(top: Radius.circular(AetherRadius.xl)),
      ),
      builder: (sheetCtx) => StatefulBuilder(
        builder: (context, refresh) => SafeArea(
          child: FractionallySizedBox(
            heightFactor: 0.72,
            child: Column(
              children: [
                const SizedBox(height: 10),
                Container(
                  width: 36,
                  height: 4,
                  decoration: BoxDecoration(
                    color: AetherColors.hairlineStrong,
                    borderRadius: BorderRadius.circular(2),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.fromLTRB(18, 14, 14, 10),
                  child: Row(
                    children: [
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              tr('Popular Sites', 'Popüler Siteler'),
                              style: const TextStyle(
                                fontSize: 16,
                                fontWeight: FontWeight.w700,
                                color: AetherColors.alabasterText,
                              ),
                            ),
                            const SizedBox(height: 2),
                            Text(
                              tr('Drag rows to reorder or remove',
                                  'Sıralamak için sürükle veya kaldır'),
                              style: const TextStyle(
                                fontSize: 11.5,
                                color: AetherColors.mutedSlateText,
                              ),
                            ),
                          ],
                        ),
                      ),
                      AetherPressable(
                        enableHaptics: true,
                        onTap: () async {
                          final rows = await _engineChannel
                              .invokeMethod<List>('resetDefaultBookmarks');
                          if (rows != null) {
                            _bookmarks = rows
                                .map((e) => Map<String, dynamic>.from(e as Map))
                                .toList();
                            refresh(() {});
                          }
                        },
                        child: Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 10,
                            vertical: 7,
                          ),
                          decoration: BoxDecoration(
                            color: AetherColors.graphiteSurface,
                            borderRadius:
                                BorderRadius.circular(AetherRadius.sm),
                            border: Border.all(color: AetherColors.glassBorder),
                          ),
                          child: Text(
                            tr('Defaults', 'Varsayılan'),
                            style: const TextStyle(
                              fontSize: 11.5,
                              fontWeight: FontWeight.w600,
                              color: AetherColors.mutedSlateText,
                            ),
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      AetherPressable(
                        enableHaptics: true,
                        onTap: () async {
                          Navigator.pop(sheetCtx);
                          await _addBookmark();
                        },
                        child: Container(
                          width: 34,
                          height: 34,
                          decoration: BoxDecoration(
                            color: AetherColors.primaryAction,
                            borderRadius:
                                BorderRadius.circular(AetherRadius.sm),
                          ),
                          child: const Icon(
                            Icons.add_rounded,
                            size: 18,
                            color: AetherColors.primaryActionInk,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
                const Divider(height: 1, color: AetherColors.glassBorder),
                Expanded(
                  child: _bookmarks.isEmpty
                      ? Center(
                          child: Text(
                            tr('No sites added yet.', 'Henüz site eklenmedi.'),
                            style: const TextStyle(
                              fontSize: 13,
                              color: AetherColors.mutedSlateText,
                            ),
                          ),
                        )
                      : ReorderableListView.builder(
                          padding: const EdgeInsets.fromLTRB(14, 10, 14, 18),
                          itemCount: _bookmarks.length,
                          proxyDecorator: (child, index, animation) =>
                              Material(
                            color: Colors.transparent,
                            elevation: 6,
                            child: child,
                          ),
                          onReorder: (oldIndex, newIndex) async {
                            if (newIndex > oldIndex) newIndex--;
                            final item = _bookmarks.removeAt(oldIndex);
                            _bookmarks.insert(newIndex, item);
                            refresh(() {});
                            await _engineChannel.invokeMethod('reorderBookmarks', {
                              'urls': _bookmarks.map((e) => e['url']).toList(),
                            });
                          },
                          itemBuilder: (context, index) {
                            final item = _bookmarks[index];
                            final url = (item['url'] as String?) ?? '';
                            final title = (item['title'] as String?) ?? '';
                            return Container(
                              key: ValueKey('bm_$url'),
                              margin: const EdgeInsets.only(bottom: 8),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 12,
                                vertical: 10,
                              ),
                              decoration: BoxDecoration(
                                color: AetherColors.graphiteSurface,
                                borderRadius:
                                    BorderRadius.circular(AetherRadius.md),
                                border:
                                    Border.all(color: AetherColors.glassBorder),
                              ),
                              child: Row(
                                children: [
                                  const Icon(
                                    Icons.drag_handle_rounded,
                                    size: 18,
                                    color: AetherColors.subtleText,
                                  ),
                                  const SizedBox(width: 10),
                                  Expanded(
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          title,
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: const TextStyle(
                                            fontSize: 13.5,
                                            fontWeight: FontWeight.w600,
                                            color: AetherColors.alabasterText,
                                          ),
                                        ),
                                        const SizedBox(height: 2),
                                        Text(
                                          url,
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: const TextStyle(
                                            fontFamily: 'monospace',
                                            fontSize: 11,
                                            color: AetherColors.mutedSlateText,
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(width: 8),
                                  AetherPressable(
                                    enableHaptics: true,
                                    onTap: () async {
                                      await _engineChannel.invokeMethod(
                                        'removeBookmark',
                                        {'url': url},
                                      );
                                      refresh(() => _bookmarks.removeAt(index));
                                    },
                                    child: Container(
                                      padding: const EdgeInsets.all(7),
                                      decoration: BoxDecoration(
                                        color: AetherColors.terracottaDangerSoft,
                                        borderRadius: BorderRadius.circular(
                                            AetherRadius.sm),
                                      ),
                                      child: const Icon(
                                        Icons.delete_outline_rounded,
                                        size: 16,
                                        color: AetherColors.terracottaDanger,
                                      ),
                                    ),
                                  ),
                                ],
                              ),
                            );
                          },
                        ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
    await _reloadBookmarks();
  }

  Future<void> _manageReadingList() async {
    try {
      final rows = await _engineChannel.invokeMethod<List>('getReadingList');
      _readingList =
          (rows ?? []).map((e) => Map<String, dynamic>.from(e as Map)).toList();
    } catch (_) {}
    if (!mounted) return;
    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: AetherColors.consoleBg,
      barrierColor: Colors.black.withOpacity(0.75),
      shape: const RoundedRectangleBorder(
        borderRadius:
            BorderRadius.vertical(top: Radius.circular(AetherRadius.xl)),
      ),
      builder: (sheetCtx) => StatefulBuilder(
        builder: (context, setSheetState) => SafeArea(
          child: FractionallySizedBox(
            heightFactor: 0.65,
            child: Column(
              children: [
                const SizedBox(height: 10),
                Container(
                  width: 36,
                  height: 4,
                  decoration: BoxDecoration(
                    color: AetherColors.hairlineStrong,
                    borderRadius: BorderRadius.circular(2),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.fromLTRB(18, 14, 18, 12),
                  child: Row(
                    mainAxisAlignment: MainAxisAlignment.spaceBetween,
                    children: [
                      Text(
                        tr('Reading List', 'Okuma Listesi'),
                        style: const TextStyle(
                          fontSize: 16,
                          fontWeight: FontWeight.w700,
                          color: AetherColors.alabasterText,
                        ),
                      ),
                      Text(
                        '${_readingList.length}',
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 12,
                          color: AetherColors.mutedSlateText,
                        ),
                      ),
                    ],
                  ),
                ),
                const Divider(height: 1, color: AetherColors.glassBorder),
                Expanded(
                  child: _readingList.isEmpty
                      ? Center(
                          child: Text(
                            tr('Your reading list is empty.',
                                'Okuma listen henüz boş.'),
                            style: const TextStyle(
                              fontSize: 13,
                              color: AetherColors.mutedSlateText,
                            ),
                          ),
                        )
                      : ListView.separated(
                          padding: const EdgeInsets.fromLTRB(14, 10, 14, 18),
                          itemCount: _readingList.length,
                          separatorBuilder: (_, __) => const SizedBox(height: 8),
                          itemBuilder: (context, i) {
                            final item = _readingList[i];
                            final url = (item['url'] as String?) ?? '';
                            final title = (item['title'] as String?) ?? '';
                            return AetherPressable(
                              enableHaptics: true,
                              onTap: () {
                                Navigator.pop(sheetCtx);
                                _navigateToUrl(url);
                              },
                              child: Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 13,
                                  vertical: 11,
                                ),
                                decoration: BoxDecoration(
                                  color: AetherColors.graphiteSurface,
                                  borderRadius:
                                      BorderRadius.circular(AetherRadius.md),
                                  border: Border.all(
                                      color: AetherColors.glassBorder),
                                ),
                                child: Row(
                                  children: [
                                    const Icon(
                                      Icons.bookmark_added_outlined,
                                      size: 18,
                                      color: AetherColors.sageProtected,
                                    ),
                                    const SizedBox(width: 11),
                                    Expanded(
                                      child: Column(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.start,
                                        children: [
                                          Text(
                                            title,
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: const TextStyle(
                                              fontSize: 13.5,
                                              fontWeight: FontWeight.w600,
                                              color: AetherColors.alabasterText,
                                            ),
                                          ),
                                          const SizedBox(height: 2),
                                          Text(
                                            url,
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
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
                                    const SizedBox(width: 8),
                                    AetherPressable(
                                      enableHaptics: true,
                                      onTap: () async {
                                        await _engineChannel.invokeMethod(
                                          'removeFromReadingList',
                                          {'url': url},
                                        );
                                        setSheetState(
                                            () => _readingList.removeAt(i));
                                        if (mounted) setState(() {});
                                      },
                                      child: Container(
                                        padding: const EdgeInsets.all(7),
                                        decoration: BoxDecoration(
                                          color:
                                              AetherColors.terracottaDangerSoft,
                                          borderRadius: BorderRadius.circular(
                                              AetherRadius.sm),
                                        ),
                                        child: const Icon(
                                          Icons.delete_outline_rounded,
                                          size: 16,
                                          color: AetherColors.terracottaDanger,
                                        ),
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            );
                          },
                        ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Future<void> _openBrowserTools() async {
    final bool onWebPage = !_isHomePage &&
        _activeTabIndex < _tabs.length &&
        _tabs[_activeTabIndex].url.isNotEmpty;

    final action = await showModalBottomSheet<String>(
      context: context,
      isScrollControlled: true,
      backgroundColor: AetherColors.consoleBg,
      barrierColor: Colors.black.withOpacity(0.75),
      shape: const RoundedRectangleBorder(
        borderRadius:
            BorderRadius.vertical(top: Radius.circular(AetherRadius.xl)),
      ),
      builder: (sheetCtx) => SafeArea(
        child: ConstrainedBox(
          constraints: BoxConstraints(
            maxHeight: MediaQuery.sizeOf(context).height * 0.78,
          ),
          child: SingleChildScrollView(
            physics: const BouncingScrollPhysics(),
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 20),
            child: Column(
              mainAxisSize: MainAxisSize.min,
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
                const SizedBox(height: 14),
                Text(
                  tr('Browser Tools', 'Tarayıcı Araçları'),
                  style: const TextStyle(
                    fontSize: 16,
                    fontWeight: FontWeight.w700,
                    color: AetherColors.alabasterText,
                  ),
                ),
                const SizedBox(height: 12),
                if (onWebPage) ...[
                  _buildToolSheetRow(
                    icon: Icons.search_rounded,
                    label: tr('Find in page', 'Sayfada bul'),
                    onTap: () => Navigator.pop(sheetCtx, 'find'),
                  ),
                  const SizedBox(height: 8),
                  _buildToolSheetRow(
                    icon: _desktopMode
                        ? Icons.phone_android_rounded
                        : Icons.desktop_windows_outlined,
                    label: _desktopMode
                        ? tr('Mobile site', 'Mobil site')
                        : tr('Desktop site', 'Masaüstü sitesi'),
                    isActive: _desktopMode,
                    onTap: () => Navigator.pop(sheetCtx, 'desktop'),
                  ),
                  const SizedBox(height: 8),
                  _buildToolSheetRow(
                    icon: Icons.chrome_reader_mode_outlined,
                    label: _readerMode
                        ? tr('Exit reader mode', 'Okuyucu modundan çık')
                        : tr('Reader mode', 'Okuyucu modu'),
                    isActive: _readerMode,
                    onTap: () => Navigator.pop(sheetCtx, 'reader'),
                  ),
                  const SizedBox(height: 8),
                  if (!_isIncognitoTab) ...[
                    _buildToolSheetRow(
                      icon: Icons.bookmark_add_outlined,
                      label: tr('Save to Popular sites', 'Popüler sitelere ekle'),
                      onTap: () => Navigator.pop(sheetCtx, 'bookmark'),
                    ),
                    const SizedBox(height: 8),
                    _buildToolSheetRow(
                      icon: Icons.menu_book_outlined,
                      label: tr('Save to reading list', 'Okuma listesine ekle'),
                      onTap: () => Navigator.pop(sheetCtx, 'reading'),
                    ),
                    const SizedBox(height: 8),
                  ],
                ],
                _buildToolSheetRow(
                  icon: Icons.visibility_off_outlined,
                  label: tr('New private tab', 'Yeni gizli sekme'),
                  isAccent: true,
                  onTap: () => Navigator.pop(sheetCtx, 'private'),
                ),
                const SizedBox(height: 8),
                _buildToolSheetRow(
                  icon: Icons.bookmarks_outlined,
                  label: tr('Open reading list', 'Okuma listesini aç'),
                  onTap: () => Navigator.pop(sheetCtx, 'reading_list'),
                ),
              ],
            ),
          ),
        ),
      ),
    );
    if (!mounted || action == null) return;
    if (action == 'find') {
      if (!onWebPage) return;
      setState(() {
        _isFindBarOpen = true;
        _findActiveMatch = 0;
        _findTotalMatches = 0;
      });
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _findFocusNode.requestFocus();
      });
    } else if (action == 'desktop') {
      if (!onWebPage) return;
      _desktopMode = !_desktopMode;
      if (_activeTabIndex < _tabs.length) {
        final id = _tabs[_activeTabIndex].id;
        if (_desktopMode) {
          _desktopTabIds.add(id);
        } else {
          _desktopTabIds.remove(id);
        }
      }
      await _engineChannel
          .invokeMethod('setDesktopMode', {'enabled': _desktopMode});
      setState(() {});
    } else if (action == 'reader') {
      if (!onWebPage) return;
      final res = await _engineChannel.invokeMethod<bool>('toggleReaderMode');
      final active = res == true;
      _readerMode = active;
      if (_activeTabIndex < _tabs.length) {
        final id = _tabs[_activeTabIndex].id;
        if (active) {
          _readerTabIds.add(id);
        } else {
          _readerTabIds.remove(id);
        }
      }
      if (mounted) setState(() {});
    } else if (action == 'bookmark') {
      await _addBookmark();
    } else if (action == 'reading') {
      if (!onWebPage || _activeTabIndex >= _tabs.length) return;
      final tab = _tabs[_activeTabIndex];
      final res = await _engineChannel.invokeMethod('saveToReadingList', {
        'url': tab.url,
        'title': tab.title,
      });
      final ok = res is Map ? res['ok'] == true : true;
      if (ok) {
        _showCustomToast(
          tr('Saved for later', 'Okumak için kaydedildi'),
          tab.title,
          tone: ToastTone.shieldSuccess,
        );
      }
    } else if (action == 'reading_list') {
      await _manageReadingList();
    } else if (action == 'private') {
      _addNewIncognitoTab();
    }
  }

  Widget _buildToolSheetRow({
    required IconData icon,
    required String label,
    required VoidCallback onTap,
    bool isActive = false,
    bool isAccent = false,
  }) {
    return AetherPressable(
      enableHaptics: true,
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 13),
        decoration: BoxDecoration(
          color: isActive
              ? AetherColors.sageProtectedSoft
              : AetherColors.graphiteSurface,
          borderRadius: BorderRadius.circular(AetherRadius.md),
          border: Border.all(
            color: (isActive || isAccent)
                ? AetherColors.sageProtected.withOpacity(0.45)
                : AetherColors.glassBorder,
          ),
        ),
        child: Row(
          children: [
            Icon(
              icon,
              size: 18,
              color: (isActive || isAccent)
                  ? AetherColors.sageProtected
                  : AetherColors.alabasterText,
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Text(
                label,
                style: const TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.w600,
                  color: AetherColors.alabasterText,
                ),
              ),
            ),
            Icon(
              isActive ? Icons.check_circle_rounded : Icons.chevron_right_rounded,
              size: 18,
              color: isActive
                  ? AetherColors.sageProtected
                  : AetherColors.subtleText,
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _addNewIncognitoTab() async {
    _debounceTimer?.cancel();
    _suggestionSeq++;
    bool supported = false;
    try {
      supported = await _engineChannel.invokeMethod<bool>('supportsPrivateTabs') == true;
    } catch (_) {}
    if (!mounted) return;
    if (!supported) {
      _showCustomToast(
        tr('Private tabs unavailable', 'Gizli sekme kullanılamıyor'),
        tr('Update Android System WebView to use isolated private tabs.',
            'Yalıtılmış gizli sekmeler için Android System WebView uygulamasını güncelleyin.'),
        tone: ToastTone.securityWarning,
      );
      return;
    }
    final tab = BrowserTab(
        id: 'incognito_${DateTime.now().millisecondsSinceEpoch}',
        url: '',
        title: tr('Private tab', 'Gizli sekme'),
        isHomePage: true);
    setState(() {
      _tabs.add(tab);
      _activeTabIndex = _tabs.length - 1;
      _isHomePage = true;
      _desktopMode = false;
      _readerMode = false;
      _isFindBarOpen = false;
      _findController.clear();
      _findActiveMatch = 0;
      _findTotalMatches = 0;
      _lastKnownServerUrl = '';
      _urlController.clear();
      _suggestions = [];
      _isTabsScreenOpen = false;
    });
    _activateNativeTab(tab);
    _syncNativeWebViewVisibility();
    _persistTabsState();
  }

  Future<void> _removeFrequentDomain(String host) async {
    try {
      final raw = await _engineChannel.invokeMethod<List>(
        'removeFrequentDomain',
        {'host': host},
      );
      if (raw != null && mounted) {
        setState(() {
          _frequentDomains = raw
              .map((e) => FrequentDomainEntry.fromMap(
                    Map<String, dynamic>.from(e as Map),
                  ))
              .toList();
        });
      }
    } catch (_) {}
  }

  @override
  void dispose() {
    _telemetryTimer?.cancel();
    _toastTimer?.cancel();
    _debounceTimer?.cancel();
    _bootstrapFallbackTimer?.cancel();
    _gestureHudTimer?.cancel();
    _doubleTapSeekTimer?.cancel();
    _pulseController.dispose();
    _urlController.dispose();
    _urlFocusNode.dispose();
    _findController.dispose();
    _findFocusNode.dispose();
    super.dispose();
  }

  Future<void> _pollEngineSnapshot() async {
    try {
      final raw = await _engineChannel.invokeMethod<Map>('getSnapshot');
      if (raw == null || !mounted) return;
      final map = Map<String, dynamic>.from(raw);

      final bool wasHome = _isHomePage;
      final bool wasCinema = _isCinemaModeActive;
      setState(() {
        _isRunning = map['isRunning'] == true;
        _listenPort = (map['listenPort'] as num?)?.toInt() ?? 0;
        _fragmentedCount = (map['fragmentedCount'] as num?)?.toInt() ?? 0;
        _blockedCount = (map['blockedCount'] as num?)?.toInt() ?? 0;
        _autoHealCount = (map['autoHealCount'] as num?)?.toInt() ?? 0;
        _cacheHitCount = (map['cacheHitCount'] as num?)?.toInt() ?? 0;
        _lastDnsDebug = (map['lastDnsDebug'] as String?) ??
            tr('DoH Ready', 'DoH Hazır');
        _strategyId = (map['strategyId'] as String?) ?? 'adaptive_sni';
        _dohProviderId = (map['dohProviderId'] as String?) ?? 'cloudflare';
        _isSystemVpnActive = map['isSystemVpnActive'] == true;
        _strictShield = map['strictShield'] != false;
        _blockApk = map['blockApk'] != false;
        _usedHeapMb = (map['usedHeapMb'] as num?)?.toInt() ?? 24;
        _progress = (map['progress'] as num?)?.toInt() ?? 100;
        final curActiveId = _activeTabIndex < _tabs.length ? _tabs[_activeTabIndex].id : '';
        if (map['isDesktopModeActive'] is bool) {
          final dm = map['isDesktopModeActive'] == true;
          _desktopMode = dm;
          if (curActiveId.isNotEmpty) {
            if (dm) _desktopTabIds.add(curActiveId);
            else _desktopTabIds.remove(curActiveId);
          }
        }
        if (map['isReaderModeActive'] is bool) {
          final rm = map['isReaderModeActive'] == true;
          _readerMode = rm;
          if (curActiveId.isNotEmpty) {
            if (rm) _readerTabIds.add(curActiveId);
            else _readerTabIds.remove(curActiveId);
          }
        }

        // Sync Active Video (Only true playing videos with dimensions & duration)
        final newActive = map['activeVideo'] != null
            ? Map<String, dynamic>.from(map['activeVideo'] as Map)
            : null;
        if (newActive != null &&
            _activeVideo != null &&
            newActive['id'] != _activeVideo!['id']) {
          _dismissedMediaForCurrentPage = false;
        }
        _activeVideo = newActive;

        if (_isCinemaModeActive &&
            (map['isCinemaModeActive'] == false || newActive == null)) {
          _isCinemaModeActive = false;
          _draggingSeekSec = null;
          _tempHoldSpeed = null;
        } else if (!_isCinemaModeActive &&
            map['isCinemaModeActive'] == true &&
            newActive != null &&
            !_isHomePage &&
            !_isTabsScreenOpen) {
          _isCinemaModeActive = true;
          _cinemaHudVisible = true;
          _baseCinemaSpeed =
              (newActive['playbackRate'] as num?)?.toDouble() ?? 1.0;
          SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
        }

        // Sync URL & Active Tab metadata ONLY if native engine matches active Flutter tab ID & isn't a home page
        final serverTabId = (map['activeTabId'] as String?) ?? '';
        final serverUrl = (map['currentUrl'] as String?) ?? '';
        final serverTitle = (map['currentTitle'] as String?) ?? '';
        final curTab = _activeTabIndex < _tabs.length ? _tabs[_activeTabIndex] : null;
        bool tabsChanged = false;
        if (curTab != null &&
            serverTabId == curTab.id &&
            !curTab.isHomePage &&
            serverUrl.isNotEmpty &&
            serverUrl != _lastKnownServerUrl) {
          _lastKnownServerUrl = serverUrl;
          _dismissedMediaForCurrentPage = false;
          _isHomePage = false;
          if (_isCinemaModeActive) {
            _isCinemaModeActive = false;
          }
          if (!_urlFocusNode.hasFocus) {
            _urlController.text = serverUrl;
          }
          curTab.url = serverUrl;
          curTab.isHomePage = false;
          curTab.lastAccessedMs = DateTime.now().millisecondsSinceEpoch;
          tabsChanged = true;
        }
        if (curTab != null &&
            serverTabId == curTab.id &&
            !curTab.isHomePage &&
            serverTitle.isNotEmpty &&
            serverTitle != 'Yükleniyor...' &&
            serverTitle != 'Loading...' &&
            curTab.title != serverTitle) {
          curTab.title = serverTitle;
          tabsChanged = true;
        }
        if (tabsChanged) {
          _persistTabsState();
        }

        if (map['toastEvent'] is Map) {
          final te = Map<String, dynamic>.from(map['toastEvent'] as Map);
          final isWarn = te['isWarning'] == true;
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (mounted) {
              _showCustomToast(
                (te['title'] as String?) ?? tr('Notification', 'Bildirim'),
                (te['subtitle'] as String?) ?? '',
                tone: isWarn
                    ? ToastTone.securityWarning
                    : ToastTone.downloadInfo,
              );
            }
          });
        }

        _streams = ((map['streams'] as List?) ?? [])
            .map((e) => Map<String, dynamic>.from(e as Map))
            .toList();
        _downloads = ((map['downloads'] as List?) ?? [])
            .map((e) => Map<String, dynamic>.from(e as Map))
            .toList();
        _auditEvents = ((map['auditEvents'] as List?) ?? [])
            .map((e) => Map<String, dynamic>.from(e as Map))
            .toList();
        if (map['frequentDomains'] is List) {
          _frequentDomains = (map['frequentDomains'] as List)
              .map((e) => FrequentDomainEntry.fromMap(
                    Map<String, dynamic>.from(e as Map),
                  ))
              .toList();
        }
      });
      if (wasHome != _isHomePage) {
        _syncNativeWebViewVisibility();
      }
      if (wasCinema && !_isCinemaModeActive) {
        SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
      }
    } catch (_) {}
  }

  void _showCustomToast(
    String title,
    String subtitle, {
    ToastTone tone = ToastTone.shieldSuccess,
  }) {
    _toastTimer?.cancel();
    setState(() {
      _activeToast = AetherToastMessage(
        title: title,
        subtitle: subtitle,
        tone: tone,
      );
    });
    _toastTimer = Timer(const Duration(milliseconds: 3500), () {
      if (mounted) {
        setState(() => _activeToast = null);
      }
    });
  }

  void _goToHomePage() {
    _urlFocusNode.unfocus();
    FocusScope.of(context).unfocus();
    if (_isCinemaModeActive) {
      _exitCinemaMode();
    }
    if (_isFindBarOpen) {
      _closeFindBar();
    }
    setState(() {
      _isHomePage = true;
      _readerMode = false;
      _urlController.clear();
      _lastKnownServerUrl = '';
      _suggestions = [];
      if (_activeTabIndex < _tabs.length) {
        _readerTabIds.remove(_tabs[_activeTabIndex].id);
        _tabs[_activeTabIndex].isHomePage = true;
        _tabs[_activeTabIndex].url = '';
        _tabs[_activeTabIndex].title = tr('New Tab', 'Yeni Sekme');
        _tabs[_activeTabIndex].lastAccessedMs =
            DateTime.now().millisecondsSinceEpoch;
      }
    });
    if (_activeTabIndex < _tabs.length) {
      _activateNativeTab(_tabs[_activeTabIndex]);
    }
    _syncNativeWebViewVisibility();
    _persistTabsState();
  }

  void _onSearchQueryChanged(String query) {
    _debounceTimer?.cancel();
    final trimmed = query.trim();
    if (_isIncognitoTab || trimmed.isEmpty ||
        trimmed.startsWith('http://') ||
        trimmed.startsWith('https://')) {
      _suggestionSeq++;
      if (_suggestions.isNotEmpty) {
        setState(() => _suggestions = []);
      }
      return;
    }

    final cacheKey = trimmed.toLowerCase();
    final exactCached = _suggestionCache[cacheKey];
    if (exactCached != null) {
      setState(() => _suggestions = exactCached);
      return;
    }

    // Immediate prefix prediction from recent queries so fast typists see instant feedback
    if (cacheKey.length >= 2) {
      for (int cut = cacheKey.length - 1; cut >= 1; cut--) {
        final parent = _suggestionCache[cacheKey.substring(0, cut)];
        if (parent != null && parent.isNotEmpty) {
          final filtered = parent
              .where((s) => s.toLowerCase().contains(cacheKey))
              .toList();
          if (filtered.isNotEmpty) {
            setState(() => _suggestions = filtered);
            break;
          }
        }
      }
    }

    final seq = ++_suggestionSeq;
    final elapsedMs = DateTime.now().difference(_lastSuggestFetch).inMilliseconds;
    final delayMs = (elapsedMs >= 110 && trimmed.length >= 2) ? 0 : 55;

    _debounceTimer = Timer(Duration(milliseconds: delayMs), () async {
      _lastSuggestFetch = DateTime.now();
      try {
        final res = await _engineChannel.invokeMethod<List>(
          'fetchSuggestions',
          {'query': trimmed},
        );
        if (seq != _suggestionSeq || !mounted || _isIncognitoTab || !_urlFocusNode.hasFocus) {
          return;
        }
        if (res != null) {
          final list = res.map((e) => e.toString()).toList();
          if (_suggestionCache.length >= 60) {
            _suggestionCache.remove(_suggestionCache.keys.first);
          }
          _suggestionCache[cacheKey] = list;
          setState(() {
            _suggestions = list;
          });
        }
      } catch (_) {}
    });
  }

  Future<void> _navigateToUrl(String rawUrl) async {
    _urlFocusNode.unfocus();
    FocusScope.of(context).unfocus();
    final target = rawUrl.trim();
    if (target.isEmpty) return;

    if (_isCinemaModeActive) {
      await _exitCinemaMode();
    }
    if (_isFindBarOpen) {
      _closeFindBar();
    }

    setState(() {
      _isHomePage = false;
      _suggestions = [];
      _dismissedMediaForCurrentPage = false;
      _activeVideo = null;
      if (_activeTabIndex < _tabs.length) {
        _tabs[_activeTabIndex].isHomePage = false;
      }
    });
    _syncNativeWebViewVisibility();

    final activeTab = _activeTabIndex < _tabs.length ? _tabs[_activeTabIndex] : null;
    if (activeTab != null && _readerTabIds.remove(activeTab.id)) {
      _readerMode = false;
    }
    try {
      final normalized = await _engineChannel.invokeMethod<String>(
        'loadUrl',
        {
          'url': target,
          if (activeTab != null) 'tabId': activeTab.id,
        },
      );
      if (normalized != null && mounted) {
        setState(() {
          _isHomePage = false;
          _lastKnownServerUrl = normalized;
          _urlController.text = normalized;
          if (_activeTabIndex < _tabs.length) {
            _tabs[_activeTabIndex].url = normalized;
            _tabs[_activeTabIndex].isHomePage = false;
            _tabs[_activeTabIndex].lastAccessedMs =
                DateTime.now().millisecondsSinceEpoch;
          }
        });
        await _persistTabsState();
      }
      await _pollEngineSnapshot();
    } catch (_) {}
  }

  void _addNewTab([String? url]) {
    final targetUrl = url;
    final isHome = targetUrl == null || targetUrl.isEmpty;
    final newTab = BrowserTab(
      id: 'tab_${DateTime.now().millisecondsSinceEpoch}',
      url: targetUrl ?? '',
      title: isHome
          ? tr('New Tab', 'Yeni Sekme')
          : tr('Loading...', 'Yükleniyor...'),
      isHomePage: isHome,
    );
    setState(() {
      _tabs.add(newTab);
      _activeTabIndex = _tabs.length - 1;
      _desktopMode = false;
      _readerMode = false;
      _isFindBarOpen = false;
      _findController.clear();
      _findActiveMatch = 0;
      _findTotalMatches = 0;
      _dismissedMediaForCurrentPage = false;
      _isHomePage = isHome;
      _lastKnownServerUrl = isHome ? '' : (targetUrl);
      _urlController.text = targetUrl ?? '';
      _isTabsScreenOpen = false;
      _suggestions = [];
    });
    _activateNativeTab(newTab);
    _syncNativeWebViewVisibility();
    _persistTabsState();
    if (!isHome) {
      _navigateToUrl(targetUrl);
    }
  }

  Future<void> _addNewTabInBackground(String rawUrl) async {
    final targetUrl = rawUrl.trim();
    if (targetUrl.isEmpty) return;
    final newTab = BrowserTab(
      id: 'tab_${DateTime.now().millisecondsSinceEpoch}_bg',
      url: targetUrl,
      title: tr('Loading...', 'Yükleniyor...'),
      isHomePage: false,
    );
    setState(() {
      _tabs.add(newTab);
    });
    _persistTabsState();
    try {
      final normalized = await _engineChannel.invokeMethod<String>(
        'openBackgroundTab',
        {'tabId': newTab.id, 'url': targetUrl},
      );
      if (normalized != null && normalized.isNotEmpty && mounted) {
        setState(() {
          newTab.url = normalized;
        });
        _persistTabsState();
      }
    } catch (_) {}
    _showCustomToast(
      tr('Opened in Background', 'Arka Planda Açıldı'),
      tr('New tab loading in background (${_tabs.length} tabs).',
          'Yeni sekme arka planda yükleniyor (${_tabs.length} sekme).'),
      tone: ToastTone.downloadInfo,
    );
  }

  void _switchTab(int index, {bool closeTabsGrid = false}) {
    if (index < 0 || index >= _tabs.length) return;
    final tab = _tabs[index];
    tab.lastAccessedMs = DateTime.now().millisecondsSinceEpoch;
    final nextHome = tab.isHomePage || tab.url.isEmpty;
    tab.isHomePage = nextHome;
    if (_isFindBarOpen) {
      _closeFindBar();
    }
    setState(() {
      _activeTabIndex = index;
      _desktopMode = _desktopTabIds.contains(tab.id);
      _readerMode = _readerTabIds.contains(tab.id);
      if (closeTabsGrid) {
        _isTabsScreenOpen = false;
      }
      _dismissedMediaForCurrentPage = false;
      _activeVideo = null;
      _isHomePage = nextHome;
      _lastKnownServerUrl = nextHome ? '' : tab.url;
      _urlController.text = nextHome ? '' : tab.url;
      _suggestions = [];
    });
    _activateNativeTab(tab);
    _syncNativeWebViewVisibility();
    _persistTabsState();
  }

  void _selectTabFromGrid(int index) {
    _switchTab(index, closeTabsGrid: true);
  }

  void _closeTab(int index) {
    if (_isFindBarOpen) {
      _closeFindBar();
    }
    if (_tabs.length <= 1) {
      final oldId = _tabs[0].id;
      _tabPreviews.remove(oldId);
      _engineChannel.invokeMethod('closeTab', {'tabId': oldId});
      final fresh = BrowserTab(
        id: 'tab_${DateTime.now().millisecondsSinceEpoch}',
        url: '',
        title: tr('New Tab', 'Yeni Sekme'),
        isHomePage: true,
      );
      setState(() {
        _tabs[0] = fresh;
        _activeTabIndex = 0;
        _desktopTabIds.remove(oldId);
        _readerTabIds.remove(oldId);
        _desktopMode = false;
        _readerMode = false;
        _isHomePage = true;
        _lastKnownServerUrl = '';
        _dismissedMediaForCurrentPage = false;
        _urlController.clear();
        _suggestions = [];
      });
      _activateNativeTab(fresh);
      _syncNativeWebViewVisibility();
      _persistTabsState();
      return;
    }

    final removed = _tabs[index];
    _desktopTabIds.remove(removed.id);
    _readerTabIds.remove(removed.id);
    _tabPreviews.remove(removed.id);
    _engineChannel.invokeMethod('closeTab', {'tabId': removed.id});

    setState(() {
      _tabs.removeAt(index);
      _syncActiveTabAfterListChange(index);
    });
    _activateNativeTab(_tabs[_activeTabIndex]);
    _syncNativeWebViewVisibility();
    _persistTabsState();
  }

  void _syncActiveTabAfterListChange(int? removedIndex) {
    if (_tabs.isEmpty) {
      _tabs = [
        BrowserTab(
          id: 'tab_${DateTime.now().millisecondsSinceEpoch}',
          url: '',
          title: tr('New Tab', 'Yeni Sekme'),
          isHomePage: true,
        ),
      ];
      _activeTabIndex = 0;
    } else if (_activeTabIndex >= _tabs.length) {
      _activeTabIndex = _tabs.length - 1;
    } else if (removedIndex != null && _activeTabIndex > removedIndex) {
      _activeTabIndex--;
    }
    final cur = _tabs[_activeTabIndex];
    _desktopMode = _desktopTabIds.contains(cur.id);
    _readerMode = _readerTabIds.contains(cur.id);
    cur.lastAccessedMs = DateTime.now().millisecondsSinceEpoch;
    _isHomePage = cur.isHomePage || cur.url.isEmpty;
    _lastKnownServerUrl = _isHomePage ? '' : cur.url;
    _dismissedMediaForCurrentPage = false;
    _urlController.text = _isHomePage ? '' : cur.url;
    _suggestions = [];
  }

  void _closeTabGroup({required bool incognitoOnly}) {
    if (_isFindBarOpen) {
      _closeFindBar();
    }
    final matching = _tabs
        .where((t) => incognitoOnly == t.id.startsWith('incognito_'))
        .toList();
    if (matching.isEmpty) return;

    final prevActiveId = _tabs[_activeTabIndex].id;
    final activeWasRemoved = matching.any((t) => t.id == prevActiveId);
    for (final t in matching) {
      _tabPreviews.remove(t.id);
      _desktopTabIds.remove(t.id);
      _readerTabIds.remove(t.id);
      _engineChannel.invokeMethod('closeTab', {'tabId': t.id});
    }

    final remaining = _tabs
        .where((t) => incognitoOnly != t.id.startsWith('incognito_'))
        .toList();
    final freshNormal = !incognitoOnly
        ? BrowserTab(
            id: 'tab_${DateTime.now().millisecondsSinceEpoch}',
            url: '',
            title: tr('New Tab', 'Yeni Sekme'),
            isHomePage: true,
          )
        : null;

    setState(() {
      _tabs = remaining;
      if (freshNormal != null) {
        _tabs.insert(0, freshNormal);
      }
      if (!activeWasRemoved) {
        final keptIdx = _tabs.indexWhere((t) => t.id == prevActiveId);
        _activeTabIndex = keptIdx >= 0 ? keptIdx : 0;
      } else {
        _activeTabIndex = 0;
      }
      _syncActiveTabAfterListChange(null);
      if (!incognitoOnly) {
        _isTabsScreenOpen = false;
      }
    });
    _activateNativeTab(_tabs[_activeTabIndex]);
    _syncNativeWebViewVisibility();
    _persistTabsState();
    if (incognitoOnly) {
      _showCustomToast(
        tr('Private Tabs Cleared', 'Gizli Sekmeler Kapatıldı'),
        tr(
          'Private session data and temporary cookies have been wiped.',
          'Gizli sekme verileri ve geçici çerezler temizlendi.',
        ),
        tone: ToastTone.shieldSuccess,
      );
    }
  }

  void _closeAllNormalTabs() => _closeTabGroup(incognitoOnly: false);

  void _closeAllPrivateTabs() => _closeTabGroup(incognitoOnly: true);

  void _openTabsScreen() {
    _urlFocusNode.unfocus();
    if (_isCinemaModeActive) {
      _exitCinemaMode();
    }
    setState(() {
      _isTabsScreenOpen = true;
    });
    _syncNativeWebViewVisibility();
    Future.microtask(() async {
      try {
        final raw = await _engineChannel.invokeMethod<Map>('getTabPreviews');
        if (raw != null && mounted) {
          setState(() {
            _tabPreviews = raw.map(
              (k, v) => MapEntry(k.toString(), v.toString()),
            );
          });
        }
      } catch (_) {}
    });
  }

  void _closeTabsScreen() {
    setState(() {
      _isTabsScreenOpen = false;
    });
    _syncNativeWebViewVisibility();
  }

  Future<void> _enterCinemaMode() async {
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
    try {
      final currentRate =
          (_activeVideo?['playbackRate'] as num?)?.toDouble() ?? 1.0;
      final res = await _engineChannel.invokeMethod<Map>('enterCinemaMode');
      if (!mounted) return;
      setState(() {
        _isCinemaModeActive = true;
        _cinemaHudVisible = true;
        _baseCinemaSpeed = currentRate;
        _tempHoldSpeed = null;
        if (res != null) {
          _cinemaVolume =
              ((res['volume'] as num?)?.toDouble() ?? 0.65).clamp(0.0, 1.0);
          _cinemaBrightness =
              ((res['brightness'] as num?)?.toDouble() ?? 0.65).clamp(0.02, 1.0);
        }
      });
    } catch (_) {
      if (mounted) {
        setState(() {
          _isCinemaModeActive = true;
          _cinemaHudVisible = true;
        });
      }
    }
  }

  Future<void> _exitCinemaMode() async {
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
    try {
      if (_tempHoldSpeed != null) {
        await _sendPlayerCommand('setSpeed', _baseCinemaSpeed.toString());
      }
      await _engineChannel.invokeMethod('exitCinemaMode');
    } catch (_) {}
    if (mounted) {
      setState(() {
        _isCinemaModeActive = false;
        _draggingSeekSec = null;
        _tempHoldSpeed = null;
        _activeVerticalGesture = null;
        _doubleTapSeekDeltaSec = 0;
      });
    }
  }

  void _handleCinemaDoubleTap(double screenWidth) {
    final isLeft = _lastDoubleTapDownPos.dx < screenWidth * 0.5;
    final step = isLeft ? -10 : 10;
    _sendPlayerCommand('seekRelative', step.toString());

    _doubleTapSeekTimer?.cancel();
    setState(() {
      if ((_doubleTapSeekDeltaSec < 0 && step < 0) ||
          (_doubleTapSeekDeltaSec > 0 && step > 0)) {
        _doubleTapSeekDeltaSec += step;
      } else {
        _doubleTapSeekDeltaSec = step;
      }
    });
    _doubleTapSeekTimer = Timer(const Duration(milliseconds: 680), () {
      if (mounted) {
        setState(() => _doubleTapSeekDeltaSec = 0);
      }
    });
  }

  Future<void> _sendPlayerCommand(String cmd, [String value = '0']) async {
    try {
      await _engineChannel.invokeMethod('playerCommand', {
        'cmd': cmd,
        'value': value,
      });
      await _pollEngineSnapshot();
    } catch (_) {}
  }

  String _formatDurationClock(double seconds) {
    if (seconds <= 0 || seconds.isNaN || seconds.isInfinite) return '00:00';
    final total = seconds.toInt();
    final hrs = total ~/ 3600;
    final mins = (total % 3600) ~/ 60;
    final secs = total % 60;
    if (hrs > 0) {
      return '${hrs.toString().padLeft(2, '0')}:${mins.toString().padLeft(2, '0')}:${secs.toString().padLeft(2, '0')}';
    }
    return '${mins.toString().padLeft(2, '0')}:${secs.toString().padLeft(2, '0')}';
  }

  Future<void> _triggerStreamDownload(
    String streamId, {
    String? variantUrl,
    int maxBytesLimit = 0,
    String? customLabel,
    bool? saveToVault,
  }) async {
    try {
      final res = await _engineChannel.invokeMethod<Map>(
        'downloadStream',
        {
          'id': streamId,
          'variantUrl': variantUrl,
          'maxBytesLimit': maxBytesLimit,
          'customLabel': customLabel,
          'saveToVault':
              _isIncognitoTab ? true : (saveToVault ?? _downloadToVaultByDefault),
        },
      );
      await _pollEngineSnapshot();
      if (res != null) {
        final msg = (res['message'] as String?) ??
            tr('Download started', 'İndirme başlatıldı');
        final isWarn = res['isWarning'] == true;
        _showCustomToast(
          isWarn
              ? tr('Security Shield Warning', 'Güvenlik Kalkanı Uyarısı')
              : tr('Download Started', 'İndirme Başlatıldı'),
          msg,
          tone: isWarn ? ToastTone.securityWarning : ToastTone.downloadInfo,
        );
      }
    } catch (_) {}
  }

  Future<void> _toggleSystemVpn(bool val) async {
    try {
      await _engineChannel.invokeMethod('toggleSystemVpn', {'enable': val});
      await _pollEngineSnapshot();
      _showCustomToast(
        val
            ? tr('Device-wide tunnel enabled', 'Sistem geneli VPN açıldı')
            : tr('Device-wide tunnel disabled', 'Sistem geneli VPN kapatıldı'),
        val
            ? tr('Chrome, Discord & all apps protected locally with DoH + SNI.',
                'Chrome, Discord ve tüm uygulamalar DoH + SNI ile korunuyor.')
            : tr('Device-wide tunnel stopped.', 'Sistem geneli tünel durduruldu.'),
        tone: val ? ToastTone.shieldSuccess : ToastTone.securityWarning,
      );
    } catch (_) {}
  }

  Future<void> _updateRetentionSettings({
    bool? clearTabsOnExit,
    int? autoCloseInactiveDays,
    bool? clearHistoryOnExit,
    bool? downloadToVaultByDefault,
  }) async {
    final updates = <String, dynamic>{};
    if (clearTabsOnExit != null) {
      _clearTabsOnExit = clearTabsOnExit;
      updates['clearTabsOnExit'] = clearTabsOnExit;
    }
    if (autoCloseInactiveDays != null) {
      _autoCloseInactiveDays = autoCloseInactiveDays;
      updates['autoCloseInactiveDays'] = autoCloseInactiveDays;
    }
    if (clearHistoryOnExit != null) {
      _clearHistoryOnExit = clearHistoryOnExit;
      updates['clearHistoryOnExit'] = clearHistoryOnExit;
    }
    if (downloadToVaultByDefault != null) {
      _downloadToVaultByDefault = downloadToVaultByDefault;
      updates['downloadToVaultByDefault'] = downloadToVaultByDefault;
    }
    if (mounted) setState(() {});
    await _engineChannel.invokeMethod('updateSettings', updates);
  }

  void _openSettingsScreen() {
    _urlFocusNode.unfocus();
    Navigator.of(context).push(
      AetherScreenRoute(
        page: AetherSettingsScreen(
          isRunning: _isRunning,
          listenPort: _listenPort,
          fragmentedCount: _fragmentedCount,
          blockedCount: _blockedCount,
          autoHealCount: _autoHealCount,
          cacheHitCount: _cacheHitCount,
          lastDnsDebug: _lastDnsDebug,
          usedHeapMb: _usedHeapMb,
          strategyId: _strategyId,
          dohProviderId: _dohProviderId,
          isSystemVpnActive: _isSystemVpnActive,
          strictShield: _strictShield,
          blockApk: _blockApk,
          searchEngine: _searchEngine,
          clearTabsOnExit: _clearTabsOnExit,
          autoCloseInactiveDays: _autoCloseInactiveDays,
          clearHistoryOnExit: _clearHistoryOnExit,
          downloadToVaultByDefault: _downloadToVaultByDefault,
          language: _language,
          auditEvents: _auditEvents,
          onToggleSystemVpn: _toggleSystemVpn,
          onSelectStrategy: (id, label) async {
            await _engineChannel.invokeMethod('setStrategy', {'id': id});
            await _pollEngineSnapshot();
          },
          onSelectDoh: (id, label) async {
            await _engineChannel.invokeMethod('setDohProvider', {'id': id});
            await _pollEngineSnapshot();
          },
          onSelectSearchEngine: (engine) async {
            setState(() => _searchEngine = engine);
            await _engineChannel.invokeMethod('setSearchEngine', {'engine': engine});
          },
          onSelectLanguage: (lang) async {
            final normalized = lang == 'tr' ? 'tr' : 'en';
            AetherI18n.setLanguage(normalized);
            setState(() => _language = normalized);
            await _engineChannel.invokeMethod('setLanguage', {'language': normalized});
          },
          onUpdateRetentionSettings: _updateRetentionSettings,
          onUpdateSecurityFlags: (strict, blockApk) async {
            await _engineChannel.invokeMethod('setSecurityFlags', {
              'strictShield': strict,
              'blockApk': blockApk,
            });
            await _pollEngineSnapshot();
          },
          onClearBrowserData: () async {
            await _engineChannel.invokeMethod('clearBrowserData');
            setState(() => _frequentDomains = []);
            await _pollEngineSnapshot();
          },
          onTrimRam: () async {
            await _engineChannel.invokeMethod('trimRam');
            await _pollEngineSnapshot();
          },
        ),
      ),
    );
  }

  void _openDownloadsScreen() {
    _urlFocusNode.unfocus();
    Navigator.of(context).push(
      AetherScreenRoute(
        page: AetherDownloadsScreen(
          initialDownloads: _downloads,
          initialStreams: _streams,
          initialDownloadToVault: _downloadToVaultByDefault,
          onToggleDownloadToVault: (val) => _updateRetentionSettings(
            downloadToVaultByDefault: val,
          ),
          onDownloadStream: (streamId, saveToVault) => _triggerStreamDownload(
            streamId,
            saveToVault: saveToVault,
          ),
          onOpenQualitySelector: (stream) {
            _openDownloadMbSelectorSheet(stream);
          },
        ),
      ),
    );
  }

  void _openDownloadMbSelectorSheet(Map<String, dynamic> video) {
    final title =
        (video['title'] as String?) ?? tr('Playing Video', 'Oynatılan Video');
    final badge = (video['badge'] as String?) ?? 'MP4 Video';
    final quality = (video['quality'] as String?) ?? '720p HD';
    final durSec = (video['durationSec'] as num?)?.toDouble() ?? 0.0;
    final exactMb = (video['exactSizeMb'] as num?)?.toDouble() ?? 0.0;
    final rawVariants = (video['variants'] as List?) ?? [];
    final variants = rawVariants
        .map((e) => Map<String, dynamic>.from(e as Map))
        .toList();

    final baseMb = exactMb > 0.2
        ? exactMb
        : (durSec > 0 ? ((durSec * 0.22).clamp(1.2, 450.0)) : 28.0);

    // Only show real detected/verified stream options without fabricating non-existent URLs
    final List<Map<String, dynamic>> displayOptions = variants.isNotEmpty
        ? variants
        : [
            {
              'label': '$quality (${tr('Original', 'Orijinal')})',
              'resolution': quality,
              'url': video['url'],
              'estimatedMb': double.parse(baseMb.toStringAsFixed(1)),
            },
          ];

    // Pre-select 720p HD if multi-variant, or index 0
    int selectedIdx = displayOptions.indexWhere(
      (opt) => (opt['label'] as String? ?? '').contains('720'),
    );
    if (selectedIdx < 0) selectedIdx = 0;
    final bool forceVault = _isIncognitoTab;
    bool saveToVault = forceVault || _downloadToVaultByDefault;

    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      backgroundColor: AetherColors.consoleBg,
      barrierColor: Colors.black.withOpacity(0.78),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(AetherRadius.xl)),
      ),
      builder: (ctx) {
        return StatefulBuilder(
          builder: (context, setSheetState) {
            final currentOpt = displayOptions[selectedIdx];
            final chosenLabel =
                (currentOpt['label'] as String?) ?? '720p HD';
            final chosenMb =
                (currentOpt['estimatedMb'] as num?)?.toDouble() ?? baseMb;

            return FractionallySizedBox(
              heightFactor: 0.68,
              child: Padding(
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

                    // Header
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                tr('Choose video quality', 'Video kalitesi seç'),
                                style: const TextStyle(
                                  fontSize: 16,
                                  fontWeight: FontWeight.w600,
                                  color: AetherColors.alabasterText,
                                ),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                tr('Select resolution to download',
                                    'İndirmek istediğin çözünürlüğü belirle'),
                                style: const TextStyle(
                                  fontSize: 12,
                                  color: AetherColors.mutedSlateText,
                                ),
                              ),
                            ],
                          ),
                        ),
                        AetherPressable(
                          onTap: () => Navigator.of(ctx).pop(),
                          child: Container(
                            width: 34,
                            height: 34,
                            decoration: BoxDecoration(
                              color: AetherColors.graphiteSurface,
                              shape: BoxShape.circle,
                              border: Border.all(color: AetherColors.glassBorder),
                            ),
                            child: const Icon(
                              Icons.close_rounded,
                              size: 16,
                              color: AetherColors.mutedSlateText,
                            ),
                          ),
                        ),
                      ],
                    ),

                    const SizedBox(height: 14),

                    // Video Info Card
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.all(13),
                      decoration: BoxDecoration(
                        color: AetherColors.graphiteSurface,
                        borderRadius: BorderRadius.circular(AetherRadius.md),
                        border: Border.all(color: AetherColors.glassBorder),
                      ),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(
                              fontSize: 13.5,
                              fontWeight: FontWeight.w600,
                              color: AetherColors.alabasterText,
                            ),
                          ),
                          const SizedBox(height: 6),
                          Wrap(
                            spacing: 6,
                            runSpacing: 6,
                            children: [
                              _buildMetaPill(badge, AetherColors.alabasterText),
                              _buildMetaPill(
                                tr('Source: $quality', 'Kaynak: $quality'),
                                AetherColors.sageProtected,
                              ),
                              if (durSec > 0)
                                _buildMetaPill(
                                  tr('Duration: ${_formatDurationClock(durSec)}',
                                      'Süre: ${_formatDurationClock(durSec)}'),
                                  AetherColors.mutedSlateText,
                                ),
                            ],
                          ),
                        ],
                      ),
                    ),

                    const SizedBox(height: 16),

                    Text(
                      tr('Resolution & estimated size',
                          'Çözünürlük ve tahmini boyut'),
                      style: const TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w500,
                        color: AetherColors.mutedSlateText,
                      ),
                    ),
                    const SizedBox(height: 8),

                    Expanded(
                      child: ListView.separated(
                        itemCount: displayOptions.length,
                        separatorBuilder: (_, __) => const SizedBox(height: 8),
                        itemBuilder: (_, idx) {
                          final opt = displayOptions[idx];
                          final isSelected = idx == selectedIdx;
                          final optLabel =
                              (opt['label'] as String?) ?? '720p HD';
                          final optRes =
                              (opt['resolution'] as String?) ?? 'HD Video';
                          final optMb =
                              (opt['estimatedMb'] as num?)?.toDouble() ?? baseMb;

                          return AetherPressable(
                            enableHaptics: true,
                            onTap: () =>
                                setSheetState(() => selectedIdx = idx),
                            child: AnimatedContainer(
                              duration: const Duration(milliseconds: 180),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 14,
                                vertical: 12,
                              ),
                              decoration: BoxDecoration(
                                color: isSelected
                                    ? AetherColors.elevatedCard
                                    : AetherColors.graphiteSurface,
                                borderRadius:
                                    BorderRadius.circular(AetherRadius.md),
                                border: Border.all(
                                  color: isSelected
                                      ? AetherColors.alabasterText
                                      : AetherColors.glassBorder,
                                  width: isSelected ? 1.5 : 1.0,
                                ),
                              ),
                              child: Row(
                                children: [
                                  Icon(
                                    isSelected
                                        ? Icons.radio_button_checked_rounded
                                        : Icons.radio_button_off_rounded,
                                    size: 18,
                                    color: isSelected
                                        ? AetherColors.alabasterText
                                        : AetherColors.subtleText,
                                  ),
                                  const SizedBox(width: 12),
                                  Expanded(
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          optLabel,
                                          style: TextStyle(
                                            fontSize: 13.5,
                                            fontWeight: FontWeight.w600,
                                            color: isSelected
                                                ? AetherColors.alabasterText
                                                : AetherColors.mutedSlateText,
                                          ),
                                        ),
                                        const SizedBox(height: 2),
                                        Text(
                                          '$optRes · MP4/TS',
                                          style: const TextStyle(
                                            fontSize: 11.5,
                                            color: AetherColors.mutedSlateText,
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  Text(
                                    '${optMb.toStringAsFixed(1)} MB',
                                    style: TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 12,
                                      fontWeight: FontWeight.w600,
                                      color: isSelected
                                          ? AetherColors.alabasterText
                                          : AetherColors.sageProtected,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          );
                        },
                      ),
                    ),

                    const SizedBox(height: 10),

                    // Save Destination Toggle (Normal Downloads vs Encrypted Hidden Vault)
                    AetherPressable(
                      enableHaptics: !forceVault,
                      onTap: forceVault
                          ? null
                          : () =>
                              setSheetState(() => saveToVault = !saveToVault),
                      child: Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 13,
                          vertical: 10,
                        ),
                        decoration: BoxDecoration(
                          color: saveToVault
                              ? AetherColors.sageProtectedSoft
                              : AetherColors.graphiteSurface,
                          borderRadius:
                              BorderRadius.circular(AetherRadius.md),
                          border: Border.all(
                            color: saveToVault
                                ? AetherColors.sageProtected.withOpacity(0.5)
                                : AetherColors.glassBorder,
                          ),
                        ),
                        child: Row(
                          children: [
                            Icon(
                              forceVault
                                  ? Icons.lock_rounded
                                  : Icons.lock_outline_rounded,
                              size: 16,
                              color: saveToVault
                                  ? AetherColors.sageProtected
                                  : AetherColors.mutedSlateText,
                            ),
                            const SizedBox(width: 9),
                            Expanded(
                              child: Text(
                                forceVault
                                    ? tr(
                                        'Private Tab: always encrypted in Vault',
                                        "Gizli Sekme: her zaman Gizli Kasa'ya şifreli kaydedilir",
                                      )
                                    : tr(
                                        'Save to Private Vault (hidden from gallery)',
                                        "Gizli Kasa'ya indir (galeriden gizli)",
                                      ),
                                style: const TextStyle(
                                  fontSize: 12.5,
                                  fontWeight: FontWeight.w600,
                                  color: AetherColors.alabasterText,
                                ),
                              ),
                            ),
                            AetherSwitch(
                              value: saveToVault,
                              onChanged: (v) {
                                if (!forceVault) {
                                  setSheetState(() => saveToVault = v);
                                }
                              },
                            ),
                          ],
                        ),
                      ),
                    ),

                    const SizedBox(height: 12),

                    // Confirm Download Button (Warm Bone Solid)
                    AetherPressable(
                      enableHaptics: true,
                      onTap: () {
                        Navigator.of(ctx).pop();
                        final chosenUrl = currentOpt['url'] as String?;
                        _triggerStreamDownload(
                          '${video['id']}',
                          variantUrl: chosenUrl,
                          maxBytesLimit: 0,
                          customLabel:
                              '$chosenLabel · ${chosenMb.toStringAsFixed(1)} MB',
                          saveToVault: forceVault || saveToVault,
                        );
                      },
                      child: Container(
                        width: double.infinity,
                        height: 46,
                        decoration: BoxDecoration(
                          color: AetherColors.primaryAction,
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                        ),
                        child: Row(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            const Icon(
                              Icons.download_rounded,
                              size: 18,
                              color: AetherColors.primaryActionInk,
                            ),
                            const SizedBox(width: 8),
                            Text(
                              '${tr('Download', 'İndir')} · $chosenLabel (${chosenMb.toStringAsFixed(1)} MB)',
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
                  ],
                ),
              ),
            );
          },
        );
      },
    );
  }

  Widget _buildMetaPill(String text, Color accent) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: accent.withOpacity(0.14),
        borderRadius: BorderRadius.circular(6),
        border: Border.all(color: accent.withOpacity(0.35)),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontFamily: 'monospace',
          fontSize: 10,
          fontWeight: FontWeight.bold,
          color: accent,
        ),
      ),
    );
  }

  Widget _buildFullScreenCinemaPlayer() {
    final video = _activeVideo;
    final title = (video?['title'] as String?) ??
        tr('Aether Cinema Mode', 'Aether Sinema Modu');
    final quality =
        (video?['quality'] as String?) ?? tr('Original', 'Orijinal');
    final badge = (video?['badge'] as String?) ?? 'Video';
    final exactMb = (video?['exactSizeMb'] as num?)?.toDouble() ?? 0.0;
    final durSec = (video?['durationSec'] as num?)?.toDouble() ?? 0.0;
    final curSec = _draggingSeekSec ??
        ((video?['currentTimeSec'] as num?)?.toDouble() ?? 0.0);
    final isPaused = video?['isPaused'] == true;
    final isMuted = video?['isMuted'] == true;
    final rate = _tempHoldSpeed ?? _baseCinemaSpeed;

    final maxSlider = durSec > 1.0 ? durSec : 100.0;
    final clampedCur = curSec.clamp(0.0, maxSlider);

    return Positioned.fill(
      child: LayoutBuilder(
        builder: (context, constraints) {
          final screenWidth = constraints.maxWidth > 0 ? constraints.maxWidth : 360.0;
          final screenHeight = constraints.maxHeight > 0 ? constraints.maxHeight : 720.0;

          return GestureDetector(
            behavior: HitTestBehavior.translucent,
            // 1. Single Tap: Show / Hide HUD
            onTap: () => setState(() => _cinemaHudVisible = !_cinemaHudVisible),
            // 2. Double Tap Left (-10s) or Right (+10s) Anywhere on Screen
            onDoubleTapDown: (details) {
              _lastDoubleTapDownPos = details.localPosition;
            },
            onDoubleTap: () => _handleCinemaDoubleTap(screenWidth),
            // 3. Vertical Swipe (Left = Brightness, Right = Volume) with 26px dead-zone resistance
            onVerticalDragStart: (details) {
              _gestureHudTimer?.cancel();
              final dx = details.localPosition.dx;
              final dy = details.localPosition.dy;
              if (dy < 72 || dy > screenHeight - 118 || dx < 18 || dx > screenWidth - 18) {
                _vDragPendingSide = null;
                _vDragEngaged = false;
                return;
              }
              _vDragAccum = 0.0;
              _vDragEngaged = false;
              _vDragPendingSide = dx < screenWidth * 0.5 ? 'brightness' : 'volume';
            },
            onVerticalDragUpdate: (details) {
              final pending = _vDragPendingSide;
              if (pending == null) return;
              final step = -(details.primaryDelta ?? 0.0);
              if (!_vDragEngaged) {
                _vDragAccum += step;
                if (_vDragAccum.abs() >= 26.0) {
                  _vDragEngaged = true;
                  HapticFeedback.selectionClick();
                  setState(() => _activeVerticalGesture = pending);
                }
                return;
              }
              final delta = step / (screenHeight * 0.88);
              if (_activeVerticalGesture == 'brightness') {
                final nextB = (_cinemaBrightness + delta).clamp(0.02, 1.0);
                setState(() => _cinemaBrightness = nextB);
                _engineChannel.invokeMethod('setScreenBrightness', {
                  'brightness': nextB,
                });
              } else if (_activeVerticalGesture == 'volume') {
                final nextV = (_cinemaVolume + delta).clamp(0.0, 1.0);
                setState(() => _cinemaVolume = nextV);
                _engineChannel.invokeMethod('setDeviceVolume', {
                  'volume': nextV,
                });
              }
            },
            onVerticalDragEnd: (_) {
              _vDragPendingSide = null;
              _vDragEngaged = false;
              _vDragAccum = 0.0;
              _gestureHudTimer?.cancel();
              _gestureHudTimer = Timer(const Duration(milliseconds: 650), () {
                if (mounted) {
                  setState(() => _activeVerticalGesture = null);
                }
              });
            },
            onVerticalDragCancel: () {
              _vDragPendingSide = null;
              _vDragEngaged = false;
              _vDragAccum = 0.0;
              _gestureHudTimer?.cancel();
              _gestureHudTimer = Timer(const Duration(milliseconds: 650), () {
                if (mounted) {
                  setState(() => _activeVerticalGesture = null);
                }
              });
            },
            // 4. Lower-Middle Horizontal Swipe & Hold: Dynamic Speed Boost with 34px dead-zone
            onHorizontalDragStart: (details) {
              final dx = details.localPosition.dx;
              final dy = details.localPosition.dy;
              final minY = screenHeight * 0.22 < 72 ? 72.0 : screenHeight * 0.22;
              final maxY = screenHeight - 118.0;
              _hDragEngaged = false;
              if (dy >= minY && dy <= maxY && dx >= 18 && dx <= screenWidth - 18) {
                _speedDragStartX = dx;
              } else {
                _speedDragStartX = -1.0;
              }
            },
            onHorizontalDragUpdate: (details) {
              if (_speedDragStartX < 0) return;
              final dist = (details.localPosition.dx - _speedDragStartX).abs();
              if (!_hDragEngaged) {
                if (dist < 34.0) return;
                _hDragEngaged = true;
                HapticFeedback.lightImpact();
              }
              final double targetSpeed;
              if (dist < 75) {
                targetSpeed = 1.5;
              } else if (dist < 125) {
                targetSpeed = 1.75;
              } else if (dist < 180) {
                targetSpeed = 2.0;
              } else if (dist < 240) {
                targetSpeed = 2.5;
              } else {
                targetSpeed = 3.0;
              }
              if (_tempHoldSpeed == null || (targetSpeed - _tempHoldSpeed!).abs() > 0.05) {
                setState(() => _tempHoldSpeed = targetSpeed);
                _sendPlayerCommand('setSpeed', targetSpeed.toString());
              }
            },
            onHorizontalDragEnd: (_) {
              _hDragEngaged = false;
              _speedDragStartX = -1.0;
              if (_tempHoldSpeed != null) {
                final restore = _baseCinemaSpeed;
                setState(() => _tempHoldSpeed = null);
                _sendPlayerCommand('setSpeed', restore.toString());
              }
            },
            onHorizontalDragCancel: () {
              _hDragEngaged = false;
              _speedDragStartX = -1.0;
              if (_tempHoldSpeed != null) {
                final restore = _baseCinemaSpeed;
                setState(() => _tempHoldSpeed = null);
                _sendPlayerCommand('setSpeed', restore.toString());
              }
            },
            child: Stack(
              children: [
                // Main Controls HUD (fades in/out on single tap)
                AnimatedOpacity(
                  duration: const Duration(milliseconds: 220),
                  opacity: _cinemaHudVisible ? 1.0 : 0.0,
                  child: IgnorePointer(
                    ignoring: !_cinemaHudVisible,
                    child: Container(
                      decoration: BoxDecoration(
                        gradient: LinearGradient(
                          begin: Alignment.topCenter,
                          end: Alignment.bottomCenter,
                          colors: [
                            Colors.black.withOpacity(0.82),
                            Colors.transparent,
                            Colors.transparent,
                            Colors.black.withOpacity(0.88),
                          ],
                          stops: const [0.0, 0.22, 0.72, 1.0],
                        ),
                      ),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 16,
                        vertical: 14,
                      ),
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.spaceBetween,
                        children: [
                          // Top Bar: Exit Fullscreen + Title + Fit Toggle
                          Row(
                            children: [
                              GestureDetector(
                                onTap: _exitCinemaMode,
                                child: Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 12,
                                    vertical: 8,
                                  ),
                                  decoration: BoxDecoration(
                                    color:
                                        AetherColors.elevatedCard.withOpacity(0.9),
                                    borderRadius: BorderRadius.circular(14),
                                    border: Border.all(
                                      color: AetherColors.glassBorder,
                                    ),
                                  ),
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      const Icon(
                                        Icons.fullscreen_exit_rounded,
                                        size: 18,
                                        color: AetherColors.alabasterText,
                                      ),
                                      const SizedBox(width: 4),
                                      Text(
                                        tr('Exit', 'Küçült'),
                                        style: const TextStyle(
                                          fontSize: 12,
                                          fontWeight: FontWeight.bold,
                                          color: AetherColors.alabasterText,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                              ),
                              const SizedBox(width: 12),
                              Expanded(
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Text(
                                      title,
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: const TextStyle(
                                        fontSize: 13.5,
                                        fontWeight: FontWeight.bold,
                                        color: AetherColors.alabasterText,
                                      ),
                                    ),
                                    const SizedBox(height: 2),
                                    Text(
                                      exactMb > 0.2
                                          ? 'Aether Player • $badge • $quality • ${exactMb.toStringAsFixed(1)} MB'
                                          : 'Aether Player • $badge • $quality',
                                      style: const TextStyle(
                                        fontFamily: 'monospace',
                                        fontSize: 10.5,
                                        color: AetherColors.sageProtected,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                              const SizedBox(width: 8),
                              GestureDetector(
                                onTap: () {
                                  setState(
                                    () => _cinemaFitCover = !_cinemaFitCover,
                                  );
                                  _sendPlayerCommand('toggleFit');
                                },
                                child: Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 10,
                                    vertical: 8,
                                  ),
                                  decoration: BoxDecoration(
                                    color:
                                        AetherColors.elevatedCard.withOpacity(0.9),
                                    borderRadius: BorderRadius.circular(12),
                                    border: Border.all(
                                      color: AetherColors.glassBorder,
                                    ),
                                  ),
                                      child: Row(
                                        mainAxisSize: MainAxisSize.min,
                                        children: [
                                          const Icon(
                                            Icons.aspect_ratio_rounded,
                                            size: 16,
                                            color: AetherColors.alabasterText,
                                          ),
                                          const SizedBox(width: 5),
                                          Text(
                                            _cinemaFitCover
                                                ? tr('Fill', 'Doldur')
                                                : tr('Fit', 'Sığdır'),
                                            style: const TextStyle(
                                              fontSize: 11,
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

                              // Center Transport Controls: -10s | Play/Pause | +10s
                              Row(
                                mainAxisAlignment: MainAxisAlignment.center,
                                children: [
                                  AetherPressable(
                                    onTap: () =>
                                        _sendPlayerCommand('seekRelative', '-10'),
                                    child: Container(
                                      width: 48,
                                      height: 48,
                                      decoration: BoxDecoration(
                                        color:
                                            AetherColors.obsidianBg.withOpacity(0.75),
                                        shape: BoxShape.circle,
                                        border: Border.all(
                                          color: AetherColors.glassBorder,
                                        ),
                                      ),
                                      child: const Icon(
                                        Icons.replay_10_rounded,
                                        size: 24,
                                        color: AetherColors.alabasterText,
                                      ),
                                    ),
                                  ),
                                  const SizedBox(width: 28),
                                  AetherPressable(
                                    enableHaptics: true,
                                    onTap: () => _sendPlayerCommand('togglePlay'),
                                    child: Container(
                                      width: 64,
                                      height: 64,
                                      decoration: const BoxDecoration(
                                        color: AetherColors.primaryAction,
                                        shape: BoxShape.circle,
                                      ),
                                      child: Icon(
                                        isPaused
                                            ? Icons.play_arrow_rounded
                                            : Icons.pause_rounded,
                                        size: 36,
                                        color: AetherColors.primaryActionInk,
                                      ),
                                    ),
                                  ),
                                  const SizedBox(width: 28),
                                  AetherPressable(
                                    onTap: () =>
                                        _sendPlayerCommand('seekRelative', '10'),
                                    child: Container(
                                      width: 48,
                                      height: 48,
                                      decoration: BoxDecoration(
                                        color:
                                            AetherColors.obsidianBg.withOpacity(0.75),
                                        shape: BoxShape.circle,
                                        border: Border.all(
                                          color: AetherColors.glassBorder,
                                        ),
                                      ),
                                      child: const Icon(
                                        Icons.forward_10_rounded,
                                        size: 24,
                                        color: AetherColors.alabasterText,
                                      ),
                                    ),
                                  ),
                                ],
                              ),

                              // Bottom Timeline Scrubber + Speed + Mute + Download (MB Selector)
                              Container(
                                padding: const EdgeInsets.fromLTRB(14, 10, 14, 12),
                                decoration: BoxDecoration(
                                  color:
                                      AetherColors.consoleBg.withOpacity(0.92),
                                  borderRadius: BorderRadius.circular(18),
                                  border: Border.all(color: AetherColors.glassBorder),
                                ),
                                child: Column(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    // Seekbar Row
                                    Row(
                                      children: [
                                        Text(
                                          _formatDurationClock(clampedCur),
                                          style: const TextStyle(
                                            fontFamily: 'monospace',
                                            fontSize: 11,
                                            color: AetherColors.alabasterText,
                                          ),
                                        ),
                                        Expanded(
                                          child: SliderTheme(
                                            data: SliderTheme.of(context).copyWith(
                                              activeTrackColor:
                                                  AetherColors.alabasterText,
                                              inactiveTrackColor:
                                                  AetherColors.elevatedCard,
                                              thumbColor: AetherColors.alabasterText,
                                              overlayColor: AetherColors.alabasterText
                                                  .withOpacity(0.20),
                                              trackHeight: 3.5,
                                            ),
                                            child: Slider(
                                              min: 0.0,
                                              max: maxSlider,
                                              value: clampedCur,
                                              onChanged: (val) {
                                                setState(
                                                  () => _draggingSeekSec = val,
                                                );
                                              },
                                              onChangeEnd: (val) {
                                                setState(
                                                  () => _draggingSeekSec = null,
                                                );
                                                _sendPlayerCommand(
                                                  'seekTo',
                                                  val.toStringAsFixed(1),
                                                );
                                              },
                                            ),
                                          ),
                                        ),
                                        Text(
                                          durSec > 0
                                              ? _formatDurationClock(durSec)
                                              : tr('LIVE', 'CANLI'),
                                          style: const TextStyle(
                                            fontFamily: 'monospace',
                                            fontSize: 11,
                                            color: AetherColors.mutedSlateText,
                                          ),
                                        ),
                                      ],
                                    ),

                                    const SizedBox(height: 4),

                                    // Bottom Controls Action Row
                                    Row(
                                      mainAxisAlignment:
                                          MainAxisAlignment.spaceBetween,
                                      children: [
                                        Row(
                                          children: [
                                            // Mute / Unmute
                                            GestureDetector(
                                              onTap: () =>
                                                  _sendPlayerCommand('toggleMute'),
                                              child: Container(
                                                padding: const EdgeInsets.symmetric(
                                                  horizontal: 10,
                                                  vertical: 6,
                                                ),
                                                decoration: BoxDecoration(
                                                  color: AetherColors.elevatedCard,
                                                  borderRadius:
                                                      BorderRadius.circular(10),
                                                  border: Border.all(
                                                    color: AetherColors.glassBorder,
                                                  ),
                                                ),
                                                child: Icon(
                                                  isMuted
                                                      ? Icons.volume_off_rounded
                                                      : Icons.volume_up_rounded,
                                                  size: 17,
                                                  color: isMuted
                                                      ? AetherColors.terracottaDanger
                                                      : AetherColors.alabasterText,
                                                ),
                                              ),
                                            ),
                                            const SizedBox(width: 8),

                                            // Fixed Playback Speed Cycle (1.0x -> 1.25x -> 1.5x -> 2.0x)
                                            GestureDetector(
                                              onTap: () {
                                                final nextRate =
                                                    _baseCinemaSpeed < 1.1
                                                        ? 1.25
                                                        : (_baseCinemaSpeed < 1.35
                                                            ? 1.5
                                                            : (_baseCinemaSpeed < 1.8
                                                                ? 2.0
                                                                : 1.0));
                                                setState(
                                                  () => _baseCinemaSpeed = nextRate,
                                                );
                                                _sendPlayerCommand(
                                                  'setSpeed',
                                                  nextRate.toString(),
                                                );
                                              },
                                              child: Container(
                                                padding: const EdgeInsets.symmetric(
                                                  horizontal: 10,
                                                  vertical: 6,
                                                ),
                                                decoration: BoxDecoration(
                                                  color: AetherColors.elevatedCard,
                                                  borderRadius:
                                                      BorderRadius.circular(10),
                                                  border: Border.all(
                                                    color: AetherColors.glassBorder,
                                                  ),
                                                ),
                                                child: Text(
                                                  tr('Speed: ${rate}x', 'Hız: ${rate}x'),
                                                  style: const TextStyle(
                                                    fontFamily: 'monospace',
                                                    fontSize: 11,
                                                    fontWeight: FontWeight.bold,
                                                    color: AetherColors.alabasterText,
                                                  ),
                                                ),
                                              ),
                                            ),
                                          ],
                                        ),

                                        // Direct Download & Quality Selector Button inside Player
                                        if (video != null)
                                          AetherPressable(
                                            enableHaptics: true,
                                            onTap: () =>
                                                _openDownloadMbSelectorSheet(video),
                                            child: Container(
                                              padding: const EdgeInsets.symmetric(
                                                horizontal: 14,
                                                vertical: 8,
                                              ),
                                              decoration: BoxDecoration(
                                                color: AetherColors.primaryAction,
                                                borderRadius:
                                                    BorderRadius.circular(12),
                                              ),
                                              child: Row(
                                                mainAxisSize: MainAxisSize.min,
                                                children: [
                                                  const Icon(
                                                    Icons.download_rounded,
                                                    size: 16,
                                                    color: AetherColors.primaryActionInk,
                                                  ),
                                                  const SizedBox(width: 6),
                                                  Text(
                                                    exactMb > 0.2
                                                        ? '${tr('Download', 'İndir')} (${exactMb.toStringAsFixed(1)} MB)'
                                                        : tr('Download · Quality', 'İndir · Kalite seç'),
                                                    style: const TextStyle(
                                                      fontSize: 12,
                                                      fontWeight: FontWeight.w600,
                                                      color: AetherColors.primaryActionInk,
                                                    ),
                                                  ),
                                                ],
                                              ),
                                            ),
                                          ),
                                      ],
                                    ),
                                  ],
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),

                    // =============================================================
                    // FLOATING GESTURE OVERLAYS (Visible even when main HUD is hidden!)
                    // =============================================================

                    // A. Left / Right Double-Tap Seek Feedback Badge (-10 sn / +10 sn)
                    if (_doubleTapSeekDeltaSec != 0)
                      Align(
                        alignment: _doubleTapSeekDeltaSec < 0
                            ? const Alignment(-0.65, 0.0)
                            : const Alignment(0.65, 0.0),
                        child: IgnorePointer(
                          child: TweenAnimationBuilder<double>(
                            key: ValueKey('dt_seek_$_doubleTapSeekDeltaSec'),
                            tween: Tween<double>(begin: 0.85, end: 1.0),
                            duration: const Duration(milliseconds: 180),
                            curve: Curves.easeOutBack,
                            builder: (context, scale, child) =>
                                Transform.scale(scale: scale, child: child),
                            child: Container(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 18,
                                vertical: 12,
                              ),
                              decoration: BoxDecoration(
                                color: AetherColors.obsidianBg.withOpacity(0.86),
                                borderRadius: BorderRadius.circular(24),
                                border: Border.all(
                                  color: AetherColors.hairlineStrong,
                                  width: 1.2,
                                ),
                                boxShadow: [
                                  BoxShadow(
                                    color: Colors.black.withOpacity(0.55),
                                    blurRadius: 16,
                                  ),
                                ],
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Icon(
                                    _doubleTapSeekDeltaSec < 0
                                        ? Icons.fast_rewind_rounded
                                        : Icons.fast_forward_rounded,
                                    size: 22,
                                    color: AetherColors.alabasterText,
                                  ),
                                  const SizedBox(width: 8),
                                  Text(
                                    _doubleTapSeekDeltaSec > 0
                                        ? '+$_doubleTapSeekDeltaSec ${tr('s', 'sn')}'
                                        : '$_doubleTapSeekDeltaSec ${tr('s', 'sn')}',
                                    style: const TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 14,
                                      fontWeight: FontWeight.bold,
                                      color: AetherColors.alabasterText,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        ),
                      ),

                    // B. Vertical Swipe Brightness (Left) / Volume (Right) HUD Pill
                    if (_activeVerticalGesture != null)
                      Align(
                        alignment: const Alignment(0.0, -0.58),
                        child: IgnorePointer(
                          child: Container(
                            width: 210,
                            padding: const EdgeInsets.symmetric(
                              horizontal: 16,
                              vertical: 11,
                            ),
                            decoration: BoxDecoration(
                              color: AetherColors.obsidianBg.withOpacity(0.88),
                              borderRadius: BorderRadius.circular(18),
                              border: Border.all(
                                color: AetherColors.glassBorder,
                                width: 1.2,
                              ),
                              boxShadow: [
                                BoxShadow(
                                  color: Colors.black.withOpacity(0.5),
                                  blurRadius: 16,
                                ),
                              ],
                            ),
                            child: Row(
                              children: [
                                Icon(
                                  _activeVerticalGesture == 'brightness'
                                      ? Icons.wb_sunny_rounded
                                      : (_cinemaVolume <= 0.01
                                          ? Icons.volume_off_rounded
                                          : Icons.volume_up_rounded),
                                  size: 20,
                                  color: _activeVerticalGesture == 'brightness'
                                      ? AetherColors.ochreWarning
                                      : AetherColors.alabasterText,
                                ),
                                const SizedBox(width: 10),
                                Expanded(
                                  child: ClipRRect(
                                    borderRadius: BorderRadius.circular(4),
                                    child: LinearProgressIndicator(
                                      minHeight: 6,
                                      value: _activeVerticalGesture == 'brightness'
                                          ? _cinemaBrightness
                                          : _cinemaVolume,
                                      backgroundColor: AetherColors.elevatedCard,
                                      color: _activeVerticalGesture == 'brightness'
                                          ? AetherColors.ochreWarning
                                          : AetherColors.alabasterText,
                                    ),
                                  ),
                                ),
                            const SizedBox(width: 10),
                            Text(
                              '%${((_activeVerticalGesture == 'brightness' ? _cinemaBrightness : _cinemaVolume) * 100).round()}',
                              style: const TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 12,
                                fontWeight: FontWeight.bold,
                                color: AetherColors.alabasterText,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),

                // C. Lower-Middle Horizontal Hold-Drag Temporary Speed Boost Pill
                if (_tempHoldSpeed != null)
                  Align(
                    alignment: const Alignment(0.0, 0.45),
                    child: IgnorePointer(
                      child: Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 18,
                          vertical: 10,
                        ),
                        decoration: BoxDecoration(
                          color: AetherColors.obsidianBg.withOpacity(0.90),
                          borderRadius: BorderRadius.circular(22),
                          border: Border.all(
                            color: AetherColors.sageProtected.withOpacity(0.75),
                            width: 1.4,
                          ),
                          boxShadow: [
                            BoxShadow(
                              color: Colors.black.withOpacity(0.55),
                              blurRadius: 16,
                            ),
                          ],
                        ),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            const Icon(
                              Icons.speed_rounded,
                              size: 19,
                              color: AetherColors.sageProtected,
                            ),
                            const SizedBox(width: 8),
                            Text(
                              tr('Hold Speed: ${_tempHoldSpeed}x',
                                  'Basılı Hız: ${_tempHoldSpeed}x'),
                              style: const TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 13,
                                fontWeight: FontWeight.bold,
                                color: AetherColors.alabasterText,
                              ),
                            ),
                            const SizedBox(width: 8),
                            Text(
                              tr('(Release ${_baseCinemaSpeed}x)',
                                  '(Bırakınca ${_baseCinemaSpeed}x)'),
                              style: const TextStyle(
                                fontSize: 11,
                                color: AetherColors.mutedSlateText,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
              ],
            ),
          );
        },
      ),
    );
  }

  Widget _buildVideoMiniBar() {
    if (_activeVideo == null || _isCinemaModeActive) {
      return const SizedBox.shrink();
    }
    final video = _activeVideo!;
    final title =
        (video['title'] as String?) ?? tr('Playing Video', 'Oynatılan Video');
    final badge = (video['badge'] as String?) ?? 'Video';
    final quality =
        (video['quality'] as String?) ?? tr('Original', 'Orijinal');
    final exactMb = (video['exactSizeMb'] as num?)?.toDouble() ?? 0.0;
    final mbText = exactMb > 0.2 ? ' · ${exactMb.toStringAsFixed(1)} MB' : '';

    return GestureDetector(
      key: ValueKey('mini_bar_${video['id']}'),
      behavior: HitTestBehavior.opaque,
      onTap: () {},
      child: Container(
        margin: const EdgeInsets.symmetric(horizontal: 14),
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
        decoration: BoxDecoration(
          color: AetherColors.consoleBg.withOpacity(0.96),
          borderRadius: BorderRadius.circular(AetherRadius.lg),
          border: Border.all(
            color: AetherColors.hairlineStrong,
            width: 1.0,
          ),
          boxShadow: [
            BoxShadow(
              color: Colors.black.withOpacity(0.55),
              blurRadius: 18,
              offset: const Offset(0, 6),
            ),
          ],
        ),
        child: Row(
          children: [
            // Left: Icon-only Fullscreen Toggle (NO "Büyüt" label)
            AetherPressable(
              enableHaptics: true,
              onTap: _enterCinemaMode,
              child: Tooltip(
                message: tr('Fullscreen', 'Tam ekran'),
                child: Container(
                  width: 38,
                  height: 38,
                  decoration: BoxDecoration(
                    color: AetherColors.graphiteSurface,
                    borderRadius: BorderRadius.circular(AetherRadius.sm),
                    border: Border.all(color: AetherColors.glassBorder),
                  ),
                  child: const Icon(
                    Icons.fullscreen_rounded,
                    size: 21,
                    color: AetherColors.alabasterText,
                  ),
                ),
              ),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(
                      fontSize: 12.5,
                      fontWeight: FontWeight.w600,
                      color: AetherColors.alabasterText,
                    ),
                  ),
                  const SizedBox(height: 1),
                  Text(
                    '$badge · $quality$mbText',
                    style: const TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 10.5,
                      color: AetherColors.sageProtected,
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 8),
            // Right: Download CTA + Dismiss
            AetherPressable(
              enableHaptics: true,
              onTap: () => _openDownloadMbSelectorSheet(video),
              child: Container(
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
                decoration: BoxDecoration(
                  color: AetherColors.primaryAction,
                  borderRadius: BorderRadius.circular(AetherRadius.sm),
                ),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    const Icon(
                      Icons.download_rounded,
                      size: 14.5,
                      color: AetherColors.primaryActionInk,
                    ),
                    const SizedBox(width: 5),
                    Text(
                      tr('Download', 'İndir'),
                      style: const TextStyle(
                        fontSize: 11.5,
                        fontWeight: FontWeight.w600,
                        color: AetherColors.primaryActionInk,
                      ),
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(width: 4),
            AetherPressable(
              onTap: () => setState(() => _dismissedMediaForCurrentPage = true),
              child: const Padding(
                padding: EdgeInsets.all(5),
                child: Icon(
                  Icons.close_rounded,
                  size: 16,
                  color: AetherColors.mutedSlateText,
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildOmniboxTextField() {
    final bool focused = _urlFocusNode.hasFocus;
    final Widget field = TextField(
      key: _omniboxFieldKey,
      controller: _urlController,
      focusNode: _urlFocusNode,
      maxLines: 1,
      scrollPadding: EdgeInsets.zero,
      onChanged: _onSearchQueryChanged,
      onTap: () {
        _focusOmnibox();
      },
      style: const TextStyle(
        fontSize: 14.5,
        color: AetherColors.alabasterText,
      ),
      decoration: InputDecoration(
        isDense: true,
        contentPadding: const EdgeInsets.symmetric(vertical: 4),
        border: InputBorder.none,
        hintText: tr('Search or enter address...', 'Ara veya adres gir...'),
        hintStyle: const TextStyle(
          color: AetherColors.mutedSlateText,
          fontSize: 14.5,
        ),
      ),
      textInputAction: TextInputAction.go,
      onSubmitted: _navigateToUrl,
    );

    return ShaderMask(
      blendMode: BlendMode.dstIn,
      shaderCallback: (Rect bounds) {
        return LinearGradient(
          begin: Alignment.centerLeft,
          end: Alignment.centerRight,
          colors: focused
              ? const [Colors.white, Colors.white, Colors.white]
              : const [Colors.white, Colors.white, Colors.transparent],
          stops: const [0.0, 0.86, 1.0],
        ).createShader(bounds);
      },
      child: field,
    );
  }

  Widget _buildDynamicActionButton() {
    // 1. Loading state -> Calm monochrome progress ring around Stop icon
    if (!_isHomePage && _progress > 0 && _progress < 100) {
      return AetherPressable(
        key: const ValueKey('btn_action_stop'),
        onTap: () {
          _engineChannel.invokeMethod('stopLoading');
          setState(() => _progress = 100);
        },
        child: Container(
          width: 32,
          height: 32,
          decoration: const BoxDecoration(
            color: AetherColors.elevatedCard,
            shape: BoxShape.circle,
          ),
          child: Stack(
            alignment: Alignment.center,
            children: [
              SizedBox(
                width: 32,
                height: 32,
                child: CircularProgressIndicator(
                  value: (_progress / 100.0).clamp(0.08, 0.96),
                  strokeWidth: 1.8,
                  backgroundColor: AetherColors.glassBorder,
                  color: AetherColors.alabasterText,
                ),
              ),
              const Icon(
                Icons.close_rounded,
                size: 14,
                color: AetherColors.alabasterText,
              ),
            ],
          ),
        ),
      );
    }

    // 2. Editing / typing state -> Git button (Warm Bone Solid)
    final bool isEditing = _urlFocusNode.hasFocus ||
        (_urlController.text.isNotEmpty &&
            _urlController.text != _lastKnownServerUrl);

    if (isEditing) {
      return AetherPressable(
        key: const ValueKey('btn_action_git'),
        enableHaptics: true,
        onTap: () => _navigateToUrl(_urlController.text),
        child: Container(
          padding: const EdgeInsets.symmetric(
            horizontal: 13,
            vertical: 7,
          ),
          decoration: BoxDecoration(
            color: AetherColors.primaryAction,
            borderRadius: BorderRadius.circular(18),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                tr('Go', 'Git'),
                style: const TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w600,
                  color: AetherColors.primaryActionInk,
                ),
              ),
              const SizedBox(width: 3),
              const Icon(
                Icons.arrow_forward_rounded,
                size: 13.5,
                color: AetherColors.primaryActionInk,
              ),
            ],
          ),
        ),
      );
    }

    // 3. Home page idle state -> Focus Search
    if (_isHomePage) {
      return AetherPressable(
        key: const ValueKey('btn_action_home'),
        onTap: _focusOmnibox,
        child: Container(
          width: 32,
          height: 32,
          decoration: BoxDecoration(
            color: AetherColors.elevatedCard,
            shape: BoxShape.circle,
            border: Border.all(color: AetherColors.glassBorder),
          ),
          child: const Icon(
            Icons.arrow_forward_rounded,
            size: 16,
            color: AetherColors.mutedSlateText,
          ),
        ),
      );
    }

    // 4. Web page loaded & idle -> Refresh icon
    return AetherPressable(
      key: const ValueKey('btn_action_reload'),
      onTap: () => _engineChannel.invokeMethod('reload'),
      child: Container(
        width: 32,
        height: 32,
        decoration: BoxDecoration(
          color: AetherColors.elevatedCard,
          shape: BoxShape.circle,
          border: Border.all(color: AetherColors.glassBorder),
        ),
        child: const Icon(
          Icons.refresh_rounded,
          size: 16.5,
          color: AetherColors.alabasterText,
        ),
      ),
    );
  }

  Widget _buildSearchSuggestionsCard() {
    return Container(
      margin: const EdgeInsets.only(bottom: 8),
      constraints: const BoxConstraints(maxHeight: 220),
      decoration: BoxDecoration(
        color: AetherColors.consoleBg,
        borderRadius: BorderRadius.circular(AetherRadius.lg),
        border: Border.all(
          color: AetherColors.hairlineStrong,
          width: 1.0,
        ),
        boxShadow: [
          BoxShadow(
            color: Colors.black.withOpacity(0.55),
            blurRadius: 18,
            offset: const Offset(0, -4),
          ),
        ],
      ),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(AetherRadius.lg),
        child: ListView.separated(
          shrinkWrap: true,
          padding: const EdgeInsets.symmetric(vertical: 4),
          itemCount: _suggestions.length,
          separatorBuilder: (_, __) => const Divider(
            color: AetherColors.glassBorder,
            height: 1,
          ),
          itemBuilder: (context, idx) {
            final item = _suggestions[idx];
            return InkWell(
              onTap: () {
                _urlController.text = item;
                setState(() => _suggestions = []);
                _navigateToUrl(item);
              },
              child: Padding(
                padding: const EdgeInsets.symmetric(
                  horizontal: 14,
                  vertical: 11,
                ),
                child: Row(
                  children: [
                    const Icon(
                      Icons.search_rounded,
                      size: 16,
                      color: AetherColors.mutedSlateText,
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Text(
                        item,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                          fontSize: 13.5,
                          color: AetherColors.alabasterText,
                        ),
                      ),
                    ),
                    AetherPressable(
                      onTap: () {
                        _urlController.text = item;
                        _urlController.selection = TextSelection.fromPosition(
                          TextPosition(offset: item.length),
                        );
                        _onSearchQueryChanged(item);
                      },
                      child: const Padding(
                        padding: EdgeInsets.all(4),
                        child: Icon(
                          Icons.north_west_rounded,
                          size: 15,
                          color: AetherColors.mutedSlateText,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            );
          },
        ),
      ),
    );
  }

  Widget _buildFloatingFindBar() {
    final counterLabel = _findTotalMatches > 0
        ? '${_findActiveMatch + 1}/$_findTotalMatches'
        : '0/0';
    return Container(
      margin: const EdgeInsets.only(bottom: 8),
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
      decoration: BoxDecoration(
        color: AetherColors.graphiteSurface,
        borderRadius: BorderRadius.circular(AetherRadius.md),
        border: Border.all(color: AetherColors.hairlineStrong),
      ),
      child: Row(
        children: [
          const Icon(
            Icons.search_rounded,
            size: 16,
            color: AetherColors.mutedSlateText,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: TextField(
              controller: _findController,
              focusNode: _findFocusNode,
              maxLines: 1,
              style: const TextStyle(
                fontSize: 13.5,
                color: AetherColors.alabasterText,
              ),
              decoration: InputDecoration(
                isDense: true,
                contentPadding: const EdgeInsets.symmetric(vertical: 4),
                border: InputBorder.none,
                hintText: tr('Find in page...', 'Sayfada ara...'),
                hintStyle: const TextStyle(
                  fontSize: 13.5,
                  color: AetherColors.subtleText,
                ),
              ),
              textInputAction: TextInputAction.search,
              onChanged: (q) {
                if (q.trim().isEmpty) {
                  setState(() {
                    _findActiveMatch = 0;
                    _findTotalMatches = 0;
                  });
                }
                _engineChannel.invokeMethod('findInPage', {'query': q});
              },
              onSubmitted: (_) {
                _engineChannel.invokeMethod('findNext', {'forward': true});
              },
            ),
          ),
          const SizedBox(width: 6),
          Text(
            counterLabel,
            style: const TextStyle(
              fontFamily: 'monospace',
              fontSize: 11.5,
              color: AetherColors.mutedSlateText,
            ),
          ),
          const SizedBox(width: 6),
          AetherPressable(
            onTap: () =>
                _engineChannel.invokeMethod('findNext', {'forward': false}),
            child: const Padding(
              padding: EdgeInsets.all(6),
              child: Icon(
                Icons.keyboard_arrow_up_rounded,
                size: 19,
                color: AetherColors.alabasterText,
              ),
            ),
          ),
          AetherPressable(
            onTap: () =>
                _engineChannel.invokeMethod('findNext', {'forward': true}),
            child: const Padding(
              padding: EdgeInsets.all(6),
              child: Icon(
                Icons.keyboard_arrow_down_rounded,
                size: 19,
                color: AetherColors.alabasterText,
              ),
            ),
          ),
          AetherPressable(
            onTap: _closeFindBar,
            child: const Padding(
              padding: EdgeInsets.all(6),
              child: Icon(
                Icons.close_rounded,
                size: 17,
                color: AetherColors.mutedSlateText,
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildHybridWebView() {
    const String viewType = 'com.aether.browser/webview';
    return PlatformViewLink(
      key: const ValueKey('aether_hybrid_webview'),
      viewType: viewType,
      surfaceFactory: (context, controller) {
        return AndroidViewSurface(
          controller: controller as AndroidViewController,
          gestureRecognizers: const <Factory<OneSequenceGestureRecognizer>>{},
          hitTestBehavior: PlatformViewHitTestBehavior.opaque,
        );
      },
      onCreatePlatformView: (params) {
        return PlatformViewsService.initExpensiveAndroidView(
          id: params.id,
          viewType: viewType,
          layoutDirection: TextDirection.ltr,
          creationParamsCodec: const StandardMessageCodec(),
          onFocus: () {
            params.onFocusChanged(true);
          },
        )
          ..addOnPlatformViewCreatedListener(params.onPlatformViewCreated)
          ..create();
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, result) {
        if (!didPop) {
          _handleInAppBack(allowExitOnHome: true);
        }
      },
      child: Scaffold(
        backgroundColor: AetherColors.obsidianBg,
        body: SafeArea(
          child: LayoutBuilder(
            builder: (context, constraints) {
              final isWide = constraints.maxWidth >= 700;
              final hPad = isWide ? 24.0 : 12.0;

              return Stack(
                children: [
                  // Main Browser Shell (no Offstage wrapping PlatformViews!)
                  Column(
                    children: [
                      // 1. Top Ultra-Thin Animated Loading Progress Bar
                      AnimatedContainer(
                        duration: const Duration(milliseconds: 200),
                        height: (!_isCinemaModeActive &&
                                !_isHomePage &&
                                _progress > 0 &&
                                _progress < 100)
                            ? 2.0
                            : 0.0,
                        width: double.infinity,
                        child: LinearProgressIndicator(
                          value: _progress / 100.0,
                          backgroundColor: AetherColors.obsidianBg,
                          color: AetherColors.alabasterText,
                        ),
                      ),

                      // 2. Viewport: Mount Native Hybrid WebView ONLY on active non-home, non-tabs-grid state
                      Expanded(
                        key: const ValueKey('aether_webview_expanded'),
                        child: Stack(
                          children: [
                            if (_bootstrapReady &&
                                !_isHomePage &&
                                !_isTabsScreenOpen)
                              Positioned.fill(
                                child: _buildHybridWebView(),
                              ),

                            // Obsidian & Warm Bone Start Screen (never covered by PlatformView!)
                            if (_isHomePage)
                              Positioned.fill(
                                child: AetherHomeScreen(
                                  onOpenUrl: _navigateToUrl,
                                  onFocusSearch: _focusOmnibox,
                                  isShieldRunning: _isRunning,
                                  isSystemVpnActive: _isSystemVpnActive,
                                  onToggleSystemVpn: _toggleSystemVpn,
                                  fragmentedCount: _fragmentedCount,
                                  blockedCount: _blockedCount,
                                  usedHeapMb: _usedHeapMb,
                                  frequentDomains: _frequentDomains,
                                  onRemoveFrequentDomain:
                                      _removeFrequentDomain,
                                  onOpenSettings: _openSettingsScreen,
                                  bookmarks: _bookmarks,
                                  onAddBookmark: () => _addBookmark(),
                                  onManageBookmarks: _manageBookmarks,
                                ),
                              ),

                            // Full-Screen Aether Cinema Player HUD Overlay
                            if (_isCinemaModeActive)
                              _buildFullScreenCinemaPlayer(),

                            // Discrete Floating Video Mini-Bar (Right above bottom dock)
                            if (!_isCinemaModeActive && !_isHomePage)
                              Positioned(
                                left: 0,
                                right: 0,
                                bottom: 10,
                                child: AnimatedSwitcher(
                                  duration: const Duration(milliseconds: 280),
                                  transitionBuilder: (child, anim) =>
                                      SlideTransition(
                                    position: Tween<Offset>(
                                      begin: const Offset(0, 0.4),
                                      end: Offset.zero,
                                    ).animate(
                                      CurvedAnimation(
                                        parent: anim,
                                        curve: Curves.easeOutCubic,
                                      ),
                                    ),
                                    child: FadeTransition(
                                      opacity: anim,
                                      child: child,
                                    ),
                                  ),
                                  child: (_activeVideo != null &&
                                          !_dismissedMediaForCurrentPage)
                                      ? _buildVideoMiniBar()
                                      : const SizedBox.shrink(),
                                ),
                              ),
                          ],
                        ),
                      ),

                      // 3. Ergonomic Minimalist Bottom Console
                      if (!_isCinemaModeActive)
                        Container(
                            padding: EdgeInsets.fromLTRB(hPad, 10, hPad, 8),
                            decoration: const BoxDecoration(
                              color: AetherColors.consoleBg,
                              border: Border(
                                top: BorderSide(
                                  color: AetherColors.glassBorder,
                                  width: 1,
                                ),
                              ),
                            ),
                            child: Column(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                // Floating Find-in-Page Bar
                                AnimatedSwitcher(
                                  duration: const Duration(milliseconds: 180),
                                  child: (_isFindBarOpen && !_isHomePage)
                                      ? _buildFloatingFindBar()
                                      : const SizedBox.shrink(),
                                ),

                                // Floating Live Search Suggestions
                                if (_suggestions.isNotEmpty &&
                                    _urlFocusNode.hasFocus)
                                  _buildSearchSuggestionsCard(),

                                // Tier 1: Unified 50px Omnibox (Quiet Indicator + Search Input + Dynamic Action)
                                AnimatedContainer(
                                  duration: AetherMotion.ui,
                                  curve: AetherMotion.easeOut,
                                  height: 50,
                                  padding: const EdgeInsets.only(
                                    left: 12,
                                    right: 8,
                                  ),
                                  decoration: BoxDecoration(
                                    color: AetherColors.graphiteSurface,
                                    borderRadius: BorderRadius.circular(25),
                                    border: Border.all(
                                      color: _urlFocusNode.hasFocus
                                          ? AetherColors.hairlineStrong
                                          : AetherColors.glassBorder,
                                      width: 1.0,
                                    ),
                                  ),
                                  child: Row(
                                    children: [
                                      // Quiet Connection Indicator (no bulky shield trigger clutter)
                                      GestureDetector(
                                        behavior: HitTestBehavior.opaque,
                                        onTap: _focusOmnibox,
                                        child: Padding(
                                          padding: const EdgeInsets.symmetric(
                                            vertical: 10,
                                            horizontal: 2,
                                          ),
                                          child: Tooltip(
                                            message: _isIncognitoTab
                                                ? tr('Private tab', 'Gizli sekme')
                                                : _isSystemVpnActive
                                                    ? tr('Device-wide encrypted tunnel active',
                                                        'Sistem geneli şifreli tünel aktif')
                                                    : tr('Browser connection protected',
                                                        'Tarayıcı bağlantısı şifreli'),
                                            child: Icon(
                                              _isIncognitoTab
                                                  ? Icons.visibility_off_outlined
                                                  : _isHomePage
                                                      ? Icons.search_rounded
                                                  : (_isSystemVpnActive
                                                      ? Icons.verified_user_outlined
                                                      : Icons.lock_outline_rounded),
                                              size: 16,
                                              color: _isSystemVpnActive
                                                  ? AetherColors.sageProtected
                                                  : AetherColors.mutedSlateText,
                                            ),
                                          ),
                                        ),
                                      ),
                                      const SizedBox(width: 8),
                                      Expanded(
                                        child: GestureDetector(
                                          behavior: HitTestBehavior.translucent,
                                          onTap: _focusOmnibox,
                                          child: Padding(
                                            padding: const EdgeInsets.only(
                                              right: 8,
                                            ),
                                            child: ClipRect(
                                              child: _buildOmniboxTextField(),
                                            ),
                                          ),
                                        ),
                                      ),
                                      if (_urlController.text.isNotEmpty &&
                                          _urlFocusNode.hasFocus)
                                        AetherPressable(
                                          onTap: () {
                                            _urlController.clear();
                                            setState(() => _suggestions = []);
                                          },
                                          child: const Padding(
                                            padding: EdgeInsets.symmetric(
                                              horizontal: 6,
                                            ),
                                            child: Icon(
                                              Icons.close_rounded,
                                              size: 16,
                                              color:
                                                  AetherColors.mutedSlateText,
                                            ),
                                          ),
                                        ),
                                      const SizedBox(width: 4),
                                      // Dynamic Action Button (Stop Loading / Git / Focus / Refresh)
                                      AnimatedSwitcher(
                                        duration: const Duration(
                                            milliseconds: 180),
                                        transitionBuilder: (child, anim) =>
                                            ScaleTransition(
                                          scale: anim,
                                          child: FadeTransition(
                                              opacity: anim, child: child),
                                        ),
                                        child: _buildDynamicActionButton(),
                                      ),
                                    ],
                                  ),
                                ),

                                const SizedBox(height: 6),

                                // Tier 2: Ergonomic Bottom Navigation Row (Geri, Ana Sayfa, İndirilenler, Ayarlar, Sekmeler)
                                Builder(
                                  builder: (context) {
                                    final activeDl = _downloads
                                        .where((d) =>
                                            d['isCompleted'] != true &&
                                            d['isQuarantinedOrFailed'] != true)
                                        .toList();
                                    final hasFailedDl = _downloads.any(
                                      (d) => d['isQuarantinedOrFailed'] == true,
                                    );
                                    final avgProgress = activeDl.isEmpty
                                        ? 0.0
                                        : activeDl.fold<double>(
                                                0.0,
                                                (sum, d) =>
                                                    sum +
                                                    ((d['progressPercent']
                                                                as num?)
                                                            ?.toDouble() ??
                                                        0.0),
                                              ) /
                                              (activeDl.length * 100.0);

                                    return Row(
                                      mainAxisAlignment:
                                          MainAxisAlignment.spaceAround,
                                      children: [
                                        AetherDockButton(
                                          icon: Icons.arrow_back_ios_new_rounded,
                                          tooltip: tr('Back', 'Geri'),
                                          onTap: () =>
                                              _handleInAppBack(allowExitOnHome: false),
                                        ),
                                        AetherDockButton(
                                          icon: _isHomePage
                                              ? Icons.home_rounded
                                              : Icons.home_outlined,
                                          tooltip: tr('Home', 'Ana Sayfa'),
                                          isActive: _isHomePage,
                                          onTap: _goToHomePage,
                                        ),
                                        AetherDownloadDockButton(
                                          activeCount: activeDl.length,
                                          averageProgress: avgProgress,
                                          hasFailed: hasFailedDl,
                                          onTap: _openDownloadsScreen,
                                        ),
                                        AetherDockButton(
                                          icon: Icons.more_horiz_rounded,
                                          tooltip: tr('Browser tools', 'Tarayıcı araçları'),
                                          onTap: _openBrowserTools,
                                        ),
                                        AetherDockButton(
                                          icon: Icons.settings_outlined,
                                          tooltip: tr('Settings', 'Ayarlar'),
                                          onTap: _openSettingsScreen,
                                        ),
                                        AetherTabCounterButton(
                                          count: _tabs.length,
                                          onTap: () {
                                            _urlFocusNode.unfocus();
                                            _openTabsScreen();
                                          },
                                        ),
                                      ],
                                    );
                                  },
                                ),
                              ],
                            ),
                          ),

                    ],
                  ),

                  // Dedicated Full-Screen Tab Grid Switcher (smooth fade+scale open/close)
                  Positioned.fill(
                    child: IgnorePointer(
                      ignoring: !_isTabsScreenOpen,
                      child: AnimatedSwitcher(
                        duration: const Duration(milliseconds: 220),
                        switchInCurve: Curves.easeOutCubic,
                        switchOutCurve: Curves.easeInCubic,
                        transitionBuilder: (child, anim) {
                          return FadeTransition(
                            opacity: anim,
                            child: ScaleTransition(
                              scale: Tween<double>(
                                begin: 0.96,
                                end: 1.0,
                              ).animate(anim),
                              child: child,
                            ),
                          );
                        },
                        child: _isTabsScreenOpen
                            ? AetherTabsGridScreen(
                                key: const ValueKey('tabs_grid_screen'),
                                tabs: _tabs,
                                activeTabIndex: _activeTabIndex,
                                tabPreviews: _tabPreviews,
                                onSelectTab: (idx) {
                                  _selectTabFromGrid(idx);
                                },
                                onCloseTab: (idx) {
                                  _closeTab(idx);
                                },
                                onNewTab: () {
                                  _addNewTab();
                                },
                                onNewIncognitoTab: _addNewIncognitoTab,
                                onCloseAll: _closeAllNormalTabs,
                                onCloseAllPrivate: _closeAllPrivateTabs,
                                onCloseView: _closeTabsScreen,
                                onOpenSettings: _openSettingsScreen,
                              )
                            : const SizedBox.shrink(),
                      ),
                    ),
                  ),

                // 4. Custom Floating Notification Banner (Strictly No Default SnackBar!)
                Align(
                  alignment: Alignment.topCenter,
                  child: Padding(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 16,
                      vertical: 12,
                    ),
                    child: AnimatedSwitcher(
                      duration: const Duration(milliseconds: 260),
                      transitionBuilder: (child, anim) => SlideTransition(
                        position: Tween<Offset>(
                          begin: const Offset(0, -0.35),
                          end: Offset.zero,
                        ).animate(
                          CurvedAnimation(
                            parent: anim,
                            curve: AetherMotion.easeEnter,
                          ),
                        ),
                        child: FadeTransition(opacity: anim, child: child),
                      ),
                      child: _activeToast != null
                          ? AetherCustomToastCard(
                              key: ValueKey(_activeToast!.timestamp),
                              toast: _activeToast!,
                              onDismiss: () =>
                                  setState(() => _activeToast = null),
                            )
                          : const SizedBox.shrink(),
                    ),
                  ),
                ),
              ],
            );
          },
        ),
      ),
    ),
  );
  }
}
