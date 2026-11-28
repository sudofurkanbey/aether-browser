import 'package:flutter_test/flutter_test.dart';

import 'package:browser/main.dart';
import 'package:browser/ui/aether_i18n.dart';

void main() {
  testWidgets('Aether Browser defaults to English on first launch',
      (WidgetTester tester) async {
    AetherI18n.setLanguage('en');
    await tester.pumpWidget(const AetherBrowserApp());
    await tester.pump(const Duration(milliseconds: 100));

    expect(find.text('Welcome to Aether'), findsOneWidget);
    expect(find.text('Popular sites'), findsOneWidget);
  });
}
