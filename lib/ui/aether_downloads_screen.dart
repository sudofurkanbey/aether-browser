import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'aether_i18n.dart';
import 'aether_local_player_screen.dart';
import 'aether_theme.dart';
import 'aether_widgets.dart';

class AetherDownloadsScreen extends StatefulWidget {
  final List<Map<String, dynamic>> initialDownloads;
  final List<Map<String, dynamic>> initialStreams;
  final bool initialDownloadToVault;
  final Future<void> Function(bool val) onToggleDownloadToVault;
  final Future<void> Function(String streamId, bool saveToVault)
      onDownloadStream;
  final void Function(Map<String, dynamic> stream)? onOpenQualitySelector;

  const AetherDownloadsScreen({
    super.key,
    required this.initialDownloads,
    required this.initialStreams,
    required this.initialDownloadToVault,
    required this.onToggleDownloadToVault,
    required this.onDownloadStream,
    this.onOpenQualitySelector,
  });

  @override
  State<AetherDownloadsScreen> createState() => _AetherDownloadsScreenState();
}

class _AetherDownloadsScreenState extends State<AetherDownloadsScreen>
    with WidgetsBindingObserver {
  static const MethodChannel _engineChannel =
      MethodChannel('com.aether.browser/engine');

  /// null = Folder Root ('Normal' + 'Gizli' + active/failed queue)
  /// 'normal' = Galeriye açık Downloads/Aether dosyaları
  /// 'vault' = Galeriye kapalı AES-256-GCM şifreli Gizli Kasa
  String? _currentFolder;

  late List<Map<String, dynamic>> _downloads;
  late List<Map<String, dynamic>> _streams;
  late bool _downloadToVaultDefault;

  List<Map<String, dynamic>> _publicFiles = [];
  List<Map<String, dynamic>> _vaultFiles = [];

  bool _vaultPasswordEnabled = false;
  bool _vaultUnlocked = false;
  bool _vaultBiometricEnabled = false;
  bool _canUseBiometric = false;
  int _vaultAutoLockSec = 60;
  bool _biometricAutoTriggeredForVisit = false;
  bool _biometricBusy = false;
  int _lockoutSec = 0;
  int _vaultTotalBytes = 0;

  final TextEditingController _pinController = TextEditingController();
  bool _pinBusy = false;

  final Map<String, Uint8List> _thumbCache = {};
  final Map<String, int> _durationCache = {};
  final Set<String> _thumbInFlight = {};
  final Map<String, int> _thumbAttempts = {};
  final Set<String> _busyFileIds = {};

  Timer? _refreshTimer;
  Timer? _toastTimer;
  AetherToastMessage? _localToast;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _downloads = widget.initialDownloads;
    _streams = widget.initialStreams;
    _downloadToVaultDefault = widget.initialDownloadToVault;
    _refreshData();
    _refreshTimer = Timer.periodic(
      const Duration(seconds: 1),
      (_) => _refreshData(),
    );
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _biometricAutoTriggeredForVisit = false;
      _refreshData();
    }
  }

  void _syncSecureScreen(bool enabled) {
    _engineChannel
        .invokeMethod('setSecureScreenMode', {'enabled': enabled})
        .catchError((_) {});
  }

  void _setCurrentFolder(String? folder) {
    setState(() => _currentFolder = folder);
    _syncSecureScreen(folder == 'vault');
  }

  @override
  void dispose() {
    _syncSecureScreen(false);
    WidgetsBinding.instance.removeObserver(this);
    _refreshTimer?.cancel();
    _toastTimer?.cancel();
    _pinController.dispose();
    super.dispose();
  }

  Future<void> _refreshData() async {
    try {
      final snapRaw = await _engineChannel.invokeMethod<Map>('getSnapshot');
      final vaultRaw = await _engineChannel.invokeMethod<Map>('getVaultData');
      final pubRaw = await _engineChannel.invokeMethod<List>('getPublicDownloads');
      if (!mounted) return;
      setState(() {
        if (snapRaw != null) {
          final snap = Map<String, dynamic>.from(snapRaw);
          _downloads = ((snap['downloads'] as List?) ?? [])
              .map((e) => Map<String, dynamic>.from(e as Map))
              .toList();
          _streams = ((snap['streams'] as List?) ?? [])
              .map((e) => Map<String, dynamic>.from(e as Map))
              .toList();
        }
        if (pubRaw != null) {
          _publicFiles =
              pubRaw.map((e) => Map<String, dynamic>.from(e as Map)).toList();
        }
        if (vaultRaw != null) {
          final vMap = Map<String, dynamic>.from(vaultRaw);
          final status = Map<String, dynamic>.from(
            (vMap['status'] as Map?) ?? {},
          );
          _vaultPasswordEnabled = status['isPasswordEnabled'] == true;
          _vaultBiometricEnabled = status['isBiometricEnabled'] == true;
          _vaultAutoLockSec = (status['autoLockSeconds'] as num?)?.toInt() ?? 60;
          _canUseBiometric = vMap['canUseBiometric'] == true;
          _lockoutSec = (status['lockoutRemainingSec'] as num?)?.toInt() ?? 0;
          _vaultTotalBytes = (status['totalSizeBytes'] as num?)?.toInt() ?? 0;
          if (vMap.containsKey('isVaultUnlocked')) {
            _vaultUnlocked = vMap['isVaultUnlocked'] == true;
          } else if (!_vaultPasswordEnabled) {
            _vaultUnlocked = true;
          }
          _vaultFiles = ((vMap['files'] as List?) ?? [])
              .map((e) => Map<String, dynamic>.from(e as Map))
              .toList();
        }
      });
    } catch (_) {}
  }

  Future<bool> _authenticateBiometric({bool enableMode = false}) async {
    if (_biometricBusy) return false;
    setState(() => _biometricBusy = true);
    try {
      final raw = await _engineChannel.invokeMethod<Map>(
        'authenticateVaultBiometric',
        {'enableMode': enableMode},
      );
      if (!mounted) return false;
      final res = Map<String, dynamic>.from(raw ?? {});
      if (res['ok'] == true) {
        _thumbAttempts.clear();
        setState(() {
          _vaultUnlocked = true;
          if (enableMode) _vaultBiometricEnabled = true;
        });
        await _refreshData();
        _notify(
          enableMode
              ? tr('Biometrics Enabled', 'Biyometrik Kilit Açık')
              : tr('Private Folder Unlocked', 'Gizli Klasör Açıldı'),
          enableMode
              ? tr('Fingerprint / Face unlock is now active.',
                  'Parmak izi / yüz tanıma ile kilit açma aktif edildi.')
              : tr('Encrypted files are ready.',
                  'Şifreli dosyalar çözülmeye hazır.'),
          tone: ToastTone.shieldSuccess,
        );
        return true;
      } else {
        final code = (res['errorCode'] as num?)?.toInt();
        // Error 10 (user cancel) or 13 (negative button): stay quiet
        if (code != 10 && code != 13) {
          final msg = (res['message'] as String?) ?? '';
          if (msg.isNotEmpty) {
            _notify(
              tr('Biometric Verification Failed', 'Biyometrik Doğrulama Başarısız'),
              msg,
              tone: ToastTone.securityWarning,
            );
          }
        }
        return false;
      }
    } catch (_) {
      return false;
    } finally {
      if (mounted) setState(() => _biometricBusy = false);
    }
  }

  void _notify(
    String title,
    String subtitle, {
    ToastTone tone = ToastTone.downloadInfo,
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

  String _formatBytes(int bytes) {
    if (bytes <= 0) return '0.0 MB';
    return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MB';
  }

  String _formatDurationMs(int ms) {
    if (ms <= 0) return '';
    final totalSec = ms ~/ 1000;
    final h = totalSec ~/ 3600;
    final m = (totalSec % 3600) ~/ 60;
    final s = totalSec % 60;
    if (h > 0) {
      return '$h:${m.toString().padLeft(2, '0')}:${s.toString().padLeft(2, '0')}';
    }
    return '${m.toString().padLeft(2, '0')}:${s.toString().padLeft(2, '0')}';
  }

  void _scheduleThumbnailLoad({
    required String key,
    required bool isVault,
    required String idOrUri,
    String mimeType = 'video/mp4',
  }) {
    if (_thumbCache.containsKey(key)) return;
    if (_thumbInFlight.contains(key)) return;
    if ((_thumbAttempts[key] ?? 0) >= 2) return;
    if (isVault && !_vaultUnlocked) return;
    _thumbInFlight.add(key);
    _thumbAttempts[key] = (_thumbAttempts[key] ?? 0) + 1;
    Future.microtask(() async {
      try {
        final raw = await _engineChannel.invokeMethod<Map>('getMediaThumbnail', {
          'isVault': isVault,
          'id': idOrUri,
          'uri': idOrUri,
          'mimeType': mimeType,
        });
        if (!mounted || raw == null) return;
        final b64 = raw['thumbB64'] as String?;
        final durMs = (raw['durationMs'] as num?)?.toInt() ?? 0;
        Uint8List? decoded;
        if (b64 != null && b64.isNotEmpty) {
          decoded = base64Decode(b64);
        }
        if (mounted && (decoded != null || durMs > 0)) {
          setState(() {
            if (decoded != null) _thumbCache[key] = decoded;
            if (durMs > 0) _durationCache[key] = durMs;
          });
        }
      } catch (_) {
      } finally {
        _thumbInFlight.remove(key);
      }
    });
  }

  Future<void> _openMediaInAppPlayer({
    required String title,
    required bool isVault,
    required String idOrUri,
    required String mimeType,
  }) async {
    final isImage = mimeType.toLowerCase().startsWith('image/');
    await Navigator.of(context).push(
      PageRouteBuilder<void>(
        transitionDuration: const Duration(milliseconds: 220),
        reverseTransitionDuration: const Duration(milliseconds: 180),
        pageBuilder: (_, __, ___) => isImage
            ? AetherLocalImageViewerScreen(
                title: title,
                isVault: isVault,
                idOrUri: idOrUri,
              )
            : AetherLocalPlayerScreen(
                title: title,
                isVault: isVault,
                idOrUri: idOrUri,
                mimeType: mimeType,
              ),
        transitionsBuilder: (_, anim, __, child) => FadeTransition(
          opacity: CurvedAnimation(parent: anim, curve: Curves.easeOutCubic),
          child: child,
        ),
      ),
    );
  }

  int _totalPublicBytes() {
    int total = 0;
    for (final f in _publicFiles) {
      total += (f['sizeBytes'] as num?)?.toInt() ?? 0;
    }
    return total;
  }

  void _handleBack() {
    if (_currentFolder != null) {
      _setCurrentFolder(null);
    } else {
      Navigator.of(context).pop();
    }
  }

  Future<void> _verifyVaultPin() async {
    final pin = _pinController.text.trim();
    if (pin.isEmpty || _pinBusy) return;
    setState(() => _pinBusy = true);
    try {
      final raw = await _engineChannel.invokeMethod<Map>(
        'verifyVaultPassword',
        {'pin': pin},
      );
      if (!mounted) return;
      final res = Map<String, dynamic>.from(raw ?? {});
      if (res['ok'] == true) {
        _pinController.clear();
        _thumbAttempts.clear();
        setState(() => _vaultUnlocked = true);
        _notify(
          tr('Private Folder Unlocked', 'Gizli Klasör Açıldı'),
          tr('Encrypted files are ready.', 'Şifreli dosyalar çözülmeye hazır.'),
          tone: ToastTone.shieldSuccess,
        );
        await _refreshData();
      } else {
        _notify(
          tr('Access Denied', 'Erişim Reddedildi'),
          (res['message'] as String?) ??
              tr('Incorrect password.', 'Hatalı parola.'),
          tone: ToastTone.securityWarning,
        );
        await _refreshData();
      }
    } finally {
      if (mounted) setState(() => _pinBusy = false);
    }
  }

  Future<void> _showPasswordSetupDialog({bool disableMode = false}) async {
    final currentCtrl = TextEditingController();
    final newCtrl = TextEditingController();
    String? errorMsg;
    bool busy = false;

    await showDialog<void>(
      context: context,
      barrierColor: Colors.black.withOpacity(0.75),
      builder: (ctx) {
        return StatefulBuilder(
          builder: (context, setDlgState) {
            return AlertDialog(
              backgroundColor: AetherColors.consoleBg,
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(AetherRadius.lg),
                side: const BorderSide(color: AetherColors.glassBorder),
              ),
              title: Text(
                disableMode
                    ? tr('Remove Private Folder Password', 'Gizli Klasör Parolasını Kaldır')
                    : (_vaultPasswordEnabled
                        ? tr('Change Private Folder Password', 'Gizli Klasör Parolasını Değiştir')
                        : tr('Create Private Folder Password', 'Gizli Klasör Parolası Oluştur')),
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
                  Text(
                    disableMode
                        ? tr('Enter your current password to disable protection.',
                            'Parola korumasını kapatmak için mevcut parolayı gir.')
                        : tr('Set a password of at least 4 characters. Files always remain hidden from the gallery.',
                            'En az 4 karakterlik parola belirle. Dosyalar galeride her koşulda gizli kalır.'),
                    style: const TextStyle(
                      fontSize: 12.5,
                      color: AetherColors.mutedSlateText,
                    ),
                  ),
                  const SizedBox(height: 14),
                  if (_vaultPasswordEnabled) ...[
                    TextField(
                      controller: currentCtrl,
                      obscureText: true,
                      autocorrect: false,
                      enableSuggestions: false,
                      enableIMEPersonalizedLearning: false,
                      style: const TextStyle(
                        fontSize: 14,
                        color: AetherColors.alabasterText,
                      ),
                      decoration: InputDecoration(
                        hintText: tr('Current password', 'Mevcut parola'),
                        hintStyle:
                            const TextStyle(color: AetherColors.subtleText),
                        filled: true,
                        fillColor: AetherColors.graphiteSurface,
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                          borderSide:
                              const BorderSide(color: AetherColors.glassBorder),
                        ),
                      ),
                    ),
                    const SizedBox(height: 10),
                  ],
                  if (!disableMode)
                    TextField(
                      controller: newCtrl,
                      obscureText: true,
                      autocorrect: false,
                      enableSuggestions: false,
                      enableIMEPersonalizedLearning: false,
                      style: const TextStyle(
                        fontSize: 14,
                        color: AetherColors.alabasterText,
                      ),
                      decoration: InputDecoration(
                        hintText: tr('New password (min 4 chars)',
                            'Yeni parola (min 4 karakter)'),
                        hintStyle:
                            const TextStyle(color: AetherColors.subtleText),
                        filled: true,
                        fillColor: AetherColors.graphiteSurface,
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                          borderSide:
                              const BorderSide(color: AetherColors.glassBorder),
                        ),
                      ),
                    ),
                  if (errorMsg != null) ...[
                    const SizedBox(height: 8),
                    Text(
                      errorMsg!,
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
                  onPressed: busy ? null : () => Navigator.of(ctx).pop(),
                  child: Text(
                    tr('Cancel', 'Vazgeç'),
                    style: const TextStyle(color: AetherColors.mutedSlateText),
                  ),
                ),
                ElevatedButton(
                  style: ElevatedButton.styleFrom(
                    backgroundColor: disableMode
                        ? AetherColors.terracottaDanger
                        : AetherColors.primaryAction,
                    foregroundColor: disableMode
                        ? Colors.white
                        : AetherColors.primaryActionInk,
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(AetherRadius.sm),
                    ),
                  ),
                  onPressed: busy
                      ? null
                      : () async {
                          setDlgState(() {
                            busy = true;
                            errorMsg = null;
                          });
                          try {
                            final Map? raw;
                            if (disableMode) {
                              raw = await _engineChannel.invokeMethod<Map>(
                                'disableVaultPassword',
                                {'currentPin': currentCtrl.text},
                              );
                            } else {
                              raw = await _engineChannel.invokeMethod<Map>(
                                'setVaultPassword',
                                {
                                  'newPin': newCtrl.text,
                                  'currentPin': currentCtrl.text,
                                },
                              );
                            }
                            final res = Map<String, dynamic>.from(raw ?? {});
                            if (res['ok'] == true) {
                              if (ctx.mounted) Navigator.of(ctx).pop();
                              await _refreshData();
                              _notify(
                                tr('Vault Security', 'Kasa Güvenliği'),
                                (res['message'] as String?) ??
                                    tr('Updated.', 'Güncellendi.'),
                                tone: ToastTone.shieldSuccess,
                              );
                            } else {
                              setDlgState(() {
                                busy = false;
                                errorMsg = (res['message'] as String?) ??
                                    tr('Action failed.', 'İşlem başarısız.');
                              });
                            }
                          } catch (_) {
                            setDlgState(() {
                              busy = false;
                              errorMsg = tr('An error occurred.', 'Bir hata oluştu.');
                            });
                          }
                        },
                  child: Text(disableMode
                      ? tr('Remove', 'Kaldır')
                      : tr('Save', 'Kaydet')),
                ),
              ],
            );
          },
        );
      },
    );

    currentCtrl.dispose();
    newCtrl.dispose();
  }

  void _openThreeDotSheet() {
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: AetherColors.consoleBg,
      barrierColor: Colors.black.withOpacity(0.72),
      shape: const RoundedRectangleBorder(
        borderRadius:
            BorderRadius.vertical(top: Radius.circular(AetherRadius.xl)),
      ),
      builder: (ctx) {
        return StatefulBuilder(
          builder: (context, setModalState) {
            final lockOptions = <(int, String)>[
              (0, tr('Immediate', 'Hemen')),
              (60, tr('1 min', '1 dk')),
              (300, tr('5 min', '5 dk')),
              (-1, tr('Off', 'Kapalı')),
            ];
            return SafeArea(
              child: ConstrainedBox(
                constraints: BoxConstraints(
                  maxHeight: MediaQuery.sizeOf(context).height * 0.82,
                ),
                child: SingleChildScrollView(
                  physics: const BouncingScrollPhysics(),
                  padding: const EdgeInsets.fromLTRB(18, 12, 18, 22),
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
                      const SizedBox(height: 16),
                      Text(
                        tr('Download & Vault Options',
                            'İndirme ve Kasa Seçenekleri'),
                        style: const TextStyle(
                          fontSize: 16,
                          fontWeight: FontWeight.w700,
                          color: AetherColors.alabasterText,
                        ),
                      ),
                      const SizedBox(height: 12),
                      Container(
                        padding: const EdgeInsets.all(13),
                        decoration: BoxDecoration(
                          color: AetherColors.graphiteSurface,
                          borderRadius:
                              BorderRadius.circular(AetherRadius.md),
                          border: Border.all(color: AetherColors.glassBorder),
                        ),
                        child: Row(
                          children: [
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    tr('Download directly to Private',
                                        'Doğrudan Gizli\'ye indir'),
                                    style: const TextStyle(
                                      fontSize: 13.5,
                                      fontWeight: FontWeight.w600,
                                      color: AetherColors.alabasterText,
                                    ),
                                  ),
                                  const SizedBox(height: 2),
                                  Text(
                                    tr('Encrypts new downloads in a gallery-hidden folder.',
                                        'Yeni indirmeleri galeriye kapalı klasöre şifreler.'),
                                    style: const TextStyle(
                                      fontSize: 11.5,
                                      color: AetherColors.mutedSlateText,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 8),
                            AetherSwitch(
                              value: _downloadToVaultDefault,
                              onChanged: (val) async {
                                setState(() => _downloadToVaultDefault = val);
                                setModalState(() {});
                                await widget.onToggleDownloadToVault(val);
                              },
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(height: 10),
                      _buildMenuActionTile(
                        icon: _vaultPasswordEnabled
                            ? Icons.password_rounded
                            : Icons.lock_outline_rounded,
                        label: _vaultPasswordEnabled
                            ? tr('Change Private folder password',
                                'Gizli klasör parolasını değiştir')
                            : tr('Set Private folder password (Optional)',
                                'Gizli klasör parolası oluştur (Opsiyonel)'),
                        onTap: () {
                          Navigator.of(ctx).pop();
                          _showPasswordSetupDialog(disableMode: false);
                        },
                      ),
                      if (_vaultPasswordEnabled) ...[
                        if (_canUseBiometric && _vaultUnlocked) ...[
                          const SizedBox(height: 10),
                          Container(
                            padding: const EdgeInsets.all(13),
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
                                  Icons.fingerprint_rounded,
                                  size: 20,
                                  color: AetherColors.sageProtected,
                                ),
                                const SizedBox(width: 11),
                                Expanded(
                                  child: Column(
                                    crossAxisAlignment:
                                        CrossAxisAlignment.start,
                                    children: [
                                      Text(
                                        tr('Biometric unlock',
                                            'Biyometrik kilit açma'),
                                        style: const TextStyle(
                                          fontSize: 13.5,
                                          fontWeight: FontWeight.w600,
                                          color: AetherColors.alabasterText,
                                        ),
                                      ),
                                      const SizedBox(height: 2),
                                      Text(
                                        tr('Fingerprint or face unlock for Private Vault.',
                                            'Gizli Kasa için parmak izi veya yüz tanıma.'),
                                        style: const TextStyle(
                                          fontSize: 11.5,
                                          color: AetherColors.mutedSlateText,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                const SizedBox(width: 8),
                                AetherSwitch(
                                  value: _vaultBiometricEnabled,
                                  onChanged: (val) async {
                                    if (val) {
                                      Navigator.of(ctx).pop();
                                      await _authenticateBiometric(
                                          enableMode: true);
                                    } else {
                                      await _engineChannel.invokeMethod(
                                        'setVaultBiometric',
                                        {'enabled': false},
                                      );
                                      setState(
                                          () => _vaultBiometricEnabled = false);
                                      setModalState(() {});
                                    }
                                  },
                                ),
                              ],
                            ),
                          ),
                        ],
                        if (_vaultUnlocked) ...[
                          const SizedBox(height: 10),
                          Container(
                            padding: const EdgeInsets.all(13),
                            decoration: BoxDecoration(
                              color: AetherColors.graphiteSurface,
                              borderRadius:
                                  BorderRadius.circular(AetherRadius.md),
                              border:
                                  Border.all(color: AetherColors.glassBorder),
                            ),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  tr('Auto-lock in background',
                                      'Arka planda otomatik kilitleme'),
                                  style: const TextStyle(
                                    fontSize: 13.5,
                                    fontWeight: FontWeight.w600,
                                    color: AetherColors.alabasterText,
                                  ),
                                ),
                                const SizedBox(height: 8),
                                Wrap(
                                  spacing: 8,
                                  runSpacing: 8,
                                  children: lockOptions.map((opt) {
                                    final selected =
                                        _vaultAutoLockSec == opt.$1;
                                    return AetherPressable(
                                      enableHaptics: true,
                                      onTap: () async {
                                        setState(
                                            () => _vaultAutoLockSec = opt.$1);
                                        setModalState(() {});
                                        await _engineChannel.invokeMethod(
                                          'setVaultAutoLock',
                                          {'seconds': opt.$1},
                                        );
                                      },
                                      child: Container(
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 12,
                                          vertical: 7,
                                        ),
                                        decoration: BoxDecoration(
                                          color: selected
                                              ? AetherColors.primaryAction
                                              : AetherColors.elevatedCard,
                                          borderRadius: BorderRadius.circular(
                                              AetherRadius.sm),
                                          border: Border.all(
                                            color: selected
                                                ? AetherColors.primaryAction
                                                : AetherColors.glassBorder,
                                          ),
                                        ),
                                        child: Text(
                                          opt.$2,
                                          style: TextStyle(
                                            fontSize: 12,
                                            fontWeight: FontWeight.w600,
                                            color: selected
                                                ? AetherColors.primaryActionInk
                                                : AetherColors.alabasterText,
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
                        const SizedBox(height: 8),
                        _buildMenuActionTile(
                          icon: Icons.lock_open_rounded,
                          label: tr('Remove Private folder password',
                              'Gizli klasör parolasını kaldır'),
                          isDanger: true,
                          onTap: () {
                            Navigator.of(ctx).pop();
                            _showPasswordSetupDialog(disableMode: true);
                          },
                        ),
                        if (_vaultUnlocked) ...[
                          const SizedBox(height: 8),
                          _buildMenuActionTile(
                            icon: Icons.lock_rounded,
                            label: tr('Lock Private folder now',
                                'Gizli klasörü hemen kilitle'),
                            onTap: () async {
                              Navigator.of(ctx).pop();
                              await _engineChannel
                                  .invokeMethod('lockVaultPreview');
                              setState(() => _vaultUnlocked = false);
                              _notify(
                                tr('Private Folder Locked',
                                    'Gizli Klasör Kilitlendi'),
                                tr('Preview cache cleared.',
                                    'Önizleme önbelleği temizlendi.'),
                              );
                            },
                          ),
                        ],
                      ],
                      const SizedBox(height: 8),
                      _buildMenuActionTile(
                        icon: Icons.folder_open_rounded,
                        label: tr('Open system Downloads folder',
                            'Sistem İndirilenler klasörünü aç'),
                        onTap: () {
                          Navigator.of(ctx).pop();
                          _engineChannel.invokeMethod('openDownloadsFolder');
                        },
                      ),
                    ],
                  ),
                ),
              ),
            );
          },
        );
      },
    );
  }

  Widget _buildMenuActionTile({
    required IconData icon,
    required String label,
    required VoidCallback onTap,
    bool isDanger = false,
  }) {
    return AetherPressable(
      enableHaptics: true,
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 13),
        decoration: BoxDecoration(
          color: AetherColors.graphiteSurface,
          borderRadius: BorderRadius.circular(AetherRadius.md),
          border: Border.all(color: AetherColors.glassBorder),
        ),
        child: Row(
          children: [
            Icon(
              icon,
              size: 18,
              color: isDanger
                  ? AetherColors.terracottaDanger
                  : AetherColors.alabasterText,
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Text(
                label,
                style: TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.w600,
                  color: isDanger
                      ? AetherColors.terracottaDanger
                      : AetherColors.alabasterText,
                ),
              ),
            ),
            const Icon(
              Icons.chevron_right_rounded,
              size: 18,
              color: AetherColors.subtleText,
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final String titleText;
    final String subtitleText;
    if (_currentFolder == 'normal') {
      titleText = tr('Normal Folder', 'Normal Klasör');
      subtitleText = tr(
        'Visible in gallery · ${_publicFiles.length} files (${_formatBytes(_totalPublicBytes())})',
        'Galeriye açık · ${_publicFiles.length} dosya (${_formatBytes(_totalPublicBytes())})',
      );
    } else if (_currentFolder == 'vault') {
      titleText = tr('Private Folder', 'Gizli Klasör');
      subtitleText = tr(
        'Hidden from gallery · ${_vaultFiles.length} files (${_formatBytes(_vaultTotalBytes)})',
        'Galeriye kapalı · ${_vaultFiles.length} dosya (${_formatBytes(_vaultTotalBytes)})',
      );
    } else {
      titleText = tr('Downloads', 'İndirilenler');
      subtitleText = tr(
        'Choose a folder to view your files',
        'Klasör seçerek dosyalarına ulaş',
      );
    }

    return PopScope(
      canPop: _currentFolder == null,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop && _currentFolder != null) {
          _setCurrentFolder(null);
        }
      },
      child: Scaffold(
        backgroundColor: AetherColors.obsidianBg,
        body: SafeArea(
          child: Stack(
            children: [
              Column(
                children: [
                  // Top Bar
                  Container(
                    padding: const EdgeInsets.fromLTRB(12, 10, 12, 12),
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
                          onTap: _handleBack,
                          child: Container(
                            width: 38,
                            height: 38,
                            decoration: BoxDecoration(
                              color: AetherColors.graphiteSurface,
                              shape: BoxShape.circle,
                              border:
                                  Border.all(color: AetherColors.glassBorder),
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
                                titleText,
                                style: const TextStyle(
                                  fontSize: 18,
                                  fontWeight: FontWeight.w700,
                                  letterSpacing: -0.4,
                                  color: AetherColors.alabasterText,
                                ),
                              ),
                              Text(
                                subtitleText,
                                style: const TextStyle(
                                  fontSize: 12,
                                  color: AetherColors.mutedSlateText,
                                ),
                              ),
                            ],
                          ),
                        ),
                        AetherPressable(
                          enableHaptics: true,
                          onTap: _openThreeDotSheet,
                          child: Container(
                            width: 38,
                            height: 38,
                            decoration: BoxDecoration(
                              color: AetherColors.graphiteSurface,
                              shape: BoxShape.circle,
                              border:
                                  Border.all(color: AetherColors.glassBorder),
                            ),
                            child: const Icon(
                              Icons.more_vert_rounded,
                              size: 19,
                              color: AetherColors.alabasterText,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),

                  Expanded(
                    child: AnimatedSwitcher(
                      duration: const Duration(milliseconds: 220),
                      child: _buildFolderBody(),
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
      ),
    );
  }

  Widget _buildFolderBody() {
    if (_currentFolder == 'normal') {
      return _buildNormalFolderView();
    }
    if (_currentFolder == 'vault') {
      return _buildVaultFolderView();
    }
    return _buildRootFoldersView();
  }

  Widget _buildRootFoldersView() {
    final activeTasks = _downloads
        .where((d) =>
            d['isCompleted'] != true && d['isQuarantinedOrFailed'] != true)
        .toList();
    final completedTasks =
        _downloads.where((d) => d['isCompleted'] == true).toList();
    final failedTasks =
        _downloads.where((d) => d['isQuarantinedOrFailed'] == true).toList();

    return LayoutBuilder(
      key: const ValueKey('downloads_root_folders'),
      builder: (context, constraints) {
        final maxW = constraints.maxWidth > 580 ? 580.0 : constraints.maxWidth;
        return SingleChildScrollView(
          physics: const BouncingScrollPhysics(),
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 18),
          child: Center(
            child: SizedBox(
              width: maxW,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  // Two Folder Tiles Side-by-Side: Normal & Private
                  Row(
                    children: [
                      Expanded(
                        child: _buildFolderCard(
                          icon: Icons.folder_outlined,
                          title: 'Normal',
                          subtitle: tr(
                            'Gallery-visible · ${_publicFiles.length} files',
                            'Galeriye açık · ${_publicFiles.length} dosya',
                          ),
                          meta: _formatBytes(_totalPublicBytes()),
                          isAccent: false,
                          onTap: () {
                            _thumbAttempts.clear();
                            _setCurrentFolder('normal');
                          },
                        ),
                      ),
                      const SizedBox(width: 12),
                      Expanded(
                        child: _buildFolderCard(
                          icon: _vaultPasswordEnabled
                              ? Icons.lock_outline_rounded
                              : Icons.visibility_off_outlined,
                          title: tr('Private', 'Gizli'),
                          subtitle: _vaultPasswordEnabled
                              ? tr('Locked · ${_vaultFiles.length} files',
                                  'Parolalı · ${_vaultFiles.length} dosya')
                              : tr('Encrypted · ${_vaultFiles.length} files',
                                  'Şifreli · ${_vaultFiles.length} dosya'),
                          meta: _formatBytes(_vaultTotalBytes),
                          isAccent: true,
                          onTap: () {
                            _thumbAttempts.clear();
                            _biometricAutoTriggeredForVisit = false;
                            _setCurrentFolder('vault');
                          },
                        ),
                      ),
                    ],
                  ),

                  // Ongoing Active Downloads (ONLY visible when downloading!)
                  if (activeTasks.isNotEmpty) ...[
                    const SizedBox(height: 22),
                    Text(
                      tr('ACTIVE DOWNLOADS', 'DEVAM EDEN İNDİRMELER'),
                      style: const TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11,
                        fontWeight: FontWeight.w600,
                        letterSpacing: 0.8,
                        color: AetherColors.mutedSlateText,
                      ),
                    ),
                    const SizedBox(height: 8),
                    ...activeTasks.map((d) {
                      final taskId = (d['id'] as String?) ?? '';
                      final name = (d['fileName'] as String?) ??
                          tr('file', 'dosya');
                      final status = (d['statusLabel'] as String?) ?? '';
                      final pct = (d['progressPercent'] as num?)?.toInt() ?? 0;
                      final isPaused = d['isPaused'] == true;
                      return Container(
                        margin: const EdgeInsets.only(bottom: 8),
                        padding: const EdgeInsets.all(14),
                        decoration: BoxDecoration(
                          color: AetherColors.graphiteSurface,
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                          border: Border.all(
                            color: isPaused
                                ? AetherColors.ochreWarning.withOpacity(0.45)
                                : AetherColors.glassBorder,
                          ),
                        ),
                        child: Row(
                          children: [
                            SizedBox(
                              width: 34,
                              height: 34,
                              child: Stack(
                                alignment: Alignment.center,
                                children: [
                                  CircularProgressIndicator(
                                    value: (pct / 100.0).clamp(0.06, 0.99),
                                    strokeWidth: 2.2,
                                    backgroundColor: AetherColors.elevatedCard,
                                    color: isPaused
                                        ? AetherColors.ochreWarning
                                        : AetherColors.alabasterText,
                                  ),
                                  Text(
                                    '$pct',
                                    style: TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 10,
                                      fontWeight: FontWeight.w700,
                                      color: isPaused
                                          ? AetherColors.ochreWarning
                                          : AetherColors.alabasterText,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 12),
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    name,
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
                                    status,
                                    style: TextStyle(
                                      fontSize: 12,
                                      color: isPaused
                                          ? AetherColors.ochreWarning
                                          : AetherColors.mutedSlateText,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 6),
                            AetherPressable(
                              enableHaptics: true,
                              onTap: () async {
                                await _engineChannel.invokeMethod(
                                  isPaused ? 'resumeDownload' : 'pauseDownload',
                                  {'id': taskId},
                                );
                                await _refreshData();
                              },
                              child: Container(
                                width: 32,
                                height: 32,
                                decoration: BoxDecoration(
                                  color: AetherColors.elevatedCard,
                                  borderRadius:
                                      BorderRadius.circular(AetherRadius.sm),
                                  border: Border.all(
                                    color: isPaused
                                        ? AetherColors.sageProtected
                                            .withOpacity(0.55)
                                        : AetherColors.glassBorder,
                                  ),
                                ),
                                child: Icon(
                                  isPaused
                                      ? Icons.play_arrow_rounded
                                      : Icons.pause_rounded,
                                  size: 18,
                                  color: isPaused
                                      ? AetherColors.sageProtected
                                      : AetherColors.alabasterText,
                                ),
                              ),
                            ),
                            const SizedBox(width: 6),
                            AetherPressable(
                              enableHaptics: true,
                              onTap: () async {
                                await _engineChannel.invokeMethod(
                                  'cancelDownload',
                                  {'id': taskId},
                                );
                                await _refreshData();
                              },
                              child: Container(
                                width: 32,
                                height: 32,
                                decoration: BoxDecoration(
                                  color: AetherColors.terracottaDangerSoft,
                                  borderRadius:
                                      BorderRadius.circular(AetherRadius.sm),
                                  border: Border.all(
                                    color: AetherColors.terracottaDanger
                                        .withOpacity(0.45),
                                  ),
                                ),
                                child: const Icon(
                                  Icons.close_rounded,
                                  size: 16,
                                  color: AetherColors.terracottaDanger,
                                ),
                              ),
                            ),
                          ],
                        ),
                      );
                    }),
                  ],

                  // Completed Recent Downloads (Immediate confirmation + Play button)
                  if (completedTasks.isNotEmpty) ...[
                    const SizedBox(height: 18),
                    Text(
                      tr('COMPLETED DOWNLOADS', 'TAMAMLANAN İNDİRMELER'),
                      style: const TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11,
                        fontWeight: FontWeight.w600,
                        letterSpacing: 0.8,
                        color: AetherColors.sageProtected,
                      ),
                    ),
                    const SizedBox(height: 8),
                    ...completedTasks.map((d) {
                      final taskId = (d['id'] as String?) ?? '';
                      final name = (d['fileName'] as String?) ??
                          tr('file', 'dosya');
                      final status = (d['statusLabel'] as String?) ?? '';
                      return Container(
                        margin: const EdgeInsets.only(bottom: 8),
                        padding: const EdgeInsets.all(13),
                        decoration: BoxDecoration(
                          color: AetherColors.graphiteSurface,
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                          border: Border.all(
                            color: AetherColors.sageProtected.withOpacity(0.45),
                          ),
                        ),
                        child: Row(
                          children: [
                            Container(
                              width: 24,
                              height: 24,
                              decoration: const BoxDecoration(
                                color: AetherColors.sageProtected,
                                shape: BoxShape.circle,
                              ),
                              child: const Icon(
                                Icons.check_rounded,
                                size: 15,
                                color: AetherColors.obsidianBg,
                              ),
                            ),
                            const SizedBox(width: 11),
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    name,
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                    style: const TextStyle(
                                      fontSize: 13,
                                      fontWeight: FontWeight.w600,
                                      color: AetherColors.alabasterText,
                                    ),
                                  ),
                                  const SizedBox(height: 2),
                                  Text(
                                    status,
                                    style: const TextStyle(
                                      fontSize: 11.5,
                                      color: AetherColors.sageProtected,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 6),
                            AetherPressable(
                              enableHaptics: true,
                              onTap: () => _engineChannel.invokeMethod(
                                'openDownloadedFile',
                                {'id': taskId},
                              ),
                              child: Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 10,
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
                                    fontSize: 11.5,
                                    fontWeight: FontWeight.w600,
                                    color: AetherColors.primaryActionInk,
                                  ),
                                ),
                              ),
                            ),
                            const SizedBox(width: 4),
                            AetherPressable(
                              onTap: () async {
                                await _engineChannel.invokeMethod(
                                  'dismissDownloadTask',
                                  {'id': taskId},
                                );
                                await _refreshData();
                              },
                              child: const Padding(
                                padding: EdgeInsets.all(6),
                                child: Icon(
                                  Icons.close_rounded,
                                  size: 16,
                                  color: AetherColors.mutedSlateText,
                                ),
                              ),
                            ),
                          ],
                        ),
                      );
                    }),
                  ],

                  // Failed Downloads (Red X badge + clear all / dismiss buttons)
                  if (failedTasks.isNotEmpty) ...[
                    const SizedBox(height: 18),
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        Text(
                          tr('FAILED DOWNLOADS', 'HATALI İNDİRMELER'),
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            fontWeight: FontWeight.w600,
                            letterSpacing: 0.8,
                            color: AetherColors.terracottaDanger,
                          ),
                        ),
                        AetherPressable(
                          onTap: () async {
                            await _engineChannel.invokeMethod(
                              'clearFailedDownloads',
                            );
                            await _refreshData();
                          },
                          child: Padding(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 6,
                              vertical: 2,
                            ),
                            child: Text(
                              tr('Clear', 'Temizle'),
                              style: const TextStyle(
                                fontSize: 11.5,
                                fontWeight: FontWeight.w600,
                                color: AetherColors.mutedSlateText,
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    ...failedTasks.map((d) {
                      final taskId = (d['id'] as String?) ?? '';
                      final name = (d['fileName'] as String?) ??
                          tr('file', 'dosya');
                      final status = (d['statusLabel'] as String?) ?? '';
                      final canResume = d['canResume'] == true;
                      return Container(
                        margin: const EdgeInsets.only(bottom: 8),
                        padding: const EdgeInsets.all(13),
                        decoration: BoxDecoration(
                          color: AetherColors.graphiteSurface,
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                          border: Border.all(
                            color:
                                AetherColors.terracottaDanger.withOpacity(0.5),
                          ),
                        ),
                        child: Row(
                          children: [
                            Container(
                              width: 24,
                              height: 24,
                              decoration: const BoxDecoration(
                                color: AetherColors.terracottaDanger,
                                shape: BoxShape.circle,
                              ),
                              child: const Icon(
                                Icons.close_rounded,
                                size: 14,
                                color: Colors.white,
                              ),
                            ),
                            const SizedBox(width: 11),
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    name,
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                    style: const TextStyle(
                                      fontSize: 13,
                                      fontWeight: FontWeight.w600,
                                      color: AetherColors.alabasterText,
                                    ),
                                  ),
                                  const SizedBox(height: 2),
                                  Text(
                                    status,
                                    style: const TextStyle(
                                      fontSize: 11.5,
                                      color: AetherColors.terracottaDanger,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            if (canResume) ...[
                              const SizedBox(width: 6),
                              AetherPressable(
                                enableHaptics: true,
                                onTap: () async {
                                  await _engineChannel.invokeMethod(
                                    'resumeDownload',
                                    {'id': taskId},
                                  );
                                  await _refreshData();
                                },
                                child: Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 10,
                                    vertical: 6,
                                  ),
                                  decoration: BoxDecoration(
                                    color: AetherColors.sageProtectedSoft,
                                    borderRadius: BorderRadius.circular(
                                        AetherRadius.sm),
                                    border: Border.all(
                                      color: AetherColors.sageProtected
                                          .withOpacity(0.55),
                                    ),
                                  ),
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      const Icon(
                                        Icons.refresh_rounded,
                                        size: 13,
                                        color: AetherColors.sageProtected,
                                      ),
                                      const SizedBox(width: 4),
                                      Text(
                                        tr('Resume', 'Devam Et'),
                                        style: const TextStyle(
                                          fontSize: 11,
                                          fontWeight: FontWeight.w600,
                                          color: AetherColors.sageProtected,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                              ),
                            ],
                            AetherPressable(
                              onTap: () async {
                                await _engineChannel.invokeMethod(
                                  'dismissDownloadTask',
                                  {'id': taskId},
                                );
                                await _refreshData();
                              },
                              child: const Padding(
                                padding: EdgeInsets.all(6),
                                child: Icon(
                                  Icons.delete_outline_rounded,
                                  size: 18,
                                  color: AetherColors.mutedSlateText,
                                ),
                              ),
                            ),
                          ],
                        ),
                      );
                    }),
                  ],

                  // Live Streams Detected on Active Tab (when available)
                  if (_streams.isNotEmpty) ...[
                    const SizedBox(height: 20),
                    Text(
                      tr('MEDIA STREAMS ON PAGE', 'SAYFADAKİ MEDYA AKIŞLARI'),
                      style: const TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11,
                        fontWeight: FontWeight.w600,
                        letterSpacing: 0.8,
                        color: AetherColors.mutedSlateText,
                      ),
                    ),
                    const SizedBox(height: 8),
                    ..._streams.map((s) {
                      final id = (s['id'] as String?) ?? '';
                      final title = (s['title'] as String?) ?? 'Video';
                      final badge = (s['badge'] as String?) ?? 'MP4';
                      final mb = (s['exactSizeMb'] as num?)?.toDouble() ?? 0.0;
                      return Container(
                        margin: const EdgeInsets.only(bottom: 8),
                        padding: const EdgeInsets.all(13),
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
                                  const SizedBox(height: 3),
                                  Text(
                                    mb > 0.2
                                        ? '$badge · ${mb.toStringAsFixed(1)} MB'
                                        : badge,
                                    style: const TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 11,
                                      color: AetherColors.sageProtected,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 8),
                            AetherPressable(
                              enableHaptics: true,
                              onTap: () {
                                if (widget.onOpenQualitySelector != null) {
                                  widget.onOpenQualitySelector!(s);
                                } else {
                                  widget.onDownloadStream(
                                    id,
                                    _downloadToVaultDefault,
                                  );
                                }
                              },
                              child: Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 12,
                                  vertical: 8,
                                ),
                                decoration: BoxDecoration(
                                  color: AetherColors.primaryAction,
                                  borderRadius:
                                      BorderRadius.circular(AetherRadius.sm),
                                ),
                                child: Text(
                                  tr('Download', 'İndir'),
                                  style: const TextStyle(
                                    fontSize: 12,
                                    fontWeight: FontWeight.w600,
                                    color: AetherColors.primaryActionInk,
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ),
                      );
                    }),
                  ],
                ],
              ),
            ),
          ),
        );
      },
    );
  }

  Widget _buildFolderCard({
    required IconData icon,
    required String title,
    required String subtitle,
    required String meta,
    required bool isAccent,
    required VoidCallback onTap,
  }) {
    return AetherPressable(
      enableHaptics: true,
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.all(16),
        decoration: BoxDecoration(
          color: AetherColors.graphiteSurface,
          borderRadius: BorderRadius.circular(AetherRadius.lg),
          border: Border.all(
            color: isAccent
                ? AetherColors.sageProtected.withOpacity(0.45)
                : AetherColors.glassBorder,
          ),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [
                Container(
                  width: 42,
                  height: 42,
                  decoration: BoxDecoration(
                    color: isAccent
                        ? AetherColors.sageProtectedSoft
                        : AetherColors.elevatedCard,
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(
                      color: isAccent
                          ? AetherColors.sageProtected.withOpacity(0.4)
                          : AetherColors.glassBorder,
                    ),
                  ),
                  child: Icon(
                    icon,
                    size: 21,
                    color: isAccent
                        ? AetherColors.sageProtected
                        : AetherColors.alabasterText,
                  ),
                ),
                Text(
                  meta,
                  style: const TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 11,
                    color: AetherColors.mutedSlateText,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 16),
            Text(
              title,
              style: const TextStyle(
                fontSize: 16,
                fontWeight: FontWeight.w700,
                color: AetherColors.alabasterText,
              ),
            ),
            const SizedBox(height: 3),
            Text(
              subtitle,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(
                fontSize: 12,
                color: AetherColors.mutedSlateText,
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildNormalFolderView() {
    return LayoutBuilder(
      key: const ValueKey('folder_normal_list'),
      builder: (context, constraints) {
        final maxW = constraints.maxWidth > 760 ? 760.0 : constraints.maxWidth;
        final cols = constraints.maxWidth >= 600 ? 3 : 2;
        return SingleChildScrollView(
          physics: const BouncingScrollPhysics(),
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 14),
          child: Center(
            child: SizedBox(
              width: maxW,
              child: _publicFiles.isEmpty
                  ? _buildEmptyFolderPlaceholder(
                      icon: Icons.folder_outlined,
                      title: tr('Normal folder is empty', 'Normal klasör boş'),
                      subtitle: tr(
                        'Gallery-visible downloaded media and files appear here.',
                        'Galeriye açık olarak indirilen medya ve dosyalar burada listelenir.',
                      ),
                    )
                  : GridView.builder(
                      shrinkWrap: true,
                      physics: const NeverScrollableScrollPhysics(),
                      gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                        crossAxisCount: cols,
                        crossAxisSpacing: 10,
                        mainAxisSpacing: 10,
                        childAspectRatio: 0.90,
                      ),
                      itemCount: _publicFiles.length,
                      itemBuilder: (context, index) {
                        final f = _publicFiles[index];
                        final uri = (f['fileUri'] as String?) ?? '';
                        final name = (f['fileName'] as String?) ??
                            tr('file', 'dosya');
                        final mime = (f['mimeType'] as String?) ?? 'video/mp4';
                        final sizeBytes =
                            (f['sizeBytes'] as num?)?.toInt() ?? 0;
                        final thumbKey = 'pub_$uri';
                        final isBusy = _busyFileIds.contains(thumbKey);
                        _scheduleThumbnailLoad(
                          key: thumbKey,
                          isVault: false,
                          idOrUri: uri,
                          mimeType: mime,
                        );

                        return _buildMediaPreviewCard(
                          thumbKey: thumbKey,
                          isVault: false,
                          title: name,
                          mimeType: mime,
                          sizeBytes: sizeBytes,
                          initialDurationMs: 0,
                          isBusy: isBusy,
                          busyLabel: tr('Moving...', 'Taşınıyor...'),
                          moveLabel: tr('Move to Private', 'Gizli\'ye Taşı'),
                          moveIcon: Icons.lock_outline_rounded,
                          onPlay: () => _openMediaInAppPlayer(
                            title: name,
                            isVault: false,
                            idOrUri: uri,
                            mimeType: mime,
                          ),
                          onMove: () async {
                            if (_busyFileIds.contains(thumbKey)) return;
                            setState(() => _busyFileIds.add(thumbKey));
                            try {
                              final raw =
                                  await _engineChannel.invokeMethod<Map>(
                                'movePublicUriToVault',
                                {
                                  'uri': uri,
                                  'fileName': name,
                                  'mimeType': mime,
                                },
                              );
                              final res = Map<String, dynamic>.from(raw ?? {});
                              _thumbAttempts.clear();
                              await _refreshData();
                              _notify(
                                res['ok'] == true
                                    ? tr('Moved to Private Folder',
                                        'Gizli Klasör\'e Taşındı')
                                    : tr('Move Failed', 'Taşıma Başarısız'),
                                (res['message'] as String?) ?? '',
                                tone: res['ok'] == true
                                    ? ToastTone.shieldSuccess
                                    : ToastTone.securityWarning,
                              );
                            } finally {
                              if (mounted) {
                                setState(() => _busyFileIds.remove(thumbKey));
                              }
                            }
                          },
                          onDelete: () async {
                            await _engineChannel.invokeMethod(
                              'deletePublicDownload',
                              {'uri': uri},
                            );
                            await _refreshData();
                            _notify(
                              tr('File Deleted', 'Dosya Silindi'),
                              tr('$name removed from device.',
                                  '$name cihazdan kaldırıldı.'),
                              tone: ToastTone.securityWarning,
                            );
                          },
                        );
                      },
                    ),
            ),
          ),
        );
      },
    );
  }

  Widget _buildVaultFolderView() {
    if (_vaultPasswordEnabled && !_vaultUnlocked) {
      if (_vaultBiometricEnabled &&
          _canUseBiometric &&
          !_biometricAutoTriggeredForVisit) {
        _biometricAutoTriggeredForVisit = true;
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted && _vaultPasswordEnabled && !_vaultUnlocked) {
            _authenticateBiometric();
          }
        });
      }
      return Center(
        key: const ValueKey('folder_vault_locked'),
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(24),
          child: Container(
            constraints: const BoxConstraints(maxWidth: 400),
            padding: const EdgeInsets.all(22),
            decoration: BoxDecoration(
              color: AetherColors.graphiteSurface,
              borderRadius: BorderRadius.circular(AetherRadius.lg),
              border: Border.all(color: AetherColors.glassBorder),
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  width: 52,
                  height: 52,
                  decoration: BoxDecoration(
                    color: AetherColors.elevatedCard,
                    shape: BoxShape.circle,
                    border: Border.all(color: AetherColors.hairlineStrong),
                  ),
                  child: const Icon(
                    Icons.lock_outline_rounded,
                    size: 24,
                    color: AetherColors.alabasterText,
                  ),
                ),
                const SizedBox(height: 14),
                Text(
                  tr('Private Folder Locked', 'Gizli Klasör Kilitli'),
                  style: const TextStyle(
                    fontSize: 17,
                    fontWeight: FontWeight.w700,
                    color: AetherColors.alabasterText,
                  ),
                ),
                const SizedBox(height: 5),
                Text(
                  _lockoutSec > 0
                      ? tr('Too many failed attempts. Wait ${_lockoutSec}s.',
                          'Çok fazla hatalı deneme. $_lockoutSec sn bekleyin.')
                      : tr(
                          'Enter your password to view encrypted files hidden from the gallery.',
                          'Şifreli ve galeriden gizlenmiş dosyaları görmek için parolanı gir.',
                        ),
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    fontSize: 12.5,
                    color: AetherColors.mutedSlateText,
                  ),
                ),
                const SizedBox(height: 16),
                TextField(
                  controller: _pinController,
                  obscureText: true,
                  autocorrect: false,
                  enableSuggestions: false,
                  enableIMEPersonalizedLearning: false,
                  textInputAction: TextInputAction.done,
                  onSubmitted: (_) => _verifyVaultPin(),
                  style: const TextStyle(
                    fontSize: 15,
                    color: AetherColors.alabasterText,
                  ),
                  decoration: InputDecoration(
                    hintText: tr('Vault password', 'Kasa parolası'),
                    hintStyle: const TextStyle(color: AetherColors.subtleText),
                    filled: true,
                    fillColor: AetherColors.obsidianBg,
                    border: OutlineInputBorder(
                      borderRadius: BorderRadius.circular(AetherRadius.md),
                      borderSide:
                          const BorderSide(color: AetherColors.glassBorder),
                    ),
                  ),
                ),
                const SizedBox(height: 14),
                SizedBox(
                  width: double.infinity,
                  child: AetherPressable(
                    enableHaptics: true,
                    onTap: _pinBusy ? null : _verifyVaultPin,
                    child: Container(
                      padding: const EdgeInsets.symmetric(vertical: 12),
                      alignment: Alignment.center,
                      decoration: BoxDecoration(
                        color: AetherColors.primaryAction,
                        borderRadius: BorderRadius.circular(AetherRadius.md),
                      ),
                      child: Text(
                        _pinBusy
                            ? tr('Verifying...', 'Doğrulanıyor...')
                            : tr('Unlock', 'Kilidi Aç'),
                        style: const TextStyle(
                          fontSize: 13.5,
                          fontWeight: FontWeight.w600,
                          color: AetherColors.primaryActionInk,
                        ),
                      ),
                    ),
                  ),
                ),
                if (_vaultBiometricEnabled && _canUseBiometric) ...[
                  const SizedBox(height: 10),
                  SizedBox(
                    width: double.infinity,
                    child: AetherPressable(
                      enableHaptics: true,
                      onTap:
                          _biometricBusy ? null : () => _authenticateBiometric(),
                      child: Container(
                        padding: const EdgeInsets.symmetric(vertical: 11),
                        alignment: Alignment.center,
                        decoration: BoxDecoration(
                          color: AetherColors.elevatedCard,
                          borderRadius: BorderRadius.circular(AetherRadius.md),
                          border: Border.all(
                            color: AetherColors.sageProtected.withOpacity(0.45),
                          ),
                        ),
                        child: Row(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            const Icon(
                              Icons.fingerprint_rounded,
                              size: 18,
                              color: AetherColors.sageProtected,
                            ),
                            const SizedBox(width: 8),
                            Text(
                              _biometricBusy
                                  ? tr('Verifying...', 'Doğrulanıyor...')
                                  : tr('Unlock with Biometrics',
                                      'Biyometrik ile Kilidi Aç'),
                              style: const TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w600,
                                color: AetherColors.alabasterText,
                              ),
                            ),
                          ],
                        ),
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

    return LayoutBuilder(
      key: const ValueKey('folder_vault_unlocked'),
      builder: (context, constraints) {
        final maxW = constraints.maxWidth > 760 ? 760.0 : constraints.maxWidth;
        final cols = constraints.maxWidth >= 600 ? 3 : 2;
        return SingleChildScrollView(
          physics: const BouncingScrollPhysics(),
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 14),
          child: Center(
            child: SizedBox(
              width: maxW,
              child: _vaultFiles.isEmpty
                  ? _buildEmptyFolderPlaceholder(
                      icon: Icons.visibility_off_outlined,
                      title: tr('Private folder is empty', 'Gizli klasör boş'),
                      subtitle: tr(
                        'Files here stay hidden from the gallery and encrypted with AES-256-GCM. You can add a password from the ⋮ menu.',
                        'Buradaki dosyalar galeriye kapalı ve AES-256-GCM şifreli tutulur. Sağ üstteki ⋮ menüsünden parola ekleyebilirsin.',
                      ),
                    )
                  : GridView.builder(
                      shrinkWrap: true,
                      physics: const NeverScrollableScrollPhysics(),
                      gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                        crossAxisCount: cols,
                        crossAxisSpacing: 10,
                        mainAxisSpacing: 10,
                        childAspectRatio: 0.90,
                      ),
                      itemCount: _vaultFiles.length,
                      itemBuilder: (context, index) {
                        final f = _vaultFiles[index];
                        final id = (f['id'] as String?) ?? '';
                        final name = (f['fileName'] as String?) ??
                            tr('file', 'dosya');
                        final mime = (f['mimeType'] as String?) ?? 'video/mp4';
                        final sizeBytes =
                            (f['sizeBytes'] as num?)?.toInt() ?? 0;
                        final durationMs =
                            (f['durationMs'] as num?)?.toInt() ?? 0;
                        final thumbKey = 'vault_$id';
                        final isBusy = _busyFileIds.contains(thumbKey);
                        _scheduleThumbnailLoad(
                          key: thumbKey,
                          isVault: true,
                          idOrUri: id,
                          mimeType: mime,
                        );

                        return _buildMediaPreviewCard(
                          thumbKey: thumbKey,
                          isVault: true,
                          title: name,
                          mimeType: mime,
                          sizeBytes: sizeBytes,
                          initialDurationMs: durationMs,
                          isBusy: isBusy,
                          busyLabel: tr('Moving...', 'Çıkarılıyor...'),
                          moveLabel: tr('Move to Normal', 'Normal\'e Çıkar'),
                          moveIcon: Icons.lock_open_rounded,
                          onPlay: () => _openMediaInAppPlayer(
                            title: name,
                            isVault: true,
                            idOrUri: id,
                            mimeType: mime,
                          ),
                          onMove: () async {
                            if (_busyFileIds.contains(thumbKey)) return;
                            setState(() => _busyFileIds.add(thumbKey));
                            try {
                              final raw =
                                  await _engineChannel.invokeMethod<Map>(
                                'exportVaultFile',
                                {'id': id},
                              );
                              final res = Map<String, dynamic>.from(raw ?? {});
                              _thumbAttempts.clear();
                              await _refreshData();
                              _notify(
                                res['ok'] == true
                                    ? tr('Moved to Normal Folder',
                                        'Normal Klasöre Çıkarıldı')
                                    : tr('Error', 'Hata'),
                                (res['message'] as String?) ?? '',
                                tone: res['ok'] == true
                                    ? ToastTone.shieldSuccess
                                    : ToastTone.securityWarning,
                              );
                            } finally {
                              if (mounted) {
                                setState(() => _busyFileIds.remove(thumbKey));
                              }
                            }
                          },
                          onDelete: () async {
                            await _engineChannel.invokeMethod(
                              'deleteVaultFile',
                              {'id': id},
                            );
                            await _refreshData();
                            _notify(
                              tr('Deleted', 'Silindi'),
                              tr('$name deleted from Private folder.',
                                  '$name gizli klasörden silindi.'),
                              tone: ToastTone.securityWarning,
                            );
                          },
                        );
                      },
                    ),
            ),
          ),
        );
      },
    );
  }

  Widget _buildMediaPreviewCard({
    required String thumbKey,
    required bool isVault,
    required String title,
    required String mimeType,
    required int sizeBytes,
    required int initialDurationMs,
    required bool isBusy,
    required String busyLabel,
    required String moveLabel,
    required IconData moveIcon,
    required VoidCallback onPlay,
    required VoidCallback onMove,
    required VoidCallback onDelete,
  }) {
    final thumbBytes = _thumbCache[thumbKey];
    final effectiveDuration = _durationCache[thumbKey] ?? initialDurationMs;
    final durLabel = _formatDurationMs(effectiveDuration);
    final isImage = mimeType.startsWith('image/');

    return Container(
      decoration: BoxDecoration(
        color: AetherColors.graphiteSurface,
        borderRadius: BorderRadius.circular(AetherRadius.md),
      ),
      foregroundDecoration: BoxDecoration(
        borderRadius: BorderRadius.circular(AetherRadius.md),
        border: Border.all(
          color: isVault
              ? AetherColors.sageProtected.withOpacity(0.58)
              : AetherColors.sageProtected.withOpacity(0.38),
          width: 1.2,
        ),
      ),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(AetherRadius.md),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
          // 16:9 Thumbnail Surface with Play Overlay, Duration & Size Badges
          AspectRatio(
            aspectRatio: 16 / 9,
            child: AetherPressable(
              enableHaptics: true,
              onTap: onPlay,
              child: Stack(
                fit: StackFit.expand,
                children: [
                  Container(
                    color: AetherColors.obsidianBg,
                    child: thumbBytes != null
                        ? Image.memory(
                            thumbBytes,
                            fit: BoxFit.cover,
                            gaplessPlayback: true,
                            errorBuilder: (_, __, ___) => Center(
                              child: Icon(
                                isImage
                                    ? Icons.image_outlined
                                    : Icons.movie_outlined,
                                size: 28,
                                color: AetherColors.subtleText,
                              ),
                            ),
                          )
                        : Center(
                            child: Icon(
                              isImage
                                  ? Icons.image_outlined
                                  : Icons.movie_outlined,
                              size: 28,
                              color: AetherColors.subtleText,
                            ),
                          ),
                  ),
                  Container(
                    decoration: BoxDecoration(
                      gradient: LinearGradient(
                        begin: Alignment.topCenter,
                        end: Alignment.bottomCenter,
                        colors: [
                          Colors.black.withOpacity(0.08),
                          Colors.black.withOpacity(0.55),
                        ],
                      ),
                    ),
                  ),
                  if (!isImage)
                    Center(
                      child: Container(
                        width: 34,
                        height: 34,
                        decoration: BoxDecoration(
                          color: Colors.black.withOpacity(0.55),
                          shape: BoxShape.circle,
                          border: Border.all(
                            color: Colors.white.withOpacity(0.28),
                          ),
                        ),
                        child: const Icon(
                          Icons.play_arrow_rounded,
                          size: 20,
                          color: Colors.white,
                        ),
                      ),
                    ),
                  if (isVault)
                    Positioned(
                      top: 6,
                      left: 6,
                      child: Container(
                        padding: const EdgeInsets.all(4),
                        decoration: BoxDecoration(
                          color: AetherColors.sageProtectedSoft,
                          borderRadius: BorderRadius.circular(6),
                        ),
                        child: const Icon(
                          Icons.lock_outline_rounded,
                          size: 11,
                          color: AetherColors.sageProtected,
                        ),
                      ),
                    ),
                  if (durLabel.isNotEmpty)
                    Positioned(
                      left: 6,
                      bottom: 6,
                      child: Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 5,
                          vertical: 2,
                        ),
                        decoration: BoxDecoration(
                          color: Colors.black.withOpacity(0.72),
                          borderRadius: BorderRadius.circular(4),
                        ),
                        child: Text(
                          durLabel,
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 10,
                            fontWeight: FontWeight.w600,
                            color: Colors.white,
                          ),
                        ),
                      ),
                    ),
                  Positioned(
                    right: 6,
                    bottom: 6,
                    child: Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 5,
                        vertical: 2,
                      ),
                      decoration: BoxDecoration(
                        color: Colors.black.withOpacity(0.72),
                        borderRadius: BorderRadius.circular(4),
                      ),
                      child: Text(
                        _formatBytes(sizeBytes),
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 10,
                          color: AetherColors.alabasterText,
                        ),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),

          // Metadata & Compact Footer Actions
          Expanded(
            child: Padding(
              padding: const EdgeInsets.fromLTRB(9, 7, 9, 8),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text(
                    title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                      color: AetherColors.alabasterText,
                    ),
                  ),
                  Row(
                    children: [
                      Expanded(
                        child: AetherPressable(
                          enableHaptics: true,
                          onTap: onMove,
                          child: Container(
                            height: 28,
                            padding: const EdgeInsets.symmetric(horizontal: 7),
                            decoration: BoxDecoration(
                              color: AetherColors.elevatedCard,
                              borderRadius:
                                  BorderRadius.circular(AetherRadius.sm),
                              border:
                                  Border.all(color: AetherColors.glassBorder),
                            ),
                            child: Row(
                              mainAxisAlignment: MainAxisAlignment.center,
                              children: [
                                if (isBusy)
                                  const SizedBox(
                                    width: 11,
                                    height: 11,
                                    child: CircularProgressIndicator(
                                      strokeWidth: 1.8,
                                      color: AetherColors.alabasterText,
                                    ),
                                  )
                                else
                                  Icon(
                                    moveIcon,
                                    size: 12,
                                    color: AetherColors.alabasterText,
                                  ),
                                const SizedBox(width: 4),
                                Flexible(
                                  child: FittedBox(
                                    fit: BoxFit.scaleDown,
                                    child: Text(
                                      isBusy ? busyLabel : moveLabel,
                                      style: const TextStyle(
                                        fontSize: 11,
                                        fontWeight: FontWeight.w600,
                                        color: AetherColors.alabasterText,
                                      ),
                                    ),
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                      const SizedBox(width: 6),
                      AetherPressable(
                        enableHaptics: true,
                        onTap: onDelete,
                        child: Container(
                          width: 28,
                          height: 28,
                          decoration: BoxDecoration(
                            color: AetherColors.terracottaDangerSoft,
                            borderRadius:
                                BorderRadius.circular(AetherRadius.sm),
                            border: Border.all(
                              color: AetherColors.terracottaDanger
                                  .withOpacity(0.45),
                            ),
                          ),
                          child: const Icon(
                            Icons.delete_outline_rounded,
                            size: 14,
                            color: AetherColors.terracottaDanger,
                          ),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ],
        ),
      ),
    );
  }

  Widget _buildEmptyFolderPlaceholder({
    required IconData icon,
    required String title,
    required String subtitle,
  }) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(24),
      decoration: BoxDecoration(
        color: AetherColors.graphiteSurface,
        borderRadius: BorderRadius.circular(AetherRadius.lg),
        border: Border.all(color: AetherColors.glassBorder),
      ),
      child: Column(
        children: [
          Icon(icon, size: 32, color: AetherColors.subtleText),
          const SizedBox(height: 10),
          Text(
            title,
            style: const TextStyle(
              fontSize: 14.5,
              fontWeight: FontWeight.w600,
              color: AetherColors.alabasterText,
            ),
          ),
          const SizedBox(height: 5),
          Text(
            subtitle,
            textAlign: TextAlign.center,
            style: const TextStyle(
              fontSize: 12,
              color: AetherColors.mutedSlateText,
            ),
          ),
        ],
      ),
    );
  }
}
