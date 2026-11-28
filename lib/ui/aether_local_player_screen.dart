import 'dart:async';
import 'dart:convert';
import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'aether_i18n.dart';
import 'aether_theme.dart';
import 'aether_widgets.dart';

class AetherLocalPlayerScreen extends StatefulWidget {
  final String title;
  final bool isVault;
  final String idOrUri;
  final String mimeType;

  const AetherLocalPlayerScreen({
    super.key,
    required this.title,
    required this.isVault,
    required this.idOrUri,
    required this.mimeType,
  });

  @override
  State<AetherLocalPlayerScreen> createState() =>
      _AetherLocalPlayerScreenState();
}

class _AetherLocalPlayerScreenState extends State<AetherLocalPlayerScreen> {
  static const MethodChannel _engineChannel =
      MethodChannel('com.aether.browser/engine');
  static const List<double> _speedOptions = [0.75, 1.0, 1.25, 1.5, 2.0];

  Timer? _pollTimer;
  Timer? _hudTimer;
  Timer? _seekBadgeTimer;
  Timer? _gestureHudTimer;

  bool _hudVisible = true;
  bool _isPrepared = false;
  bool _isPlaying = false;
  bool _isMuted = false;
  bool _fitCover = false;
  bool _isLandscape = false;
  int _positionMs = 0;
  int _durationMs = 0;
  double? _draggingMs;
  double _baseSpeed = 1.0;
  double? _tempHoldSpeed;
  double _speedDragStartX = -1.0;
  bool _hDragEngaged = false;
  double _volume = 0.65;
  double _brightness = 0.65;
  bool _brightnessTouched = false;
  String? _activeVerticalGesture; // 'volume' | 'brightness'
  double _vDragAccum = 0.0;
  bool _vDragEngaged = false;
  String? _vDragPendingSide;
  int _doubleTapSeekDeltaSec = 0;
  Offset _doubleTapDownPos = Offset.zero;
  String? _errorMsg;

  @override
  void initState() {
    super.initState();
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
    _initPlayback();
    _pollTimer = Timer.periodic(
      const Duration(milliseconds: 250),
      (_) => _pollState(),
    );
  }

  Future<void> _initPlayback() async {
    try {
      final levels =
          await _engineChannel.invokeMethod<Map>('getDeviceMediaLevels');
      if (levels != null && mounted) {
        setState(() {
          _volume =
              ((levels['volume'] as num?)?.toDouble() ?? 0.65).clamp(0.0, 1.0);
          _brightness =
              ((levels['brightness'] as num?)?.toDouble() ?? 0.65)
                  .clamp(0.02, 1.0);
        });
      }
      final res = await _engineChannel.invokeMethod<Map>('localPlayerLoad', {
        'isVault': widget.isVault,
        'id': widget.idOrUri,
        'uri': widget.idOrUri,
      });
      if (mounted && res != null && res['ok'] != true) {
        setState(() {
          _errorMsg = (res['error'] as String?) ??
              tr('Unable to load media.', 'Medya yüklenemedi.');
        });
      } else {
        _resetHudAutoHide();
      }
    } catch (_) {
      if (mounted) {
        setState(() => _errorMsg =
            tr('Unable to initialize player.', 'Oynatıcı başlatılamadı.'));
      }
    }
  }

  Future<void> _pollState() async {
    try {
      final raw = await _engineChannel.invokeMethod<Map>('localPlayerGetState');
      if (!mounted || raw == null) return;
      final state = Map<String, dynamic>.from(raw);
      final err = (state['errorMessage'] as String?) ?? '';
      setState(() {
        _isPrepared = state['isPrepared'] == true;
        _isPlaying = state['isPlaying'] == true;
        _isMuted = state['isMuted'] == true;
        _positionMs = (state['positionMs'] as num?)?.toInt() ?? _positionMs;
        _durationMs = (state['durationMs'] as num?)?.toInt() ?? _durationMs;
        if (err.isNotEmpty) _errorMsg = err;
      });
    } catch (_) {}
  }

  @override
  void dispose() {
    _pollTimer?.cancel();
    _hudTimer?.cancel();
    _seekBadgeTimer?.cancel();
    _gestureHudTimer?.cancel();
    _engineChannel.invokeMethod('localPlayerDispose').catchError((_) {});
    if (_brightnessTouched) {
      _engineChannel
          .invokeMethod('setScreenBrightness', {'brightness': -1.0})
          .catchError((_) {});
    }
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
    SystemChrome.setPreferredOrientations(DeviceOrientation.values);
    super.dispose();
  }

  void _resetHudAutoHide() {
    _hudTimer?.cancel();
    if (!_isPlaying) return;
    _hudTimer = Timer(const Duration(seconds: 3), () {
      if (mounted && _isPlaying && _draggingMs == null) {
        setState(() => _hudVisible = false);
      }
    });
  }

  void _toggleHud() {
    setState(() => _hudVisible = !_hudVisible);
    if (_hudVisible) _resetHudAutoHide();
  }

  Future<void> _togglePlayPause() async {
    HapticFeedback.selectionClick();
    if (_isPlaying) {
      await _engineChannel.invokeMethod('localPlayerPause');
      if (mounted) {
        setState(() {
          _isPlaying = false;
          _hudVisible = true;
        });
      }
      _hudTimer?.cancel();
    } else {
      await _engineChannel.invokeMethod('localPlayerPlay');
      if (mounted) setState(() => _isPlaying = true);
      _resetHudAutoHide();
    }
  }

  Future<void> _seekRelativeSec(int deltaSec) async {
    HapticFeedback.lightImpact();
    final targetMs = (_positionMs + deltaSec * 1000).clamp(
      0,
      _durationMs > 0 ? _durationMs : _positionMs + 60000,
    );
    setState(() {
      _positionMs = targetMs;
      _doubleTapSeekDeltaSec = (_doubleTapSeekDeltaSec.sign == deltaSec.sign)
          ? _doubleTapSeekDeltaSec + deltaSec
          : deltaSec;
    });
    _seekBadgeTimer?.cancel();
    _seekBadgeTimer = Timer(const Duration(milliseconds: 700), () {
      if (mounted) setState(() => _doubleTapSeekDeltaSec = 0);
    });
    await _engineChannel.invokeMethod('localPlayerSeekTo', {
      'positionMs': targetMs,
    });
  }

  Future<void> _cycleSpeed() async {
    HapticFeedback.selectionClick();
    final idx = _speedOptions.indexOf(_baseSpeed);
    final next = _speedOptions[(idx + 1) % _speedOptions.length];
    setState(() => _baseSpeed = next);
    await _engineChannel.invokeMethod('localPlayerSetSpeed', {'speed': next});
    _resetHudAutoHide();
  }

  Future<void> _toggleMute() async {
    HapticFeedback.selectionClick();
    final next = !_isMuted;
    setState(() => _isMuted = next);
    await _engineChannel.invokeMethod('localPlayerSetMuted', {'muted': next});
    _resetHudAutoHide();
  }

  Future<void> _toggleFitCover() async {
    HapticFeedback.selectionClick();
    final next = !_fitCover;
    setState(() => _fitCover = next);
    await _engineChannel.invokeMethod('localPlayerSetFitCover', {
      'cover': next,
    });
    _resetHudAutoHide();
  }

  void _toggleOrientation() {
    HapticFeedback.selectionClick();
    final next = !_isLandscape;
    setState(() => _isLandscape = next);
    if (next) {
      SystemChrome.setPreferredOrientations([
        DeviceOrientation.landscapeLeft,
        DeviceOrientation.landscapeRight,
      ]);
    } else {
      SystemChrome.setPreferredOrientations([
        DeviceOrientation.portraitUp,
      ]);
    }
    _resetHudAutoHide();
  }

  Future<void> _openExternalFallback() async {
    if (widget.isVault) {
      await _engineChannel.invokeMethod('openVaultFile', {'id': widget.idOrUri});
    } else {
      await _engineChannel.invokeMethod('openPublicFileUri', {
        'uri': widget.idOrUri,
        'mimeType': widget.mimeType,
        'fileName': widget.title,
      });
    }
  }

  String _fmtMs(int ms) {
    final total = (ms ~/ 1000).clamp(0, 86400);
    final h = total ~/ 3600;
    final m = (total % 3600) ~/ 60;
    final s = total % 60;
    if (h > 0) {
      return '$h:${m.toString().padLeft(2, '0')}:${s.toString().padLeft(2, '0')}';
    }
    return '${m.toString().padLeft(2, '0')}:${s.toString().padLeft(2, '0')}';
  }

  Widget _buildNativePlayerSurface() {
    const String viewType = 'com.aether.browser/local_player';
    return PlatformViewLink(
      viewType: viewType,
      surfaceFactory: (context, controller) {
        return AndroidViewSurface(
          controller: controller as AndroidViewController,
          gestureRecognizers: const <Factory<OneSequenceGestureRecognizer>>{},
          hitTestBehavior: PlatformViewHitTestBehavior.opaque,
        );
      },
      onCreatePlatformView: (params) {
        return PlatformViewsService.initSurfaceAndroidView(
          id: params.id,
          viewType: viewType,
          layoutDirection: TextDirection.ltr,
          creationParamsCodec: const StandardMessageCodec(),
        )
          ..addOnPlatformViewCreatedListener(params.onPlatformViewCreated)
          ..create();
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    final activeSliderMs =
        (_draggingMs ?? _positionMs.toDouble()).clamp(
      0.0,
      (_durationMs > 0 ? _durationMs.toDouble() : 1.0),
    );
    final double displaySpeed = _tempHoldSpeed ?? _baseSpeed;

    return Scaffold(
      backgroundColor: Colors.black,
      body: LayoutBuilder(
        builder: (context, constraints) {
          final w = constraints.maxWidth > 0 ? constraints.maxWidth : 360.0;
          final h = constraints.maxHeight > 0 ? constraints.maxHeight : 720.0;

          return Stack(
            fit: StackFit.expand,
            children: [
              // 1. Hardware Video Texture Surface
              _buildNativePlayerSurface(),

              // 2. Preparing Spinner or Error Card
              if (!_isPrepared && _errorMsg == null)
                const Center(
                  child: SizedBox(
                    width: 38,
                    height: 38,
                    child: CircularProgressIndicator(
                      strokeWidth: 2.5,
                      color: AetherColors.alabasterText,
                    ),
                  ),
                ),

              // 3. Full Viewport Touch & HUD Layer (Matching Cinema Player Parity + Resistance)
              GestureDetector(
                behavior: HitTestBehavior.translucent,
                onTap: _toggleHud,
                onDoubleTapDown: (d) => _doubleTapDownPos = d.localPosition,
                onDoubleTap: () {
                  if (_doubleTapDownPos.dx < w * 0.42) {
                    _seekRelativeSec(-10);
                  } else if (_doubleTapDownPos.dx > w * 0.58) {
                    _seekRelativeSec(10);
                  } else {
                    _togglePlayPause();
                  }
                },
                onLongPressStart: (_) {
                  if (_vDragEngaged || _hDragEngaged) return;
                  HapticFeedback.mediumImpact();
                  setState(() => _tempHoldSpeed = 2.0);
                  _engineChannel.invokeMethod('localPlayerSetSpeed', {
                    'speed': 2.0,
                  });
                },
                onLongPressEnd: (_) {
                  if (_tempHoldSpeed == 2.0 && !_hDragEngaged) {
                    setState(() => _tempHoldSpeed = null);
                    _engineChannel.invokeMethod('localPlayerSetSpeed', {
                      'speed': _baseSpeed,
                    });
                  }
                },
                // Vertical Swipe: Left = Brightness, Right = Volume (with 26px resistance)
                onVerticalDragStart: (d) {
                  _gestureHudTimer?.cancel();
                  final dx = d.localPosition.dx;
                  final dy = d.localPosition.dy;
                  if (dy < 72 || dy > h - 118 || dx < 18 || dx > w - 18) {
                    _vDragPendingSide = null;
                    _vDragEngaged = false;
                    return;
                  }
                  _vDragAccum = 0.0;
                  _vDragEngaged = false;
                  _vDragPendingSide = dx < w * 0.5 ? 'brightness' : 'volume';
                },
                onVerticalDragUpdate: (d) {
                  final pending = _vDragPendingSide;
                  if (pending == null) return;
                  final step = -(d.primaryDelta ?? 0.0);
                  if (!_vDragEngaged) {
                    _vDragAccum += step;
                    if (_vDragAccum.abs() >= 26.0) {
                      _vDragEngaged = true;
                      HapticFeedback.selectionClick();
                      setState(() => _activeVerticalGesture = pending);
                    }
                    return;
                  }
                  final delta = step / (h * 0.88);
                  if (_activeVerticalGesture == 'brightness') {
                    _brightnessTouched = true;
                    final next = (_brightness + delta).clamp(0.02, 1.0);
                    setState(() => _brightness = next);
                    _engineChannel.invokeMethod('setScreenBrightness', {
                      'brightness': next,
                    });
                  } else if (_activeVerticalGesture == 'volume') {
                    final next = (_volume + delta).clamp(0.0, 1.0);
                    setState(() => _volume = next);
                    _engineChannel.invokeMethod('setDeviceVolume', {
                      'volume': next,
                    });
                  }
                },
                onVerticalDragEnd: (_) {
                  _vDragPendingSide = null;
                  _vDragEngaged = false;
                  _vDragAccum = 0.0;
                  _gestureHudTimer?.cancel();
                  _gestureHudTimer = Timer(
                    const Duration(milliseconds: 650),
                    () {
                      if (mounted) {
                        setState(() => _activeVerticalGesture = null);
                      }
                    },
                  );
                },
                onVerticalDragCancel: () {
                  _vDragPendingSide = null;
                  _vDragEngaged = false;
                  _vDragAccum = 0.0;
                  _gestureHudTimer?.cancel();
                  _gestureHudTimer = Timer(
                    const Duration(milliseconds: 650),
                    () {
                      if (mounted) {
                        setState(() => _activeVerticalGesture = null);
                      }
                    },
                  );
                },
                // Horizontal Swipe & Hold: Dynamic Speed Boost (with 34px dead-zone)
                onHorizontalDragStart: (d) {
                  final dx = d.localPosition.dx;
                  final dy = d.localPosition.dy;
                  final minY = h * 0.22 < 72 ? 72.0 : h * 0.22;
                  final maxY = h - 118.0;
                  _hDragEngaged = false;
                  if (dy >= minY && dy <= maxY && dx >= 18 && dx <= w - 18) {
                    _speedDragStartX = dx;
                  } else {
                    _speedDragStartX = -1.0;
                  }
                },
                onHorizontalDragUpdate: (d) {
                  if (_speedDragStartX < 0) return;
                  final dist = (d.localPosition.dx - _speedDragStartX).abs();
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
                  if (_tempHoldSpeed == null ||
                      (targetSpeed - _tempHoldSpeed!).abs() > 0.05) {
                    setState(() => _tempHoldSpeed = targetSpeed);
                    _engineChannel.invokeMethod('localPlayerSetSpeed', {
                      'speed': targetSpeed,
                    });
                  }
                },
                onHorizontalDragEnd: (_) {
                  _hDragEngaged = false;
                  _speedDragStartX = -1.0;
                  if (_tempHoldSpeed != null) {
                    setState(() => _tempHoldSpeed = null);
                    _engineChannel.invokeMethod('localPlayerSetSpeed', {
                      'speed': _baseSpeed,
                    });
                  }
                },
                onHorizontalDragCancel: () {
                  _hDragEngaged = false;
                  _speedDragStartX = -1.0;
                  if (_tempHoldSpeed != null) {
                    setState(() => _tempHoldSpeed = null);
                    _engineChannel.invokeMethod('localPlayerSetSpeed', {
                      'speed': _baseSpeed,
                    });
                  }
                },
                child: Stack(
                  children: [
                    // Main Controls HUD
                    AnimatedOpacity(
                      opacity: _hudVisible ? 1.0 : 0.0,
                      duration: const Duration(milliseconds: 220),
                      child: IgnorePointer(
                        ignoring: !_hudVisible,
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
                          child: SafeArea(
                            child: Padding(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 16,
                                vertical: 14,
                              ),
                              child: Column(
                                mainAxisAlignment:
                                    MainAxisAlignment.spaceBetween,
                                children: [
                                  // Top Bar: Back Pill + Title/Subtitle + Fit + Orientation
                                  Row(
                                    children: [
                                      GestureDetector(
                                        onTap: () =>
                                            Navigator.of(context).pop(),
                                        child: Container(
                                          padding: const EdgeInsets.symmetric(
                                            horizontal: 12,
                                            vertical: 8,
                                          ),
                                          decoration: BoxDecoration(
                                            color: AetherColors.elevatedCard
                                                .withOpacity(0.9),
                                            borderRadius:
                                                BorderRadius.circular(14),
                                            border: Border.all(
                                              color: AetherColors.glassBorder,
                                            ),
                                          ),
                                          child: Row(
                                            mainAxisSize: MainAxisSize.min,
                                            children: [
                                              const Icon(
                                                Icons
                                                    .arrow_back_ios_new_rounded,
                                                size: 16,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                              const SizedBox(width: 4),
                                              Text(
                                                tr('Back', 'Geri'),
                                                style: const TextStyle(
                                                  fontSize: 12,
                                                  fontWeight: FontWeight.bold,
                                                  color: AetherColors
                                                      .alabasterText,
                                                ),
                                              ),
                                            ],
                                          ),
                                        ),
                                      ),
                                      const SizedBox(width: 12),
                                      Expanded(
                                        child: Column(
                                          crossAxisAlignment:
                                              CrossAxisAlignment.start,
                                          mainAxisSize: MainAxisSize.min,
                                          children: [
                                            Text(
                                              widget.title,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: const TextStyle(
                                                fontSize: 13.5,
                                                fontWeight: FontWeight.bold,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ),
                                            const SizedBox(height: 2),
                                            Text(
                                              widget.isVault
                                                  ? tr('Aether Player • Private Vault (AES-256)',
                                                      'Aether Player • Gizli Kasa (AES-256)')
                                                  : tr('Aether Player • Local Media',
                                                      'Aether Player • Yerel Medya'),
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: TextStyle(
                                                fontFamily: 'monospace',
                                                fontSize: 10.5,
                                                color: widget.isVault
                                                    ? AetherColors.sageProtected
                                                    : AetherColors
                                                        .mutedSlateText,
                                              ),
                                            ),
                                          ],
                                        ),
                                      ),
                                      const SizedBox(width: 8),
                                      GestureDetector(
                                        onTap: _toggleFitCover,
                                        child: Container(
                                          padding: const EdgeInsets.symmetric(
                                            horizontal: 10,
                                            vertical: 8,
                                          ),
                                          decoration: BoxDecoration(
                                            color: AetherColors.elevatedCard
                                                .withOpacity(0.9),
                                            borderRadius:
                                                BorderRadius.circular(12),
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
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                              const SizedBox(width: 5),
                                              Text(
                                                _fitCover
                                                    ? tr('Fill', 'Doldur')
                                                    : tr('Fit', 'Sığdır'),
                                                style: const TextStyle(
                                                  fontSize: 11,
                                                  fontWeight: FontWeight.w600,
                                                  color: AetherColors
                                                      .alabasterText,
                                                ),
                                              ),
                                            ],
                                          ),
                                        ),
                                      ),
                                      const SizedBox(width: 6),
                                      GestureDetector(
                                        onTap: _toggleOrientation,
                                        child: Container(
                                          padding: const EdgeInsets.all(8),
                                          decoration: BoxDecoration(
                                            color: AetherColors.elevatedCard
                                                .withOpacity(0.9),
                                            borderRadius:
                                                BorderRadius.circular(12),
                                            border: Border.all(
                                              color: AetherColors.glassBorder,
                                            ),
                                          ),
                                          child: const Icon(
                                            Icons.screen_rotation_rounded,
                                            size: 17,
                                            color: AetherColors.alabasterText,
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
                                        onTap: () => _seekRelativeSec(-10),
                                        child: Container(
                                          width: 48,
                                          height: 48,
                                          decoration: BoxDecoration(
                                            color: AetherColors.obsidianBg
                                                .withOpacity(0.75),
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
                                        onTap: _togglePlayPause,
                                        child: Container(
                                          width: 64,
                                          height: 64,
                                          decoration: const BoxDecoration(
                                            color: AetherColors.primaryAction,
                                            shape: BoxShape.circle,
                                          ),
                                          child: Icon(
                                            _isPlaying
                                                ? Icons.pause_rounded
                                                : Icons.play_arrow_rounded,
                                            size: 36,
                                            color:
                                                AetherColors.primaryActionInk,
                                          ),
                                        ),
                                      ),
                                      const SizedBox(width: 28),
                                      AetherPressable(
                                        onTap: () => _seekRelativeSec(10),
                                        child: Container(
                                          width: 48,
                                          height: 48,
                                          decoration: BoxDecoration(
                                            color: AetherColors.obsidianBg
                                                .withOpacity(0.75),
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

                                  // Bottom Timeline Scrubber + Speed + Mute + External Fallback Card
                                  Container(
                                    padding: const EdgeInsets.fromLTRB(
                                      14,
                                      10,
                                      14,
                                      12,
                                    ),
                                    decoration: BoxDecoration(
                                      color: AetherColors.consoleBg
                                          .withOpacity(0.92),
                                      borderRadius: BorderRadius.circular(18),
                                      border: Border.all(
                                        color: AetherColors.glassBorder,
                                      ),
                                    ),
                                    child: Column(
                                      mainAxisSize: MainAxisSize.min,
                                      children: [
                                        Row(
                                          children: [
                                            Text(
                                              _fmtMs(activeSliderMs.toInt()),
                                              style: const TextStyle(
                                                fontFamily: 'monospace',
                                                fontSize: 11,
                                                color:
                                                    AetherColors.alabasterText,
                                              ),
                                            ),
                                            Expanded(
                                              child: SliderTheme(
                                                data: SliderTheme.of(context)
                                                    .copyWith(
                                                  activeTrackColor: AetherColors
                                                      .alabasterText,
                                                  inactiveTrackColor:
                                                      AetherColors.elevatedCard,
                                                  thumbColor: AetherColors
                                                      .alabasterText,
                                                  overlayColor: AetherColors
                                                      .alabasterText
                                                      .withOpacity(0.20),
                                                  trackHeight: 3.5,
                                                ),
                                                child: Slider(
                                                  value: activeSliderMs,
                                                  min: 0.0,
                                                  max: _durationMs > 0
                                                      ? _durationMs.toDouble()
                                                      : 1.0,
                                                  onChanged: _durationMs > 0
                                                      ? (v) {
                                                          _hudTimer?.cancel();
                                                          setState(
                                                            () =>
                                                                _draggingMs = v,
                                                          );
                                                        }
                                                      : null,
                                                  onChangeEnd: _durationMs > 0
                                                      ? (v) async {
                                                          final target =
                                                              v.toInt();
                                                          setState(() {
                                                            _draggingMs = null;
                                                            _positionMs =
                                                                target;
                                                          });
                                                          await _engineChannel
                                                              .invokeMethod(
                                                            'localPlayerSeekTo',
                                                            {
                                                              'positionMs':
                                                                  target,
                                                            },
                                                          );
                                                          _resetHudAutoHide();
                                                        }
                                                      : null,
                                                ),
                                              ),
                                            ),
                                            Text(
                                              _durationMs > 0
                                                  ? _fmtMs(_durationMs)
                                                  : '--:--',
                                              style: const TextStyle(
                                                fontFamily: 'monospace',
                                                fontSize: 11,
                                                color:
                                                    AetherColors.mutedSlateText,
                                              ),
                                            ),
                                          ],
                                        ),
                                        const SizedBox(height: 4),
                                        Row(
                                          mainAxisAlignment:
                                              MainAxisAlignment.spaceBetween,
                                          children: [
                                            Row(
                                              children: [
                                                GestureDetector(
                                                  onTap: _toggleMute,
                                                  child: Container(
                                                    padding: const EdgeInsets
                                                        .symmetric(
                                                      horizontal: 10,
                                                      vertical: 6,
                                                    ),
                                                    decoration: BoxDecoration(
                                                      color: AetherColors
                                                          .elevatedCard,
                                                      borderRadius:
                                                          BorderRadius.circular(
                                                        10,
                                                      ),
                                                      border: Border.all(
                                                        color: AetherColors
                                                            .glassBorder,
                                                      ),
                                                    ),
                                                    child: Icon(
                                                      _isMuted
                                                          ? Icons
                                                              .volume_off_rounded
                                                          : Icons
                                                              .volume_up_rounded,
                                                      size: 17,
                                                      color: _isMuted
                                                          ? AetherColors
                                                              .terracottaDanger
                                                          : AetherColors
                                                              .alabasterText,
                                                    ),
                                                  ),
                                                ),
                                                const SizedBox(width: 8),
                                                GestureDetector(
                                                  onTap: _cycleSpeed,
                                                  child: Container(
                                                    padding: const EdgeInsets
                                                        .symmetric(
                                                      horizontal: 10,
                                                      vertical: 6,
                                                    ),
                                                    decoration: BoxDecoration(
                                                      color: AetherColors
                                                          .elevatedCard,
                                                      borderRadius:
                                                          BorderRadius.circular(
                                                        10,
                                                      ),
                                                      border: Border.all(
                                                        color: AetherColors
                                                            .glassBorder,
                                                      ),
                                                    ),
                                                    child: Text(
                                                      tr('Speed: ${displaySpeed}x',
                                                          'Hız: ${displaySpeed}x'),
                                                      style: const TextStyle(
                                                        fontFamily: 'monospace',
                                                        fontSize: 11,
                                                        fontWeight:
                                                            FontWeight.bold,
                                                        color: AetherColors
                                                            .alabasterText,
                                                      ),
                                                    ),
                                                  ),
                                                ),
                                              ],
                                            ),
                                            AetherPressable(
                                              enableHaptics: true,
                                              onTap: _openExternalFallback,
                                              child: Container(
                                                padding:
                                                    const EdgeInsets.symmetric(
                                                  horizontal: 12,
                                                  vertical: 7,
                                                ),
                                                decoration: BoxDecoration(
                                                  color:
                                                      AetherColors.elevatedCard,
                                                  borderRadius:
                                                      BorderRadius.circular(12),
                                                  border: Border.all(
                                                    color: AetherColors
                                                        .glassBorder,
                                                  ),
                                                ),
                                                child: Row(
                                                  mainAxisSize:
                                                      MainAxisSize.min,
                                                  children: [
                                                    const Icon(
                                                      Icons.open_in_new_rounded,
                                                      size: 14,
                                                      color: AetherColors
                                                          .alabasterText,
                                                    ),
                                                    const SizedBox(width: 5),
                                                    Text(
                                                      tr('External Player',
                                                          'Dış Oynatıcı'),
                                                      style: const TextStyle(
                                                        fontSize: 11.5,
                                                        fontWeight:
                                                            FontWeight.w600,
                                                        color: AetherColors
                                                            .alabasterText,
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
                      ),
                    ),

                    // Error Overlay
                    if (_errorMsg != null)
                      Center(
                        child: Container(
                          margin: const EdgeInsets.symmetric(horizontal: 28),
                          padding: const EdgeInsets.all(20),
                          decoration: BoxDecoration(
                            color:
                                AetherColors.graphiteSurface.withOpacity(0.95),
                            borderRadius: BorderRadius.circular(AetherRadius.lg),
                            border: Border.all(color: AetherColors.glassBorder),
                          ),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              const Icon(
                                Icons.error_outline_rounded,
                                size: 32,
                                color: AetherColors.ochreWarning,
                              ),
                              const SizedBox(height: 10),
                              Text(
                                _errorMsg!,
                                textAlign: TextAlign.center,
                                style: const TextStyle(
                                  fontSize: 13.5,
                                  color: AetherColors.alabasterText,
                                ),
                              ),
                              const SizedBox(height: 14),
                              AetherPressable(
                                enableHaptics: true,
                                onTap: _openExternalFallback,
                                child: Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 16,
                                    vertical: 9,
                                  ),
                                  decoration: BoxDecoration(
                                    color: AetherColors.primaryAction,
                                    borderRadius:
                                        BorderRadius.circular(AetherRadius.sm),
                                  ),
                                  child: Text(
                                    tr('Open in External Player',
                                        'Dış Oynatıcıda Aç'),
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
                        ),
                      ),

                    // Floating Overlays (Visible even when main HUD is hidden!)
                    // A. Double-Tap Seek Feedback Badge (-10 sn / +10 sn)
                    if (_doubleTapSeekDeltaSec != 0)
                      Align(
                        alignment: _doubleTapSeekDeltaSec < 0
                            ? const Alignment(-0.65, 0.0)
                            : const Alignment(0.65, 0.0),
                        child: IgnorePointer(
                          child: TweenAnimationBuilder<double>(
                            key: ValueKey('local_dt_$_doubleTapSeekDeltaSec'),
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

                    // B. Vertical Swipe Brightness / Volume HUD Pill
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
                                      : (_volume <= 0.01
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
                                      value: _activeVerticalGesture ==
                                              'brightness'
                                          ? _brightness
                                          : _volume,
                                      backgroundColor:
                                          AetherColors.elevatedCard,
                                      color:
                                          _activeVerticalGesture == 'brightness'
                                              ? AetherColors.ochreWarning
                                              : AetherColors.alabasterText,
                                    ),
                                  ),
                                ),
                                const SizedBox(width: 10),
                                Text(
                                  '%${((_activeVerticalGesture == 'brightness' ? _brightness : _volume) * 100).round()}',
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

                    // C. Horizontal Hold-Drag Dynamic Speed Boost Pill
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
                                color:
                                    AetherColors.sageProtected.withOpacity(0.75),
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
                                  tr('(Release ${_baseSpeed}x)',
                                      '(Bırakınca ${_baseSpeed}x)'),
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
              ),
            ],
          );
        },
      ),
    );
  }
}

class AetherLocalImageViewerScreen extends StatefulWidget {
  final String title;
  final bool isVault;
  final String idOrUri;

  const AetherLocalImageViewerScreen({
    super.key,
    required this.title,
    required this.isVault,
    required this.idOrUri,
  });

  @override
  State<AetherLocalImageViewerScreen> createState() =>
      _AetherLocalImageViewerScreenState();
}

class _AetherLocalImageViewerScreenState
    extends State<AetherLocalImageViewerScreen> {
  static const MethodChannel _engineChannel =
      MethodChannel('com.aether.browser/engine');

  Uint8List? _bytes;
  bool _loading = true;

  @override
  void initState() {
    super.initState();
    _loadImage();
  }

  Future<void> _loadImage() async {
    try {
      final b64 = await _engineChannel.invokeMethod<String>('getLocalImageBytes', {
        'isVault': widget.isVault,
        'id': widget.idOrUri,
        'uri': widget.idOrUri,
      });
      if (!mounted) return;
      setState(() {
        _bytes = b64 != null && b64.isNotEmpty ? base64Decode(b64) : null;
        _loading = false;
      });
    } catch (_) {
      if (mounted) setState(() => _loading = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: Colors.black,
      appBar: AppBar(
        backgroundColor: AetherColors.consoleBg,
        foregroundColor: AetherColors.alabasterText,
        elevation: 0,
        title: Text(
          widget.title,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600),
        ),
      ),
      body: Center(
        child: _loading
            ? const CircularProgressIndicator(
                strokeWidth: 2.2,
                color: AetherColors.alabasterText,
              )
            : _bytes != null
                ? InteractiveViewer(
                    minScale: 0.8,
                    maxScale: 4.5,
                    child: Image.memory(_bytes!, fit: BoxFit.contain),
                  )
                : Text(
                    tr('Unable to load image.', 'Görsel yüklenemedi.'),
                    style: const TextStyle(color: AetherColors.mutedSlateText),
                  ),
      ),
    );
  }
}
