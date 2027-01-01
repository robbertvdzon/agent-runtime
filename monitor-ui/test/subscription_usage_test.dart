import 'package:agent_runtime_monitor/subscription_usage.dart';
import 'package:agent_runtime_monitor/usage_dashboard.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

final now = DateTime.utc(2027, 1, 1, 12);
String ago(Duration value) => now.subtract(value).toIso8601String();

Map<String, dynamic> window(double peak, int firstDay, {int lastDay = -1}) => {
  'firstObservedAt': ago(Duration(days: firstDay)),
  'lastObservedAt': ago(Duration(days: lastDay < 0 ? firstDay : lastDay)),
  'peakPercent': peak,
  'peakObservedAt': ago(Duration(days: firstDay)),
};

Map<String, dynamic> limit(
  String type, {
  double? percent,
  Duration? reset,
  List<Map<String, dynamic>> windows = const [],
  List<Map<String, dynamic>> series = const [],
}) => {
  'limitKey': type == 'FIVE_HOUR' ? 'five_hour' : 'seven_day',
  'limitType': type,
  'lastObservedAt': ago(const Duration(minutes: 4)),
  'lastSource': 'CLAUDE_RATE_LIMIT_EVENT',
  'series': series,
  'windows': windows,
  'usedPercent': ?percent,
  if (reset != null) 'resetsAt': now.add(reset).toIso8601String(),
};

Map<String, dynamic> account(
  String vendor,
  List<Map<String, dynamic>> limits, {
  bool simulation = true,
}) => {
  'vendorId': vendor,
  'accountKey': 'default',
  'planLabel': vendor == 'anthropic' ? 'Claude Max 5x' : 'ChatGPT Pro 100',
  'planSource': vendor == 'anthropic' ? 'CONFIGURED' : 'MEASURED',
  'lastObservedAt': ago(const Duration(minutes: 4)),
  'limits': limits,
  if (simulation)
    'simulation': {
      'targetPlan': vendor == 'anthropic' ? 'Claude Pro' : 'ChatGPT Plus',
      'factor': 5,
      'official': vendor == 'anthropic',
    },
};

Map<String, dynamic> response(
  List<Map<String, dynamic>> accounts, {
  List<String> unmeasured = const [],
}) => {
  'generatedAt': now.toIso8601String(),
  'rangeHours': 168,
  'from': ago(const Duration(days: 7)),
  'maxGapMinutes': 60,
  'windowDays': 90,
  'accounts': accounts,
  'unmeasuredVendors': unmeasured,
};

Map<String, dynamic> point(double percent, Duration age, [int window = 0]) => {
  'at': ago(age),
  'usedPercent': percent,
  'window': window,
};

Future<void> show(
  WidgetTester tester,
  Widget child, {
  double width = 1100,
  double scale = 1,
}) async {
  tester.view.physicalSize = Size(width, 2400);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: MediaQuery(
        data: MediaQueryData(
          size: Size(width, 2400),
          textScaler: TextScaler.linear(scale),
        ),
        child: Scaffold(body: SingleChildScrollView(child: child)),
      ),
    ),
  );
  await tester.pump();
}

void main() {
  test('colors change at 70 and 90 percent', () {
    expect(subscriptionColor(69.9), subscriptionColor(0));
    expect(subscriptionColor(70), isNot(subscriptionColor(69.9)));
    expect(subscriptionColor(89.9), subscriptionColor(70));
    expect(subscriptionColor(90), isNot(subscriptionColor(89.9)));
    expect(usagePercent(14), '14%');
    expect(usagePercent(14.25), '14,3%');
    expect(usageDuration(const Duration(hours: 2, minutes: 14)), '2u 14m');
    expect(usageDuration(const Duration(days: 3, hours: 8)), '3d 8u');
  });

  test('lines break at resets and at missing measurements', () {
    final points = [
      point(10, const Duration(hours: 10)),
      point(20, const Duration(hours: 9, minutes: 30)),
      point(30, const Duration(hours: 5)),
      point(1, const Duration(hours: 4, minutes: 40), 1),
    ].map(SubscriptionPoint.new).toList();
    expect(
      subscriptionSegments(
        points,
        const Duration(hours: 1),
      ).map((s) => s.length),
      [2, 1, 1],
    );
  });

  test('downgrade estimate counts windows and needs enough history', () {
    DowngradeEstimate estimate(
      List<Map<String, dynamic>> five,
      List<Map<String, dynamic>> week, [
      double factor = 5,
    ]) => DowngradeEstimate(
      SubscriptionAccount(
        account('anthropic', [
          limit('FIVE_HOUR', windows: five),
          limit('WEEK', windows: week),
        ]),
      ),
      factor,
    );
    final low = [for (var day = 1; day < 31; day++) window(10, day)];
    expect(
      estimate(low, [window(12, 30, lastDay: 1)]).outlook,
      DowngradeOutlook.feasible,
    );
    expect(
      estimate([...low, window(20, 2)], [window(12, 9)]).outlook,
      DowngradeOutlook.tight,
    );
    expect(
      estimate([...low, window(20, 2)], []).exceeded([
        SubscriptionWindow(window(20, 2)),
        SubscriptionWindow(window(19.9, 3)),
      ]),
      1,
    );
    expect(
      estimate([...low, window(40, 2), window(50, 3)], []).outlook,
      DowngradeOutlook.unlikely,
    );
    expect(
      estimate([window(5, 3)], [window(5, 3)]).outlook,
      DowngradeOutlook.insufficientData,
    );
    expect(estimate([], [window(25, 3)]).outlook, DowngradeOutlook.unlikely);
    expect(
      estimate(low, [window(12, 30)], 10).outlook,
      DowngradeOutlook.unlikely,
    );
    expect(estimate([], []).outlook, DowngradeOutlook.insufficientData);
    final idle = estimate([window(0, 20), window(10, 2)], []);
    expect(idle.fiveHour, hasLength(1));
  });

  testWidgets('shows limits, unknown values and missing providers', (
    tester,
  ) async {
    await show(
      tester,
      SubscriptionUsageSection(
        now: () => now,
        load: (_) async => response(
          [
            account('anthropic', [
              limit(
                'FIVE_HOUR',
                percent: 14,
                reset: const Duration(hours: 2, minutes: 14),
              ),
              limit(
                'WEEK',
                percent: 92,
                reset: const Duration(days: 3, hours: 8),
              ),
            ]),
            account('openai', [limit('WEEK')]),
          ],
          unmeasured: ['mistral'],
        ),
      ),
    );
    for (final text in [
      '14%',
      '86%',
      '2u 14m',
      '92%',
      '8%',
      '3d 8u',
      'Bijna op',
    ]) {
      expect(find.text(text), findsOneWidget, reason: text);
    }
    expect(find.text('Onbekend'), findsNWidgets(3));
    expect(find.text('0%'), findsNothing);
    expect(find.textContaining('geen vijfuurslimiet'), findsOneWidget);
    expect(find.textContaining('Mistral: onbekend'), findsOneWidget);
    expect(find.textContaining('buiten Agent Runtime'), findsOneWidget);
  });

  testWidgets('range, line toggles, tooltip and simulation work', (
    tester,
  ) async {
    final paths = <String>[];
    await show(
      tester,
      SubscriptionUsageSection(
        now: () => now,
        load: (path) async {
          paths.add(path);
          return response([
            account('anthropic', [
              limit(
                'FIVE_HOUR',
                percent: 30,
                series: [
                  point(10, const Duration(hours: 2)),
                  point(30, const Duration(hours: 1)),
                ],
                windows: [window(30, 20, lastDay: 1)],
              ),
              limit(
                'WEEK',
                percent: 11,
                series: [point(11, const Duration(hours: 1))],
                windows: [window(11, 20, lastDay: 1)],
              ),
            ]),
          ]);
        },
      ),
    );
    await tester.tap(find.byTooltip('Vorige meting'));
    await tester.pump();
    expect(find.textContaining('5 uur 30% ·'), findsOneWidget);
    expect(find.textContaining('Week 11% ·'), findsOneWidget);
    await tester.tap(
      find.byKey(const Key('subscription-line-anthropic-seven_day')),
    );
    await tester.pump();
    await tester.tap(find.byTooltip('Vorige meting'));
    await tester.pump();
    expect(find.textContaining('5 uur 30% ·'), findsOneWidget);
    expect(find.textContaining('Week 11% ·'), findsNothing);

    expect(find.textContaining('Schatting:'), findsNothing);
    await tester.tap(
      find.byKey(const Key('subscription-simulation-anthropic')),
    );
    await tester.pump();
    expect(find.text('30% → 150%'), findsOneWidget);
    expect(find.text('11% → 55%'), findsOneWidget);
    expect(find.text('1 van 1'), findsOneWidget);
    expect(find.text('Downgraden lijkt niet haalbaar'), findsOneWidget);
    for (var i = 0; i < 4; i++) {
      await tester.tap(find.byTooltip('Factor verlagen'));
      await tester.pump();
    }
    expect(find.text('30% → 90%'), findsOneWidget);
    expect(find.text('Downgraden is krap'), findsOneWidget);

    await tester.tap(find.byKey(const Key('subscription-range-2160')));
    await tester.pump();
    await tester.pump();
    expect(paths.last, endsWith('?hours=2160'));
  });

  testWidgets('a failed refresh keeps the previous measurements', (
    tester,
  ) async {
    var fail = false;
    final key = GlobalKey<SubscriptionUsageSectionState>();
    await show(
      tester,
      SubscriptionUsageSection(
        key: key,
        now: () => now,
        load: (_) async => fail
            ? throw StateError('offline')
            : response([
                account('anthropic', [limit('WEEK', percent: 32)]),
              ]),
      ),
    );
    fail = true;
    await key.currentState!.reload();
    await tester.pump();
    expect(find.text('32%'), findsOneWidget);
    expect(find.textContaining('Verversen is niet gelukt'), findsOneWidget);
  });

  testWidgets('narrow screens and large text do not overflow', (tester) async {
    for (final (width, scale) in [(360.0, 1.0), (360.0, 2.0), (800.0, 1.5)]) {
      await show(
        tester,
        SubscriptionUsageSection(
          key: UniqueKey(),
          now: () => now,
          load: (_) async => response([
            account('anthropic', [
              limit('FIVE_HOUR', percent: 102, windows: [window(102, 20)]),
              limit('WEEK', percent: 75, windows: [window(75, 20)]),
            ]),
          ]),
        ),
        width: width,
        scale: scale,
      );
      await tester.tap(
        find.byKey(const Key('subscription-simulation-anthropic')),
      );
      await tester.pump();
      expect(find.text('Limiet bereikt'), findsOneWidget);
      expect(tester.takeException(), isNull);
    }
  });

  testWidgets('dashboard combines subscriptions with provider shares', (
    tester,
  ) async {
    final paths = <String>[];
    final key = GlobalKey<UsageDashboardState>();
    Map<String, dynamic> usage(String vendor, String kind, int runs) => {
      'project': 'hkh',
      'vendorId': vendor,
      'model': '$vendor-model',
      'kind': kind,
      'attemptCount': runs,
    };
    await show(
      tester,
      SizedBox(
        height: 2400,
        child: UsageDashboard(
          key: key,
          showSubscriptions: true,
          selection: UsageSelection(now: DateTime(2027)),
          load: (path) async {
            paths.add(path);
            return path.contains('subscriptions')
                ? response([
                    account('anthropic', [limit('WEEK', percent: 32)]),
                  ])
                : {
                    'projects': ['hkh'],
                    'rows': <Map<String, dynamic>>[],
                    'providerUsage': [
                      usage('anthropic', 'SUBSCRIPTION', 6),
                      usage('openai', 'API', 3),
                      usage('ollama', 'LOCAL', 1),
                    ],
                  };
          },
        ),
      ),
    );
    await tester.pump();
    expect(find.text('Abonnementsgebruik'), findsOneWidget);
    expect(
      find.textContaining('10 runs · Abonnement 60% · API 30% · Lokaal 10%'),
      findsOneWidget,
    );
    expect(find.text('Ollama'), findsOneWidget);
    await key.currentState!.reload();
    await tester.pump();
    expect(paths.where((p) => p.contains('subscriptions')), hasLength(2));
  });

  testWidgets('scrolling far away keeps the chosen range', (tester) async {
    final paths = <String>[];
    tester.view.physicalSize = const Size(900, 500);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: UsageDashboard(
            showSubscriptions: true,
            selection: UsageSelection(now: DateTime(2027)),
            load: (path) async {
              paths.add(path);
              return path.contains('subscriptions')
                  ? response([
                      account('anthropic', [limit('WEEK', percent: 32)]),
                    ])
                  : {
                      'projects': ['hkh'],
                      'rows': <Map<String, dynamic>>[],
                    };
            },
          ),
        ),
      ),
    );
    await tester.pump();
    await tester.tap(find.byKey(const Key('subscription-range-720')));
    await tester.pumpAndSettle();
    final position = tester
        .state<ScrollableState>(find.byType(Scrollable).first)
        .position;
    for (var i = 0; i < 5; i++) {
      position.jumpTo(position.maxScrollExtent);
      await tester.pump();
    }
    expect(position.pixels, greaterThan(1000));
    position.jumpTo(0);
    await tester.pump();
    final chip = tester.widget<ChoiceChip>(
      find.byKey(const Key('subscription-range-720')),
    );
    expect(chip.selected, isTrue);
    expect(paths.where((p) => p.contains('subscriptions')), hasLength(2));
  });
}
