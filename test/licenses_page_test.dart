import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:prism_ui/prism_ui.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:zju_connect/app.dart' show appColorScheme;
import 'package:zju_connect/l10n/ui_localizations.dart';
import 'package:zju_connect/state/providers.dart';
import 'package:zju_connect/ui/kit/dashboard_kit.dart';
import 'package:zju_connect/ui/pages/licenses_page.dart';

Stream<LicenseEntry> _licenses() => Stream.fromIterable(const [
      LicenseEntryWithLineBreaks(['zeta_pkg'], 'Zeta licence text.'),
      LicenseEntryWithLineBreaks(['PureConnect', 'zju-connect'], 'GNU AFFERO GENERAL PUBLIC LICENSE\n\nVersion 3, 19 November 2007'),
      LicenseEntryWithLineBreaks(['alpha_pkg'], 'MIT License\n\nPermission is hereby granted.'),
      LicenseEntryWithLineBreaks(['alpha_pkg'], 'BSD 3-Clause\n\nRedistribution and use.'),
    ]);

Future<void> _pump(WidgetTester tester, Brightness b, {bool pureBlack = false}) async {
  SharedPreferences.setMockInitialValues({});
  final prefs = await SharedPreferences.getInstance();
  tester.view.physicalSize = const Size(1080, 2340);
  tester.view.devicePixelRatio = 2.75;
  addTearDown(tester.view.reset);
  final scheme = appColorScheme(const Color(0xFF007AFF), b, pureBlack: pureBlack);
  await tester.pumpWidget(ProviderScope(
    overrides: [prefsProvider.overrideWithValue(prefs)],
    child: PrismApp(
      locale: const Locale('zh'),
      supportedLocales: const [Locale('zh'), Locale('en')],
      localizationsDelegates: const [AppUiLocalizations.delegate, GlobalWidgetsLocalizations.delegate],
      theme: ThemeData(colorScheme: appColorScheme(const Color(0xFF007AFF), Brightness.light)),
      darkTheme: ThemeData(colorScheme: scheme),
      themeMode: b == Brightness.dark ? ThemeMode.dark : ThemeMode.light,
      builder: (context, child) {
        final s = MediaQuery.sizeOf(context);
        return ViewScope(size: s, isMobile: s.width < mobileBreakpoint, child: child!);
      },
      home: LicensesPage(version: '1.0.5', source: _licenses()),
    ),
  ));
  for (var i = 0; i < 10; i++) {
    await tester.pump(const Duration(milliseconds: 100));
  }
}

void main() {
  test('packages are grouped, PureConnect first, then alphabetical', () async {
    final packages = await collectLicenses(_licenses());
    expect(packages.map((p) => p.name), ['PureConnect', 'zju-connect', 'alpha_pkg', 'zeta_pkg']);
    expect(packages[2].entries, hasLength(2));
  });

  for (final (name, b, black) in [
    ('light', Brightness.light, false),
    ('dark', Brightness.dark, false),
    ('pure black', Brightness.dark, true),
  ]) {
    testWidgets('licences page in the app style ($name)', (tester) async {
      await _pump(tester, b, pureBlack: black);
      expect(tester.takeException(), isNull);
      // App page, not Material's LicensePage.
      expect(find.text('开源许可'), findsOneWidget);
      expect(find.text('PureConnect v1.0.5'), findsOneWidget);
      expect(find.text('GNU AGPL-3.0-only'), findsOneWidget);
      expect(find.text('组件（4）'), findsOneWidget);
      expect(find.text('alpha_pkg'), findsOneWidget);
      expect(find.text('2 个许可'), findsOneWidget);
      // The page surface follows the scheme (dark / pure black too).
      final cs = appColorScheme(const Color(0xFF007AFF), b, pureBlack: black);
      final surface = tester.widgetList<Surface>(find.byType(Surface)).first;
      expect(surface.color, SurfaceLevel.page.colorOf(cs));

      await tester.tap(find.text('alpha_pkg'));
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(milliseconds: 100));
      }
      expect(tester.takeException(), isNull);
      expect(find.text('许可 1 / 2'), findsOneWidget);
      expect(find.text('MIT License'), findsOneWidget);
      expect(find.text('Redistribution and use.'), findsOneWidget);
    });
  }
}
