import 'package:flutter/material.dart';

/// Obsidian & Warm Bone design tokens (zero violet/neon slop).
class AetherColors {
  static const Color obsidianBg = Color(0xFF0A0A0B);
  static const Color consoleBg = Color(0xFF111113);
  static const Color graphiteSurface = Color(0xFF151518);
  static const Color elevatedCard = Color(0xFF1E1E22);
  static const Color surfacePressed = Color(0xFF26262B);
  static const Color glassBorder = Color(0xFF2C2C32);
  static const Color hairlineStrong = Color(0xFF3E3E45);

  static const Color alabasterText = Color(0xFFF3F2EE);
  static const Color mutedSlateText = Color(0xFF8E8D88);
  static const Color subtleText = Color(0xFF63625E);

  static const Color primaryAction = Color(0xFFF3F2EE);
  static const Color primaryActionInk = Color(0xFF0A0A0B);
  static const Color accentSoft = Color(0xFF222226);

  static const Color sageProtected = Color(0xFF3DA66E);
  static const Color sageProtectedSoft = Color(0xFF122119);

  static const Color ochreWarning = Color(0xFFD4944C);
  static const Color ochreWarningSoft = Color(0xFF231A10);

  static const Color terracottaDanger = Color(0xFFC95A5A);
  static const Color terracottaDangerSoft = Color(0xFF241414);
}

class AetherRadius {
  static const double sm = 8.0;
  static const double md = 12.0;
  static const double lg = 16.0;
  static const double xl = 22.0;
}

class AetherMotion {
  static const Curve easeOut = Cubic(0.2, 0.8, 0.2, 1.0);
  static const Curve easeEnter = Cubic(0.22, 1.0, 0.36, 1.0);
  static const Duration press = Duration(milliseconds: 90);
  static const Duration ui = Duration(milliseconds: 200);
}

enum ToastTone { shieldSuccess, securityWarning, downloadInfo }

class AetherToastMessage {
  final String title;
  final String subtitle;
  final ToastTone tone;
  final int timestamp;

  AetherToastMessage({
    required this.title,
    required this.subtitle,
    this.tone = ToastTone.shieldSuccess,
  }) : timestamp = DateTime.now().millisecondsSinceEpoch;
}

class BrowserTab {
  final String id;
  String url;
  String title;
  bool isHomePage;
  int lastAccessedMs;

  BrowserTab({
    required this.id,
    required this.url,
    required this.title,
    this.isHomePage = false,
    int? lastAccessedMs,
  }) : lastAccessedMs =
            lastAccessedMs ?? DateTime.now().millisecondsSinceEpoch;

  Map<String, dynamic> toMap() => {
        'id': id,
        'url': url,
        'title': title,
        'isHomePage': isHomePage,
        'lastAccessedMs': lastAccessedMs,
      };

  factory BrowserTab.fromMap(Map<String, dynamic> map) {
    final rawUrl = (map['url'] as String?) ?? '';
    return BrowserTab(
      id: (map['id'] as String?) ??
          'tab_${DateTime.now().millisecondsSinceEpoch}',
      url: rawUrl,
      title: (map['title'] as String?) ?? 'Yeni Sekme',
      isHomePage: map['isHomePage'] == true || rawUrl.isEmpty,
      lastAccessedMs: (map['lastAccessedMs'] as num?)?.toInt(),
    );
  }
}

class FrequentDomainEntry {
  final String host;
  final String url;
  final String title;
  final int visitCount;
  final int lastVisitedMs;

  const FrequentDomainEntry({
    required this.host,
    required this.url,
    required this.title,
    required this.visitCount,
    required this.lastVisitedMs,
  });

  factory FrequentDomainEntry.fromMap(Map<String, dynamic> map) {
    final host = (map['host'] as String?) ?? '';
    return FrequentDomainEntry(
      host: host,
      url: (map['url'] as String?) ?? '',
      title: (map['title'] as String?) ?? host,
      visitCount: (map['visitCount'] as num?)?.toInt() ?? 1,
      lastVisitedMs: (map['lastVisitedMs'] as num?)?.toInt() ?? 0,
    );
  }
}
