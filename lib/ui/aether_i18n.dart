import 'package:flutter/foundation.dart';

/// Lightweight reactive EN/TR localization helper.
/// First-launch default is English (`'en'`).
class AetherI18n {
  static final ValueNotifier<String> languageNotifier =
      ValueNotifier<String>('en');

  static String get lang => languageNotifier.value;
  static bool get isTr => languageNotifier.value == 'tr';

  static void setLanguage(String code) {
    final normalized = code == 'tr' ? 'tr' : 'en';
    if (languageNotifier.value != normalized) {
      languageNotifier.value = normalized;
    }
  }
}

/// Returns Turkish when `'tr'` is selected, otherwise English (`'en'`).
String tr(String enText, String trText) => AetherI18n.isTr ? trText : enText;
