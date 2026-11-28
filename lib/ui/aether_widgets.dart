import 'dart:math' as math;
import 'dart:ui';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'aether_i18n.dart';
import 'aether_theme.dart';

/// Tactile micro-interaction wrapper: crisp 90ms press scale-down + haptic feedback.
class AetherPressable extends StatefulWidget {
  final Widget child;
  final VoidCallback? onTap;
  final VoidCallback? onLongPress;
  final bool enableHaptics;
  final double pressedScale;
  final HitTestBehavior behavior;

  const AetherPressable({
    super.key,
    required this.child,
    this.onTap,
    this.onLongPress,
    this.enableHaptics = false,
    this.pressedScale = 0.97,
    this.behavior = HitTestBehavior.opaque,
  });

  @override
  State<AetherPressable> createState() => _AetherPressableState();
}

class _AetherPressableState extends State<AetherPressable> {
  bool _isPressed = false;

  void _setPressed(bool value) {
    if (_isPressed != value) {
      setState(() => _isPressed = value);
    }
  }

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      behavior: widget.behavior,
      onTapDown: widget.onTap != null ? (_) => _setPressed(true) : null,
      onTapUp: widget.onTap != null ? (_) => _setPressed(false) : null,
      onTapCancel: widget.onTap != null ? () => _setPressed(false) : null,
      onTap: widget.onTap != null
          ? () {
              if (widget.enableHaptics) {
                HapticFeedback.selectionClick();
              }
              widget.onTap?.call();
            }
          : null,
      onLongPress: widget.onLongPress,
      child: AnimatedScale(
        scale: _isPressed ? widget.pressedScale : 1.0,
        duration: _isPressed ? AetherMotion.press : const Duration(milliseconds: 140),
        curve: AetherMotion.easeOut,
        child: widget.child,
      ),
    );
  }
}

/// Custom 46x26 pill switch replacing stock Material Switch.
class AetherSwitch extends StatelessWidget {
  final bool value;
  final ValueChanged<bool> onChanged;
  final Color activeColor;

  const AetherSwitch({
    super.key,
    required this.value,
    required this.onChanged,
    this.activeColor = AetherColors.sageProtected,
  });

  @override
  Widget build(BuildContext context) {
    return AetherPressable(
      enableHaptics: true,
      pressedScale: 0.94,
      onTap: () => onChanged(!value),
      child: AnimatedContainer(
        duration: const Duration(milliseconds: 180),
        curve: AetherMotion.easeOut,
        width: 46,
        height: 26,
        padding: const EdgeInsets.all(3),
        decoration: BoxDecoration(
          color: value ? activeColor : AetherColors.elevatedCard,
          borderRadius: BorderRadius.circular(13),
          border: Border.all(
            color: value ? activeColor : AetherColors.hairlineStrong,
            width: 1,
          ),
        ),
        child: AnimatedAlign(
          duration: const Duration(milliseconds: 180),
          curve: AetherMotion.easeOut,
          alignment: value ? Alignment.centerRight : Alignment.centerLeft,
          child: Container(
            width: 18,
            height: 18,
            decoration: BoxDecoration(
              color: value ? AetherColors.obsidianBg : AetherColors.alabasterText,
              shape: BoxShape.circle,
            ),
          ),
        ),
      ),
    );
  }
}

/// Authentic full-colour brand marks painted via clean vector paths (no generic Material icons).
class AetherBrandLogo extends StatelessWidget {
  final String brandId;
  final double size;

  const AetherBrandLogo({
    super.key,
    required this.brandId,
    this.size = 24,
  });

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: size,
      height: size,
      child: CustomPaint(
        painter: _BrandLogoPainter(brandId),
      ),
    );
  }
}

class _BrandLogoPainter extends CustomPainter {
  final String brandId;
  _BrandLogoPainter(this.brandId);

  @override
  void paint(Canvas canvas, Size size) {
    final s = size.shortestSide;
    final c = Offset(size.width / 2, size.height / 2);

    switch (brandId) {
      case 'google':
        final stroke = s * 0.19;
        final rect = Rect.fromCircle(center: c, radius: s * 0.36);
        final p = Paint()
          ..style = PaintingStyle.stroke
          ..strokeWidth = stroke
          ..strokeCap = StrokeCap.butt;
        // Blue right-bottom arm
        p.color = const Color(0xFF4285F4);
        canvas.drawArc(rect, -0.1, 1.15, false, p);
        // Green bottom
        p.color = const Color(0xFF34A853);
        canvas.drawArc(rect, 1.0, 1.35, false, p);
        // Yellow left
        p.color = const Color(0xFFFBBC05);
        canvas.drawArc(rect, 2.3, 1.1, false, p);
        // Red top
        p.color = const Color(0xFFEA4335);
        canvas.drawArc(rect, 3.35, 1.95, false, p);
        // Horizontal bar
        canvas.drawLine(
          Offset(c.dx, c.dy),
          Offset(c.dx + s * 0.41, c.dy),
          Paint()
            ..color = const Color(0xFF4285F4)
            ..strokeWidth = stroke
            ..strokeCap = StrokeCap.round,
        );
        break;

      case 'youtube':
        final rr = RRect.fromRectAndRadius(
          Rect.fromCenter(center: c, width: s * 0.94, height: s * 0.66),
          Radius.circular(s * 0.18),
        );
        canvas.drawRRect(rr, Paint()..color = const Color(0xFFFF0000));
        final tri = Path()
          ..moveTo(c.dx - s * 0.10, c.dy - s * 0.14)
          ..lineTo(c.dx + s * 0.18, c.dy)
          ..lineTo(c.dx - s * 0.10, c.dy + s * 0.14)
          ..close();
        canvas.drawPath(tri, Paint()..color = Colors.white);
        break;

      case 'x':
        final pFill = Paint()
          ..color = AetherColors.alabasterText
          ..style = PaintingStyle.stroke
          ..strokeWidth = s * 0.11
          ..strokeCap = StrokeCap.round;
        final pad = s * 0.16;
        // Double-rail diagonal + crisp slash
        canvas.drawLine(Offset(pad, pad), Offset(s - pad, s - pad), pFill);
        canvas.drawLine(Offset(s - pad, pad), Offset(pad, s - pad), pFill);
        break;

      case 'discord':
        final bg = RRect.fromRectAndRadius(
          Rect.fromCenter(center: c, width: s * 0.92, height: s * 0.70),
          Radius.circular(s * 0.24),
        );
        canvas.drawRRect(bg, Paint()..color = const Color(0xFF5865F2));
        final eyePaint = Paint()..color = Colors.white;
        canvas.drawCircle(Offset(c.dx - s * 0.16, c.dy + s * 0.02), s * 0.10, eyePaint);
        canvas.drawCircle(Offset(c.dx + s * 0.16, c.dy + s * 0.02), s * 0.10, eyePaint);
        break;

      case 'github':
        canvas.drawCircle(c, s * 0.44, Paint()..color = const Color(0xFFF3F2EE));
        final dark = Paint()..color = const Color(0xFF0A0A0B);
        // Stylized head + ears + shoulders
        final head = RRect.fromRectAndRadius(
          Rect.fromCenter(center: Offset(c.dx, c.dy + s * 0.03), width: s * 0.46, height: s * 0.36),
          Radius.circular(s * 0.16),
        );
        canvas.drawRRect(head, dark);
        final leftEar = Path()
          ..moveTo(c.dx - s * 0.20, c.dy - s * 0.08)
          ..lineTo(c.dx - s * 0.22, c.dy - s * 0.26)
          ..lineTo(c.dx - s * 0.07, c.dy - s * 0.14)
          ..close();
        final rightEar = Path()
          ..moveTo(c.dx + s * 0.20, c.dy - s * 0.08)
          ..lineTo(c.dx + s * 0.22, c.dy - s * 0.26)
          ..lineTo(c.dx + s * 0.07, c.dy - s * 0.14)
          ..close();
        canvas.drawPath(leftEar, dark);
        canvas.drawPath(rightEar, dark);
        // Neck/body base
        canvas.drawRect(
          Rect.fromCenter(center: Offset(c.dx, c.dy + s * 0.30), width: s * 0.24, height: s * 0.24),
          dark,
        );
        break;

      case 'reddit':
        canvas.drawCircle(c, s * 0.44, Paint()..color = const Color(0xFFFF4500));
        // Snoo head
        canvas.drawOval(
          Rect.fromCenter(center: Offset(c.dx, c.dy + s * 0.06), width: s * 0.56, height: s * 0.40),
          Paint()..color = Colors.white,
        );
        // Eyes
        final eye = Paint()..color = const Color(0xFFFF4500);
        canvas.drawCircle(Offset(c.dx - s * 0.11, c.dy + s * 0.05), s * 0.055, eye);
        canvas.drawCircle(Offset(c.dx + s * 0.11, c.dy + s * 0.05), s * 0.055, eye);
        // Antenna
        canvas.drawLine(
          Offset(c.dx, c.dy - s * 0.12),
          Offset(c.dx + s * 0.10, c.dy - s * 0.25),
          Paint()
            ..color = Colors.white
            ..strokeWidth = s * 0.06
            ..strokeCap = StrokeCap.round,
        );
        canvas.drawCircle(Offset(c.dx + s * 0.15, c.dy - s * 0.25), s * 0.055, Paint()..color = Colors.white);
        break;

      case 'temu':
        final rr = RRect.fromRectAndRadius(
          Rect.fromCenter(center: c, width: s * 0.88, height: s * 0.88),
          Radius.circular(s * 0.24),
        );
        canvas.drawRRect(rr, Paint()..color = const Color(0xFFFB7701));
        final tPaint = Paint()
          ..color = Colors.white
          ..style = PaintingStyle.stroke
          ..strokeWidth = s * 0.115
          ..strokeCap = StrokeCap.round
          ..strokeJoin = StrokeJoin.round;
        // Bold geometric "T"
        canvas.drawLine(
          Offset(c.dx - s * 0.22, c.dy - s * 0.14),
          Offset(c.dx + s * 0.22, c.dy - s * 0.14),
          tPaint,
        );
        canvas.drawLine(
          Offset(c.dx, c.dy - s * 0.14),
          Offset(c.dx, c.dy + s * 0.22),
          tPaint,
        );
        break;

      case 'wikipedia':
        canvas.drawCircle(c, s * 0.44, Paint()..color = const Color(0xFFE7E6E2));
        final tp = TextPainter(
          text: TextSpan(
            text: 'W',
            style: TextStyle(
              fontFamily: 'serif',
              fontSize: s * 0.48,
              fontWeight: FontWeight.w700,
              color: const Color(0xFF111113),
              height: 1.0,
            ),
          ),
          textDirection: TextDirection.ltr,
        )..layout();
        tp.paint(canvas, Offset(c.dx - tp.width / 2, c.dy - tp.height / 2));
        break;

      case 'twitch':
        final box = Path()
          ..moveTo(s * 0.18, s * 0.12)
          ..lineTo(s * 0.88, s * 0.12)
          ..lineTo(s * 0.88, s * 0.64)
          ..lineTo(s * 0.66, s * 0.86)
          ..lineTo(s * 0.46, s * 0.86)
          ..lineTo(s * 0.34, s * 0.92)
          ..lineTo(s * 0.34, s * 0.86)
          ..lineTo(s * 0.18, s * 0.86)
          ..close();
        canvas.drawPath(box, Paint()..color = const Color(0xFF9146FF));
        final inner = Rect.fromLTWH(s * 0.26, s * 0.20, s * 0.54, s * 0.46);
        canvas.drawRect(inner, Paint()..color = Colors.white);
        final eyeP = Paint()..color = const Color(0xFF9146FF);
        canvas.drawRect(Rect.fromLTWH(s * 0.46, s * 0.31, s * 0.08, s * 0.22), eyeP);
        canvas.drawRect(Rect.fromLTWH(s * 0.62, s * 0.31, s * 0.08, s * 0.22), eyeP);
        break;
    }
  }

  @override
  bool shouldRepaint(covariant _BrandLogoPainter oldDelegate) =>
      oldDelegate.brandId != brandId;
}

/// Live 60fps 2-lane architectural signal diagram ("Cihaz -> DoH & TLS Split -> Açık Ağ").
class AetherTunnelSignalDiagram extends StatefulWidget {
  final bool isInAppActive;
  final bool isSystemVpnActive;

  const AetherTunnelSignalDiagram({
    super.key,
    required this.isInAppActive,
    required this.isSystemVpnActive,
  });

  @override
  State<AetherTunnelSignalDiagram> createState() =>
      _AetherTunnelSignalDiagramState();
}

class _AetherTunnelSignalDiagramState extends State<AetherTunnelSignalDiagram>
    with SingleTickerProviderStateMixin {
  late final AnimationController _controller;

  @override
  void initState() {
    super.initState();
    _controller = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 3200),
    );
    if (widget.isInAppActive || widget.isSystemVpnActive) {
      _controller.repeat();
    }
  }

  @override
  void didUpdateWidget(covariant AetherTunnelSignalDiagram oldWidget) {
    super.didUpdateWidget(oldWidget);
    final active = widget.isInAppActive || widget.isSystemVpnActive;
    if (active && !_controller.isAnimating) {
      _controller.repeat();
    } else if (!active && _controller.isAnimating) {
      _controller.stop();
    }
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final bool anyActive = widget.isInAppActive || widget.isSystemVpnActive;
    final Color pulseColor = widget.isSystemVpnActive
        ? AetherColors.sageProtected
        : (widget.isInAppActive
            ? AetherColors.alabasterText
            : AetherColors.subtleText);

    return AnimatedBuilder(
      animation: _controller,
      builder: (context, _) {
        return SizedBox(
          height: 54,
          width: double.infinity,
          child: CustomPaint(
            painter: _SignalDiagramPainter(
              progress: anyActive ? _controller.value : -1.0,
              pulseColor: pulseColor,
              isActive: anyActive,
              dohLabel: 'DoH 443',
              dpiLabel: 'TLS Split',
              deviceLabel: tr('Device', 'Cihaz'),
              networkLabel: tr('Open Web', 'Açık Ağ'),
            ),
          ),
        );
      },
    );
  }
}

class _SignalDiagramPainter extends CustomPainter {
  final double progress;
  final Color pulseColor;
  final bool isActive;
  final String dohLabel;
  final String dpiLabel;
  final String deviceLabel;
  final String networkLabel;

  _SignalDiagramPainter({
    required this.progress,
    required this.pulseColor,
    required this.isActive,
    required this.dohLabel,
    required this.dpiLabel,
    required this.deviceLabel,
    required this.networkLabel,
  });

  @override
  void paint(Canvas canvas, Size size) {
    final double w = size.width;
    final double h = size.height;
    final double topY = h * 0.28;
    final double botY = h * 0.72;
    final double midY = h * 0.50;

    final double leftX = 34;
    final double rightX = w - 38;
    final double midLeft = leftX + (rightX - leftX) * 0.22;
    final double midRight = rightX - (rightX - leftX) * 0.22;

    final linePaint = Paint()
      ..color = AetherColors.glassBorder
      ..strokeWidth = 1.2
      ..style = PaintingStyle.stroke;

    // Top lane path (DoH)
    final topPath = Path()
      ..moveTo(leftX, midY)
      ..cubicTo(leftX + 18, midY, midLeft - 14, topY, midLeft, topY)
      ..lineTo(midRight, topY)
      ..cubicTo(midRight + 14, topY, rightX - 18, midY, rightX, midY);

    // Bottom lane path (TLS Split)
    final botPath = Path()
      ..moveTo(leftX, midY)
      ..cubicTo(leftX + 18, midY, midLeft - 14, botY, midLeft, botY)
      ..lineTo(midRight, botY)
      ..cubicTo(midRight + 14, botY, rightX - 18, midY, rightX, midY);

    canvas.drawPath(topPath, linePaint);
    canvas.drawPath(botPath, linePaint);

    // Subtle pill badges on both lanes
    _drawLaneChip(canvas, Offset((midLeft + midRight) / 2, topY), dohLabel);
    _drawLaneChip(canvas, Offset((midLeft + midRight) / 2, botY), dpiLabel);

    // Animated signal pulses along both lanes
    if (isActive && progress >= 0) {
      _drawPulseOnPath(canvas, topPath, progress, pulseColor);
      _drawPulseOnPath(canvas, botPath, (progress + 0.45) % 1.0, pulseColor);
    }

    // Endpoints
    _drawEndpointLabel(canvas, Offset(0, midY), deviceLabel, alignLeft: true);
    _drawEndpointLabel(canvas, Offset(w, midY), networkLabel, alignLeft: false);
  }

  void _drawLaneChip(Canvas canvas, Offset center, String text) {
    final tp = TextPainter(
      text: TextSpan(
        text: text,
        style: TextStyle(
          fontFamily: 'monospace',
          fontSize: 9.5,
          fontWeight: FontWeight.w500,
          color: isActive ? AetherColors.mutedSlateText : AetherColors.subtleText,
        ),
      ),
      textDirection: TextDirection.ltr,
    )..layout();

    final rect = RRect.fromRectAndRadius(
      Rect.fromCenter(center: center, width: tp.width + 14, height: 17),
      const Radius.circular(6),
    );
    canvas.drawRRect(rect, Paint()..color = AetherColors.graphiteSurface);
    canvas.drawRRect(
      rect,
      Paint()
        ..color = AetherColors.glassBorder
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1,
    );
    tp.paint(canvas, Offset(center.dx - tp.width / 2, center.dy - tp.height / 2));
  }

  void _drawEndpointLabel(Canvas canvas, Offset edge, String text, {required bool alignLeft}) {
    final tp = TextPainter(
      text: TextSpan(
        text: text,
        style: TextStyle(
          fontSize: 10.5,
          fontWeight: FontWeight.w600,
          color: isActive ? AetherColors.alabasterText : AetherColors.mutedSlateText,
        ),
      ),
      textDirection: TextDirection.ltr,
    )..layout();
    final dx = alignLeft ? edge.dx : edge.dx - tp.width;
    tp.paint(canvas, Offset(dx, edge.dy - tp.height / 2));
  }

  void _drawPulseOnPath(Canvas canvas, Path path, double t, Color color) {
    final metrics = path.computeMetrics().toList();
    if (metrics.isEmpty) return;
    final m = metrics.first;
    final len = m.length;
    final dist = len * t;
    final tangent = m.getTangentForOffset(dist);
    if (tangent == null) return;

    // Soft trail
    final trailStart = math.max(0.0, dist - 22.0);
    final sub = m.extractPath(trailStart, dist);
    canvas.drawPath(
      sub,
      Paint()
        ..color = color.withOpacity(0.55)
        ..strokeWidth = 2.0
        ..style = PaintingStyle.stroke
        ..strokeCap = StrokeCap.round,
    );

    // Crisp leading dot
    canvas.drawCircle(tangent.position, 2.8, Paint()..color = color);
  }

  @override
  bool shouldRepaint(covariant _SignalDiagramPainter oldDelegate) =>
      oldDelegate.progress != progress ||
      oldDelegate.pulseColor != pulseColor ||
      oldDelegate.isActive != isActive ||
      oldDelegate.deviceLabel != deviceLabel ||
      oldDelegate.networkLabel != networkLabel;
}

/// Frosted floating notification toast (zero default SnackBar).
class AetherCustomToastCard extends StatelessWidget {
  final AetherToastMessage toast;
  final VoidCallback onDismiss;

  const AetherCustomToastCard({
    super.key,
    required this.toast,
    required this.onDismiss,
  });

  @override
  Widget build(BuildContext context) {
    final Color accent = switch (toast.tone) {
      ToastTone.shieldSuccess => AetherColors.sageProtected,
      ToastTone.securityWarning => AetherColors.ochreWarning,
      ToastTone.downloadInfo => AetherColors.alabasterText,
    };
    final IconData icon = switch (toast.tone) {
      ToastTone.shieldSuccess => Icons.verified_user_outlined,
      ToastTone.securityWarning => Icons.info_outline_rounded,
      ToastTone.downloadInfo => Icons.arrow_circle_down_outlined,
    };

    return AetherPressable(
      onTap: onDismiss,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 460),
        child: ClipRRect(
          borderRadius: BorderRadius.circular(AetherRadius.lg),
          child: BackdropFilter(
            filter: ImageFilter.blur(sigmaX: 12, sigmaY: 12),
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 11),
              decoration: BoxDecoration(
                color: AetherColors.graphiteSurface.withOpacity(0.90),
                borderRadius: BorderRadius.circular(AetherRadius.lg),
                border: Border.all(color: AetherColors.hairlineStrong),
              ),
              child: Row(
                children: [
                  Container(
                    width: 3,
                    height: 30,
                    decoration: BoxDecoration(
                      color: accent,
                      borderRadius: BorderRadius.circular(2),
                    ),
                  ),
                  const SizedBox(width: 11),
                  Icon(icon, size: 18, color: accent),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text(
                          toast.title,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                            fontSize: 13.5,
                            fontWeight: FontWeight.w600,
                            color: AetherColors.alabasterText,
                          ),
                        ),
                        const SizedBox(height: 1),
                        Text(
                          toast.subtitle,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                            fontSize: 12,
                            color: AetherColors.mutedSlateText,
                          ),
                        ),
                      ],
                    ),
                  ),
                  const SizedBox(width: 8),
                  const Icon(
                    Icons.close_rounded,
                    size: 16,
                    color: AetherColors.subtleText,
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// 44x44 ergonomic dock navigation button with optional active indicator dot or badge.
class AetherDockButton extends StatelessWidget {
  final IconData icon;
  final String tooltip;
  final String? badge;
  final Color? badgeColor;
  final Color? color;
  final bool isActive;
  final VoidCallback onTap;

  const AetherDockButton({
    super.key,
    required this.icon,
    required this.tooltip,
    this.badge,
    this.badgeColor,
    this.color,
    this.isActive = false,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    return AetherPressable(
      onTap: onTap,
      enableHaptics: true,
      pressedScale: 0.90,
      child: SizedBox(
        width: 48,
        height: 44,
        child: Stack(
          alignment: Alignment.center,
          clipBehavior: Clip.none,
          children: [
            Icon(
              icon,
              size: 20,
              color: color ??
                  (isActive
                      ? AetherColors.alabasterText
                      : AetherColors.mutedSlateText),
            ),
            if (isActive && badge == null)
              Positioned(
                bottom: 4,
                child: Container(
                  width: 4,
                  height: 4,
                  decoration: const BoxDecoration(
                    color: AetherColors.alabasterText,
                    shape: BoxShape.circle,
                  ),
                ),
              ),
            if (badge != null)
              Positioned(
                top: 4,
                right: 4,
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 1),
                  decoration: BoxDecoration(
                    color: badgeColor ?? AetherColors.ochreWarning,
                    borderRadius: BorderRadius.circular(8),
                  ),
                  child: Text(
                    badge!,
                    style: const TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 9,
                      fontWeight: FontWeight.bold,
                      color: AetherColors.obsidianBg,
                    ),
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

/// Custom Downloads & Vault dock button:
/// - Active downloads: live progress ring rotating around active download count.
/// - Failed downloads (no active): download icon with compact red X badge.
/// - Idle: clean download icon without noise badges.
class AetherDownloadDockButton extends StatelessWidget {
  final int activeCount;
  final double averageProgress;
  final bool hasFailed;
  final VoidCallback onTap;

  const AetherDownloadDockButton({
    super.key,
    required this.activeCount,
    required this.averageProgress,
    required this.hasFailed,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    return Tooltip(
      message: tr('Downloads', 'İndirilenler'),
      child: AetherPressable(
        onTap: onTap,
        enableHaptics: true,
        pressedScale: 0.90,
        child: SizedBox(
          width: 48,
          height: 44,
          child: Center(
            child: activeCount > 0
                ? SizedBox(
                    width: 26,
                    height: 26,
                    child: Stack(
                      alignment: Alignment.center,
                      children: [
                        CircularProgressIndicator(
                          value: averageProgress.clamp(0.08, 0.98),
                          strokeWidth: 2.2,
                          backgroundColor: AetherColors.glassBorder,
                          color: AetherColors.alabasterText,
                        ),
                        Text(
                          '$activeCount',
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 10.5,
                            fontWeight: FontWeight.w700,
                            color: AetherColors.alabasterText,
                          ),
                        ),
                      ],
                    ),
                  )
                : Stack(
                    clipBehavior: Clip.none,
                    alignment: Alignment.center,
                    children: [
                      const Icon(
                        Icons.arrow_circle_down_outlined,
                        size: 22,
                        color: AetherColors.mutedSlateText,
                      ),
                      if (hasFailed)
                        Positioned(
                          right: -4,
                          top: -3,
                          child: Container(
                            width: 14,
                            height: 14,
                            decoration: BoxDecoration(
                              color: AetherColors.terracottaDanger,
                              shape: BoxShape.circle,
                              border: Border.all(
                                color: AetherColors.consoleBg,
                                width: 1.3,
                              ),
                            ),
                            child: const Icon(
                              Icons.close_rounded,
                              size: 9,
                              color: Colors.white,
                            ),
                          ),
                        ),
                    ],
                  ),
          ),
        ),
      ),
    );
  }
}

/// 44x44 tab switcher counter dock icon.
class AetherTabCounterButton extends StatelessWidget {
  final int count;
  final VoidCallback onTap;

  const AetherTabCounterButton({
    super.key,
    required this.count,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    return AetherPressable(
      onTap: onTap,
      enableHaptics: true,
      pressedScale: 0.90,
      child: SizedBox(
        width: 48,
        height: 44,
        child: Center(
          child: Container(
            width: 21,
            height: 21,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(6),
              border: Border.all(
                color: AetherColors.mutedSlateText,
                width: 1.5,
              ),
            ),
            child: Text(
              '$count',
              style: const TextStyle(
                fontFamily: 'monospace',
                fontSize: 10.5,
                fontWeight: FontWeight.w700,
                color: AetherColors.alabasterText,
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// Architectural OLED backdrop with radial-masked dot grid, subtle zenith mist, and orbital arcs.
class AetherAtmosphereBackdrop extends StatelessWidget {
  final bool isSystemVpnActive;

  const AetherAtmosphereBackdrop({
    super.key,
    required this.isSystemVpnActive,
  });

  @override
  Widget build(BuildContext context) {
    return IgnorePointer(
      child: TweenAnimationBuilder<double>(
        tween: Tween<double>(end: isSystemVpnActive ? 1.0 : 0.0),
        duration: const Duration(milliseconds: 520),
        curve: AetherMotion.easeOut,
        builder: (context, vpnMix, _) {
          return CustomPaint(
            painter: _AetherAtmospherePainter(vpnMix),
            size: Size.infinite,
          );
        },
      ),
    );
  }
}

class _AetherAtmospherePainter extends CustomPainter {
  final double vpnMix;
  _AetherAtmospherePainter(this.vpnMix);

  @override
  void paint(Canvas canvas, Size size) {
    final double w = size.width;
    final double h = size.height;
    if (w <= 0 || h <= 0) return;

    final Color zenithTint = Color.lerp(
      AetherColors.alabasterText,
      AetherColors.sageProtected,
      vpnMix,
    )!;

    // 1. Soft zenith radial mist behind top header & hero
    final Offset mistCenter = Offset(w * 0.5, -h * 0.06);
    final double mistRadius = w * 0.92;
    final Rect mistRect = Rect.fromCircle(center: mistCenter, radius: mistRadius);
    final double mistAlpha = 0.105 + (0.04 * vpnMix);
    final Paint mistPaint = Paint()
      ..shader = RadialGradient(
        colors: [
          zenithTint.withOpacity(mistAlpha),
          zenithTint.withOpacity(mistAlpha * 0.40),
          Colors.transparent,
        ],
        stops: const [0.0, 0.45, 1.0],
      ).createShader(mistRect);
    canvas.drawRect(
      Rect.fromLTWH(0, 0, w, (h * 0.55).clamp(240.0, h)),
      mistPaint,
    );

    // 2. Concentric geometric orbital arcs + degree tick marks
    final Offset arcCenter = Offset(w * 0.5, -w * 0.30);
    final double innerR = w * 0.62;
    final double outerR = w * 0.80;

    final Paint innerArcPaint = Paint()
      ..color = zenithTint.withOpacity(0.09 + 0.04 * vpnMix)
      ..style = PaintingStyle.stroke
      ..strokeWidth = 0.95;
    canvas.drawArc(
      Rect.fromCircle(center: arcCenter, radius: innerR),
      0.35,
      math.pi - 0.70,
      false,
      innerArcPaint,
    );

    final Paint outerArcPaint = Paint()
      ..color = zenithTint.withOpacity(0.05 + 0.03 * vpnMix)
      ..style = PaintingStyle.stroke
      ..strokeWidth = 0.8;
    canvas.drawArc(
      Rect.fromCircle(center: arcCenter, radius: outerR),
      0.42,
      math.pi - 0.84,
      false,
      outerArcPaint,
    );

    final Paint tickPaint = Paint()
      ..color = zenithTint.withOpacity(0.11 + 0.04 * vpnMix)
      ..strokeWidth = 1.0
      ..strokeCap = StrokeCap.round;
    for (int deg = 30; deg <= 150; deg += 12) {
      final double rad = deg * math.pi / 180.0;
      final Offset p1 = Offset(
        arcCenter.dx + math.cos(rad) * (innerR - 3.0),
        arcCenter.dy + math.sin(rad) * (innerR - 3.0),
      );
      final Offset p2 = Offset(
        arcCenter.dx + math.cos(rad) * (innerR + 3.0),
        arcCenter.dy + math.sin(rad) * (innerR + 3.0),
      );
      canvas.drawLine(p1, p2, tickPaint);
    }

    // 3. Radial-masked fine architectural dot matrix in the upper 42%
    const double pitch = 24.0;
    final double maxDotY = h * 0.44;
    final Offset focus = Offset(w * 0.5, h * 0.12);
    final double maxDist = w * 0.65;
    final Paint dotPaint = Paint()..style = PaintingStyle.fill;

    for (double y = 16.0; y < maxDotY; y += pitch) {
      for (double x = 16.0; x < w; x += pitch) {
        final double dist = (Offset(x, y) - focus).distance;
        final double factor = (1.0 - (dist / maxDist)).clamp(0.0, 1.0);
        if (factor <= 0.02) continue;
        final double alpha = 0.125 * factor * factor;
        dotPaint.color = zenithTint.withOpacity(alpha);
        canvas.drawCircle(Offset(x, y), 1.0, dotPaint);
      }
    }
  }

  @override
  bool shouldRepaint(covariant _AetherAtmospherePainter oldDelegate) =>
      oldDelegate.vpnMix != vpnMix;
}

/// Minimalist geometric "A" prism monogram emblem inside a graphite squircle.
class AetherMonogramMark extends StatelessWidget {
  final double size;
  final bool isSystemVpnActive;

  const AetherMonogramMark({
    super.key,
    this.size = 42,
    this.isSystemVpnActive = false,
  });

  @override
  Widget build(BuildContext context) {
    return AnimatedContainer(
      duration: const Duration(milliseconds: 280),
      curve: AetherMotion.easeOut,
      width: size,
      height: size,
      decoration: BoxDecoration(
        color: AetherColors.graphiteSurface,
        borderRadius: BorderRadius.circular(size * 0.30),
        border: Border.all(
          color: isSystemVpnActive
              ? AetherColors.sageProtected.withOpacity(0.55)
              : AetherColors.hairlineStrong,
          width: 1.0,
        ),
      ),
      child: CustomPaint(
        painter: _AetherMonogramPainter(isSystemVpnActive),
      ),
    );
  }
}

class _AetherMonogramPainter extends CustomPainter {
  final bool isSystemVpnActive;
  _AetherMonogramPainter(this.isSystemVpnActive);

  @override
  void paint(Canvas canvas, Size size) {
    final double s = size.shortestSide;
    final double cx = size.width / 2;
    final double cy = size.height / 2;

    final Paint strokePaint = Paint()
      ..color = AetherColors.alabasterText
      ..style = PaintingStyle.stroke
      ..strokeWidth = s * 0.068
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round;

    // Sharp geometric apex chevron "A"
    final Path chevron = Path()
      ..moveTo(cx - s * 0.21, cy + s * 0.20)
      ..lineTo(cx, cy - s * 0.21)
      ..lineTo(cx + s * 0.21, cy + s * 0.20);
    canvas.drawPath(chevron, strokePaint);

    // Subtle floating crossbar / split signal bar
    final Paint barPaint = Paint()
      ..color = isSystemVpnActive
          ? AetherColors.sageProtected
          : AetherColors.mutedSlateText
      ..style = PaintingStyle.stroke
      ..strokeWidth = s * 0.058
      ..strokeCap = StrokeCap.round;
    canvas.drawLine(
      Offset(cx - s * 0.11, cy + s * 0.07),
      Offset(cx + s * 0.11, cy + s * 0.07),
      barPaint,
    );

    if (isSystemVpnActive) {
      canvas.drawCircle(
        Offset(cx, cy - s * 0.21),
        s * 0.045,
        Paint()..color = AetherColors.sageProtected,
      );
    }
  }

  @override
  bool shouldRepaint(covariant _AetherMonogramPainter oldDelegate) =>
      oldDelegate.isSystemVpnActive != isSystemVpnActive;
}

/// Smooth tactile route transition for dedicated Settings and Downloads screens.
class AetherScreenRoute<T> extends PageRouteBuilder<T> {
  final Widget page;

  AetherScreenRoute({required this.page})
      : super(
          transitionDuration: const Duration(milliseconds: 240),
          reverseTransitionDuration: const Duration(milliseconds: 200),
          pageBuilder: (_, __, ___) => page,
          transitionsBuilder: (_, animation, __, child) {
            final curved = CurvedAnimation(
              parent: animation,
              curve: AetherMotion.easeEnter,
              reverseCurve: Curves.easeInCubic,
            );
            return FadeTransition(
              opacity: curved,
              child: SlideTransition(
                position: Tween<Offset>(
                  begin: const Offset(0.0, 0.045),
                  end: Offset.zero,
                ).animate(curved),
                child: child,
              ),
            );
          },
        );
}
