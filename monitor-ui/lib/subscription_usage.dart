import 'dart:math' as math;

import 'package:flutter/material.dart';

const _ink = Color(0xff203c32);
const _muted = Color(0xff697c72);
const _line = Color(0xffe1e9e4);
const _soft = Color(0xffeff5f1);

/// Status colors are reserved for meters; chart lines use their own colors.
const _good = Color(0xff2d8058);
const _warning = Color(0xffc77700);
const _critical = Color(0xffb3261e);

const _ranges = {
  24: '24 uur',
  168: '7 dagen',
  720: '30 dagen',
  2160: '90 dagen',
};

Color subscriptionColor(double percent) => percent >= 90
    ? _critical
    : percent >= 70
    ? _warning
    : _good;

String usagePercent(double value) {
  final rounded = value.toStringAsFixed(1);
  return '${(rounded.endsWith('.0') ? rounded.substring(0, rounded.length - 2) : rounded).replaceAll('.', ',')}%';
}

String usageDuration(Duration value) {
  if (value.inMinutes < 1) return 'minder dan 1m';
  final days = value.inDays, hours = value.inHours % 24;
  final minutes = value.inMinutes % 60;
  if (days > 0) return '${days}d ${hours}u';
  return hours > 0 ? '${hours}u ${minutes}m' : '${minutes}m';
}

String _two(int value) => value.toString().padLeft(2, '0');
String _clock(DateTime at) => '${_two(at.hour)}:${_two(at.minute)}';
String usageMoment(DateTime at) =>
    '${at.day} ${const ['jan', 'feb', 'mrt', 'apr', 'mei', 'jun', 'jul', 'aug', 'sep', 'okt', 'nov', 'dec'][at.month - 1]} ${_clock(at)}';

String providerName(String vendor) => switch (vendor) {
  'anthropic' => 'Claude',
  'openai' => 'OpenAI',
  'mistral' => 'Mistral',
  'ollama' => 'Ollama',
  'elevenlabs' => 'ElevenLabs',
  'local' => 'Whisper (lokaal)',
  _ => vendor,
};

DateTime _time(Object? value) => DateTime.parse(value as String).toLocal();
DateTime? _optionalTime(Object? value) => value == null ? null : _time(value);
List<Map<String, dynamic>> _maps(Object? value) =>
    (value as List? ?? const []).cast<Map<String, dynamic>>();

class SubscriptionPoint {
  SubscriptionPoint(Map<String, dynamic> json)
    : at = _time(json['at']),
      percent = (json['usedPercent'] as num).toDouble(),
      window = (json['window'] as num).toInt();
  final DateTime at;
  final double percent;
  final int window;
}

class SubscriptionWindow {
  SubscriptionWindow(Map<String, dynamic> json)
    : first = _time(json['firstObservedAt']),
      last = _time(json['lastObservedAt']),
      peak = (json['peakPercent'] as num).toDouble(),
      peakAt = _time(json['peakObservedAt']);
  final DateTime first, last, peakAt;
  final double peak;
}

class SubscriptionLimit {
  SubscriptionLimit(Map<String, dynamic> json)
    : key = json['limitKey'] as String,
      type = json['limitType'] as String,
      _label = json['limitLabel'] as String?,
      percent = (json['usedPercent'] as num?)?.toDouble(),
      resetsAt = _optionalTime(json['resetsAt']),
      observedAt = _time(json['lastObservedAt']),
      series = _maps(json['series']).map(SubscriptionPoint.new).toList(),
      windows = _maps(json['windows']).map(SubscriptionWindow.new).toList();
  final String key, type;
  final String? _label;
  final double? percent;
  final DateTime? resetsAt;
  final DateTime observedAt;
  final List<SubscriptionPoint> series;
  final List<SubscriptionWindow> windows;
  String get label =>
      _label ??
      switch (type) {
        'FIVE_HOUR' => '5 uur',
        'WEEK' => 'Week',
        _ => key,
      };
}

class SubscriptionAccount {
  SubscriptionAccount(Map<String, dynamic> json)
    : vendor = json['vendorId'] as String,
      account = json['accountKey'] as String,
      plan = json['planLabel'] as String,
      planSource = json['planSource'] as String,
      observedAt = _time(json['lastObservedAt']),
      limits = _maps(json['limits']).map(SubscriptionLimit.new).toList(),
      simulation = json['simulation'] as Map<String, dynamic>?;
  final String vendor, account, plan, planSource;
  final DateTime observedAt;
  final List<SubscriptionLimit> limits;
  final Map<String, dynamic>? simulation;
  String get id => '$vendor/$account';
  List<SubscriptionWindow> windows(String type) =>
      limits.where((l) => l.type == type).expand((l) => l.windows).toList();
  bool has(String type) => limits.any((l) => l.type == type);
}

enum DowngradeOutlook { insufficientData, feasible, tight, unlikely }

/// Estimate for a cheaper plan, based on measured window peaks only.
class DowngradeEstimate {
  DowngradeEstimate(SubscriptionAccount account, this.factor)
    : // Idle windows would make the share of exceeded windows look too favorable.
      fiveHour = account.windows('FIVE_HOUR').where((w) => w.peak > 0).toList(),
      week = account.windows('WEEK');
  static const minimumDays = 14;
  final double factor;
  final List<SubscriptionWindow> fiveHour, week;

  /// Share of the current plan that equals 100% of the cheaper plan.
  double get threshold => 100 / factor;
  static double? peak(List<SubscriptionWindow> windows) =>
      windows.isEmpty ? null : windows.map((w) => w.peak).reduce(math.max);
  int exceeded(List<SubscriptionWindow> windows) =>
      windows.where((w) => w.peak * factor >= 100 - 1e-9).length;
  int get measuredDays {
    final all = [...fiveHour, ...week];
    if (all.isEmpty) return 0;
    final first = all
        .map((w) => w.first)
        .reduce((a, b) => a.isBefore(b) ? a : b);
    final last = all.map((w) => w.last).reduce((a, b) => a.isAfter(b) ? a : b);
    return last.difference(first).inDays;
  }

  DowngradeOutlook get outlook {
    // An exceeded week is conclusive early; a quiet start is not.
    if (exceeded(week) > 0) return DowngradeOutlook.unlikely;
    if (measuredDays < minimumDays) return DowngradeOutlook.insufficientData;
    final blocked = exceeded(fiveHour);
    if (blocked > 0 && blocked / fiveHour.length > .05) {
      return DowngradeOutlook.unlikely;
    }
    final highest = math.max(peak(fiveHour) ?? 0, peak(week) ?? 0) * factor;
    return blocked > 0 || highest >= 80
        ? DowngradeOutlook.tight
        : DowngradeOutlook.feasible;
  }
}

class SubscriptionUsageSection extends StatefulWidget {
  const SubscriptionUsageSection({super.key, required this.load, this.now});
  final Future<Map<String, dynamic>> Function(String path) load;
  final DateTime Function()? now;
  @override
  State<SubscriptionUsageSection> createState() =>
      SubscriptionUsageSectionState();
}

class SubscriptionUsageSectionState extends State<SubscriptionUsageSection>
    with AutomaticKeepAliveClientMixin {
  /// Scrolling away in the surrounding list must not reset the chosen range.
  @override
  bool get wantKeepAlive => true;

  List<SubscriptionAccount>? accounts;
  List<String> unmeasured = [];
  int hours = 168, maxGapMinutes = 20, request = 0;
  DateTime? from, through;
  bool loading = true, failed = false;
  final hidden = <String>{};
  final simulated = <String>{};
  final factors = <String, double>{};

  DateTime get now => widget.now?.call() ?? DateTime.now();

  @override
  void initState() {
    super.initState();
    reload();
  }

  @override
  void dispose() {
    request++;
    super.dispose();
  }

  Future<void> reload() async {
    final current = ++request;
    setState(() => loading = true);
    try {
      final data = await widget.load(
        '/v2/management/usage/subscriptions?hours=$hours',
      );
      if (!mounted || current != request) return;
      final next = _maps(
        data['accounts'],
      ).map(SubscriptionAccount.new).toList();
      setState(() {
        accounts = next;
        unmeasured = (data['unmeasuredVendors'] as List).cast<String>();
        maxGapMinutes = (data['maxGapMinutes'] as num).toInt();
        from = _time(data['from']);
        through = _time(data['generatedAt']);
        loading = failed = false;
      });
    } catch (_) {
      if (!mounted || current != request) return;
      setState(() {
        loading = false;
        failed = true;
      });
    }
  }

  void _toggle(Set<String> set, String key) =>
      setState(() => set.contains(key) ? set.remove(key) : set.add(key));

  @override
  Widget build(BuildContext context) {
    super.build(context);
    final loaded = accounts;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Wrap(
          alignment: WrapAlignment.spaceBetween,
          crossAxisAlignment: WrapCrossAlignment.center,
          spacing: 20,
          runSpacing: 12,
          children: [
            const Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'Abonnementsgebruik',
                  style: TextStyle(fontSize: 18, fontWeight: FontWeight.w600),
                ),
                SizedBox(height: 4),
                Text(
                  'Werkelijke percentages, gemeld door de provider',
                  style: TextStyle(fontSize: 12, color: _muted),
                ),
              ],
            ),
            Wrap(
              spacing: 4,
              runSpacing: 4,
              children: [
                for (final range in _ranges.entries)
                  ChoiceChip(
                    key: Key('subscription-range-${range.key}'),
                    label: Text(range.value),
                    selected: hours == range.key,
                    showCheckmark: false,
                    labelStyle: const TextStyle(fontSize: 12, color: _ink),
                    backgroundColor: Colors.white,
                    selectedColor: const Color(0xffd8e8de),
                    side: const BorderSide(color: _line),
                    onSelected: (_) {
                      if (hours == range.key) return;
                      hours = range.key;
                      reload();
                    },
                  ),
              ],
            ),
          ],
        ),
        const SizedBox(height: 12),
        if (loading) const LinearProgressIndicator(minHeight: 2),
        if (failed)
          _card(
            Wrap(
              spacing: 16,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                Text(
                  loaded == null
                      ? 'Het abonnementsgebruik kon niet worden geladen.'
                      : 'Verversen is niet gelukt. Je ziet de vorige metingen.',
                ),
                TextButton(
                  onPressed: reload,
                  child: const Text('Opnieuw laden'),
                ),
              ],
            ),
          ),
        if (loaded != null) ...[
          if (loaded.isEmpty)
            _card(
              const Text(
                'Nog geen metingen ontvangen. Percentages verschijnen zodra een worker ze van een provider ontvangt.',
              ),
            ),
          for (final account in loaded) ...[
            _card(_account(account, loaded)),
            const SizedBox(height: 12),
          ],
          if (unmeasured.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: _hint(
                '${unmeasured.map(providerName).join(', ')}: onbekend. Er is nog geen abonnementspercentage gemeten of de provider stelt dit niet beschikbaar.',
              ),
            ),
          _hint(
            'De percentages gelden voor het hele account, dus ook voor je eigen sessies buiten Agent Runtime. Ze staan los van de geschatte verbruikswaarde en de werkelijke API-kosten hieronder.',
          ),
        ],
      ],
    );
  }

  Widget _account(SubscriptionAccount account, List<SubscriptionAccount> all) {
    final ambiguous = all.where((a) => a.vendor == account.vendor).length > 1;
    final simulation = account.simulation;
    final active = simulation != null && simulated.contains(account.id);
    final factor =
        factors[account.id] ?? (simulation?['factor'] as num?)?.toDouble();
    final colors = {
      for (final limit in account.limits) limit.key: _lineColor(account, limit),
    };
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Wrap(
          alignment: WrapAlignment.spaceBetween,
          crossAxisAlignment: WrapCrossAlignment.center,
          spacing: 16,
          runSpacing: 4,
          children: [
            Text(
              '${account.plan}${ambiguous ? ' · ${account.account}' : ''}',
              style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600),
            ),
            Text(
              'Laatste meting ${usageMoment(account.observedAt)}${account.planSource == 'CONFIGURED' ? ' · abonnement ingesteld, niet gemeten' : ''}',
              style: const TextStyle(fontSize: 12, color: _muted),
            ),
          ],
        ),
        const SizedBox(height: 14),
        for (final limit in account.limits) _meter(limit),
        if (!account.has('FIVE_HOUR'))
          _hint('De provider meldt voor dit abonnement geen vijfuurslimiet.'),
        const SizedBox(height: 10),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: [
            for (final limit in account.limits)
              FilterChip(
                key: Key('subscription-line-${account.vendor}-${limit.key}'),
                avatar: Container(
                  width: 12,
                  height: 3,
                  color: colors[limit.key],
                ),
                label: Text(limit.label),
                labelStyle: const TextStyle(fontSize: 12, color: _ink),
                showCheckmark: false,
                selected: !hidden.contains('${account.id}/${limit.key}'),
                backgroundColor: Colors.white,
                selectedColor: _soft,
                side: const BorderSide(color: _line),
                tooltip: 'Lijn tonen of verbergen',
                onSelected: (_) =>
                    _toggle(hidden, '${account.id}/${limit.key}'),
              ),
            if (simulation != null)
              FilterChip(
                key: Key('subscription-simulation-${account.vendor}'),
                label: Text('Simuleer ${simulation['targetPlan']}'),
                labelStyle: const TextStyle(fontSize: 12, color: _ink),
                selected: active,
                backgroundColor: Colors.white,
                selectedColor: const Color(0xffd8e8de),
                side: const BorderSide(color: _line),
                onSelected: (_) => _toggle(simulated, account.id),
              ),
          ],
        ),
        const SizedBox(height: 8),
        SubscriptionChart(
          key: Key('subscription-chart-${account.id}'),
          limits: account.limits
              .where((l) => !hidden.contains('${account.id}/${l.key}'))
              .toList(),
          colors: colors,
          from: from!,
          through: through!,
          maxGap: Duration(minutes: maxGapMinutes),
          threshold: active ? 100 / factor! : null,
          thresholdLabel: active
              ? '100% van ${simulation['targetPlan']} (schatting)'
              : null,
        ),
        if (active) _simulation(account, simulation, factor!),
      ],
    );
  }

  Color _lineColor(SubscriptionAccount account, SubscriptionLimit limit) {
    if (limit.type == 'FIVE_HOUR') return const Color(0xff2a78d6);
    if (limit.type == 'WEEK') return const Color(0xff9b3f86);
    // Extra limits share two further colors; their chips and tooltip name them.
    final extra = account.limits
        .where((l) => l.type != 'FIVE_HOUR' && l.type != 'WEEK')
        .toList()
        .indexOf(limit);
    return extra == 0 ? const Color(0xff5f7a00) : const Color(0xff616161);
  }

  Widget _meter(SubscriptionLimit limit) {
    final percent = limit.percent;
    final reset = limit.resetsAt;
    final color = percent == null ? _muted : subscriptionColor(percent);
    final values = [
      ('Verbruikt', percent == null ? 'Onbekend' : usagePercent(percent)),
      (
        'Resterend',
        percent == null ? 'Onbekend' : usagePercent(math.max(0, 100 - percent)),
      ),
      (
        'Reset over',
        reset == null
            ? 'Onbekend'
            : usageDuration(
                reset.isAfter(now) ? reset.difference(now) : Duration.zero,
              ),
      ),
    ];
    return Padding(
      padding: const EdgeInsets.only(bottom: 14),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          LayoutBuilder(
            builder: (context, constraints) {
              final label = Text(
                limit.label,
                style: const TextStyle(fontWeight: FontWeight.w600),
              );
              final cells = [
                for (final value in values)
                  Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        value.$1,
                        style: const TextStyle(fontSize: 11, color: _muted),
                      ),
                      Text(
                        value.$2,
                        style: const TextStyle(
                          fontSize: 14,
                          fontWeight: FontWeight.w600,
                        ),
                      ),
                    ],
                  ),
              ];
              final compact =
                  constraints.maxWidth < 520 ||
                  MediaQuery.textScalerOf(context).scale(14) > 20;
              return compact
                  ? Wrap(
                      spacing: 22,
                      runSpacing: 6,
                      children: [label, ...cells],
                    )
                  : Row(
                      children: [
                        Expanded(flex: 3, child: label),
                        for (final cell in cells)
                          Expanded(flex: 2, child: cell),
                      ],
                    );
            },
          ),
          const SizedBox(height: 7),
          Semantics(
            label: percent == null
                ? '${limit.label}: onbekend'
                : '${limit.label}: ${usagePercent(percent)} verbruikt',
            child: ClipRRect(
              borderRadius: BorderRadius.circular(4),
              child: LinearProgressIndicator(
                value: percent == null ? 0 : (percent / 100).clamp(0, 1),
                minHeight: 8,
                color: color,
                backgroundColor: _soft,
              ),
            ),
          ),
          if (percent == null)
            Padding(
              padding: const EdgeInsets.only(top: 5),
              child: Text(
                'Geen actuele stand: er is niet gemeten sinds de laatste reset. Laatste meting ${usageMoment(limit.observedAt)}.',
                style: const TextStyle(fontSize: 12, color: _muted),
              ),
            )
          else if (percent >= 70)
            Padding(
              padding: const EdgeInsets.only(top: 5),
              child: Row(
                children: [
                  Icon(Icons.warning_amber_rounded, size: 15, color: color),
                  const SizedBox(width: 5),
                  Flexible(
                    child: Text(
                      percent >= 100
                          ? 'Limiet bereikt'
                          : percent >= 90
                          ? 'Bijna op'
                          : 'Loopt op',
                      style: const TextStyle(fontSize: 12),
                    ),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  Widget _simulation(
    SubscriptionAccount account,
    Map<String, dynamic> simulation,
    double factor,
  ) {
    final estimate = DowngradeEstimate(account, factor);
    final target = simulation['targetPlan'] as String;
    final (icon, color, title) = switch (estimate.outlook) {
      DowngradeOutlook.insufficientData => (
        Icons.hourglass_empty,
        _muted,
        'Nog te weinig metingen (${estimate.measuredDays} van ${DowngradeEstimate.minimumDays} dagen)',
      ),
      DowngradeOutlook.feasible => (
        Icons.check_circle_outline,
        _good,
        'Downgraden lijkt haalbaar',
      ),
      DowngradeOutlook.tight => (
        Icons.warning_amber_rounded,
        _warning,
        'Downgraden is krap',
      ),
      DowngradeOutlook.unlikely => (
        Icons.block,
        _critical,
        'Downgraden lijkt niet haalbaar',
      ),
    };
    String measured(List<SubscriptionWindow> windows) {
      final peak = DowngradeEstimate.peak(windows);
      return peak == null
          ? 'Niet gemeten'
          : '${usagePercent(peak)} → ${usagePercent(peak * factor)}';
    }

    String exceeded(List<SubscriptionWindow> windows) => windows.isEmpty
        ? 'Niet gemeten'
        : '${estimate.exceeded(windows)} van ${windows.length}';
    final facts = [
      ('Hoogste vijfuursverbruik', measured(estimate.fiveHour)),
      ('Hoogste weekverbruik', measured(estimate.week)),
      (
        'Gebruikte vijfuursvensters boven de grens',
        exceeded(estimate.fiveHour),
      ),
      ('Weekvensters boven de grens', exceeded(estimate.week)),
    ];
    final official = simulation['official'] == true;
    final changed = factor != (simulation['factor'] as num).toDouble();
    return Container(
      margin: const EdgeInsets.only(top: 14),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: _soft,
        borderRadius: BorderRadius.circular(9),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Schatting: ${account.plan} naar $target',
            style: const TextStyle(fontSize: 12, color: _muted),
          ),
          const SizedBox(height: 6),
          Row(
            children: [
              Icon(icon, size: 19, color: color),
              const SizedBox(width: 7),
              Expanded(
                child: Text(
                  title,
                  style: const TextStyle(
                    fontSize: 16,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          Wrap(
            spacing: 30,
            runSpacing: 12,
            children: [
              for (final fact in facts)
                Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      fact.$1,
                      style: const TextStyle(fontSize: 11, color: _muted),
                    ),
                    Text(
                      fact.$2,
                      style: const TextStyle(fontWeight: FontWeight.w600),
                    ),
                  ],
                ),
            ],
          ),
          const SizedBox(height: 12),
          Wrap(
            crossAxisAlignment: WrapCrossAlignment.center,
            spacing: 6,
            children: [
              const Text('Conversiefactor', style: TextStyle(fontSize: 12)),
              IconButton(
                tooltip: 'Factor verlagen',
                visualDensity: VisualDensity.compact,
                onPressed: factor <= 1
                    ? null
                    : () => setState(
                        () => factors[account.id] = math.max(1, factor - .5),
                      ),
                icon: const Icon(Icons.remove, size: 16),
              ),
              Text(
                '${usagePercent(factor).replaceAll('%', '')}×',
                style: const TextStyle(fontWeight: FontWeight.w600),
              ),
              IconButton(
                tooltip: 'Factor verhogen',
                visualDensity: VisualDensity.compact,
                onPressed: factor >= 50
                    ? null
                    : () => setState(() => factors[account.id] = factor + .5),
                icon: const Icon(Icons.add, size: 16),
              ),
              Text(
                changed
                    ? 'Zelf aangepast, geldt tot je de pagina verlaat'
                    : official
                    ? 'Officiële verhouding van de provider'
                    : 'Aanname, niet door de provider gepubliceerd',
                style: const TextStyle(fontSize: 12, color: _muted),
              ),
            ],
          ),
          SelectionArea(
            child: Text(
              'Huidig → geschat: ${[5, 10, 15, 20, 30].map((p) => '$p% → ${usagePercent(p * factor)}').join(' · ')}',
              style: const TextStyle(fontSize: 12, color: _muted, height: 1.5),
            ),
          ),
          const SizedBox(height: 6),
          Text(
            '${simulation['note'] == null ? '' : '${simulation['note']} '}Gebaseerd op metingen van de laatste 90 dagen op dit abonnement. Pieken waarop niet gemeten is ontbreken, dus het werkelijke verbruik kan hoger liggen.',
            style: const TextStyle(fontSize: 12, color: _muted, height: 1.5),
          ),
        ],
      ),
    );
  }

  Widget _card(Widget child) => Container(
    padding: const EdgeInsets.all(20),
    decoration: BoxDecoration(
      color: Colors.white,
      border: Border.all(color: _line),
      borderRadius: BorderRadius.circular(12),
    ),
    child: child,
  );

  Widget _hint(String text) => Row(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      const Icon(Icons.info_outline, size: 16, color: _muted),
      const SizedBox(width: 8),
      Expanded(
        child: Text(
          text,
          style: const TextStyle(fontSize: 12, color: _muted, height: 1.5),
        ),
      ),
    ],
  );
}

/// Splits measurements where a limit was reset or where measurements are missing.
List<List<SubscriptionPoint>> subscriptionSegments(
  List<SubscriptionPoint> points,
  Duration maxGap,
) {
  final result = <List<SubscriptionPoint>>[];
  for (final point in points) {
    final previous = result.lastOrNull?.last;
    if (previous == null ||
        previous.window != point.window ||
        point.at.difference(previous.at) > maxGap) {
      result.add([]);
    }
    result.last.add(point);
  }
  return result;
}

class SubscriptionChart extends StatefulWidget {
  const SubscriptionChart({
    super.key,
    required this.limits,
    required this.colors,
    required this.from,
    required this.through,
    required this.maxGap,
    this.threshold,
    this.thresholdLabel,
  });
  final List<SubscriptionLimit> limits;
  final Map<String, Color> colors;
  final DateTime from, through;
  final Duration maxGap;
  final double? threshold;
  final String? thresholdLabel;
  @override
  State<SubscriptionChart> createState() => _SubscriptionChartState();
}

class _SubscriptionChartState extends State<SubscriptionChart> {
  static const height = 230.0, left = 44.0, right = 12.0;
  DateTime? selected;

  @override
  void didUpdateWidget(covariant SubscriptionChart oldWidget) {
    super.didUpdateWidget(oldWidget);
    selected = null;
  }

  List<DateTime> get moments =>
      widget.limits.expand((l) => l.series).map((p) => p.at).toSet().toList()
        ..sort();

  /// The measurement of [limit] belonging to the selected moment, if any.
  SubscriptionPoint? _at(SubscriptionLimit limit) {
    SubscriptionPoint? best;
    for (final point in limit.series) {
      final distance = point.at.difference(selected!).abs();
      if (distance <= widget.maxGap ~/ 2 &&
          (best == null || distance < best.at.difference(selected!).abs())) {
        best = point;
      }
    }
    return best;
  }

  void _step(int direction) {
    final all = moments;
    if (all.isEmpty) return;
    final index = selected == null ? -1 : all.indexOf(selected!);
    setState(
      () => selected = index < 0
          ? (direction < 0 ? all.last : all.first)
          : all[(index + direction).clamp(0, all.length - 1)],
    );
  }

  @override
  Widget build(BuildContext context) {
    final all = moments;
    final span = math.max(
      1,
      widget.through.difference(widget.from).inMilliseconds,
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        SizedBox(
          height: height,
          child: LayoutBuilder(
            builder: (context, constraints) {
              final plot = math.max(1.0, constraints.maxWidth - left - right);
              double x(DateTime at) =>
                  left +
                  at.difference(widget.from).inMilliseconds / span * plot;
              void point(double position) {
                if (all.isEmpty) return;
                final nearest = all.reduce(
                  (a, b) => (x(a) - position).abs() <= (x(b) - position).abs()
                      ? a
                      : b,
                );
                // Far from any measurement there is nothing to show.
                final next = (x(nearest) - position).abs() > 24
                    ? null
                    : nearest;
                if (next != selected) setState(() => selected = next);
              }

              return Semantics(
                label:
                    'Percentage van de limiet door de tijd. Gebruik Vorige meting en Volgende meting voor exacte waarden.',
                child: MouseRegion(
                  onHover: (e) => point(e.localPosition.dx),
                  onExit: (_) => setState(() => selected = null),
                  child: GestureDetector(
                    onTapDown: (e) => point(e.localPosition.dx),
                    child: Stack(
                      children: [
                        Positioned.fill(
                          child: CustomPaint(
                            painter: _SubscriptionPainter(
                              widget,
                              selected,
                              MediaQuery.devicePixelRatioOf(context),
                            ),
                          ),
                        ),
                        if (all.isEmpty)
                          Center(
                            child: Text(
                              widget.limits.isEmpty
                                  ? 'Alle lijnen zijn verborgen'
                                  : 'Geen metingen in deze periode',
                              style: const TextStyle(
                                fontSize: 12,
                                color: _muted,
                              ),
                            ),
                          ),
                        if (selected != null)
                          Positioned(
                            top: 4,
                            left: x(selected!) < constraints.maxWidth / 2
                                ? x(selected!) + 10
                                : null,
                            right: x(selected!) < constraints.maxWidth / 2
                                ? null
                                : constraints.maxWidth - x(selected!) + 10,
                            child: IgnorePointer(child: _tooltip()),
                          ),
                      ],
                    ),
                  ),
                ),
              );
            },
          ),
        ),
        Wrap(
          crossAxisAlignment: WrapCrossAlignment.center,
          spacing: 6,
          children: [
            IconButton(
              tooltip: 'Vorige meting',
              visualDensity: VisualDensity.compact,
              onPressed: all.isEmpty ? null : () => _step(-1),
              icon: const Icon(Icons.chevron_left, size: 18),
            ),
            IconButton(
              tooltip: 'Volgende meting',
              visualDensity: VisualDensity.compact,
              onPressed: all.isEmpty ? null : () => _step(1),
              icon: const Icon(Icons.chevron_right, size: 18),
            ),
            const Text(
              'Onderbroken lijn: niet gemeten · verticale stippellijn: reset',
              style: TextStyle(fontSize: 12, color: _muted),
            ),
          ],
        ),
      ],
    );
  }

  Widget _tooltip() => Container(
    key: const Key('subscription-tooltip'),
    constraints: const BoxConstraints(maxWidth: 230),
    padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 9),
    decoration: BoxDecoration(
      color: Colors.white,
      border: Border.all(color: _line),
      borderRadius: BorderRadius.circular(8),
      boxShadow: const [BoxShadow(color: Color(0x22000000), blurRadius: 8)],
    ),
    child: Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (final (limit, value)
            in widget.limits.map((l) => (l, _at(l))).where((e) => e.$2 != null))
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 2),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  width: 10,
                  height: 3,
                  color: widget.colors[limit.key],
                ),
                const SizedBox(width: 7),
                Flexible(
                  child: Text(
                    '${limit.label} ${usagePercent(value!.percent)} · ${usageMoment(value.at)}',
                    style: const TextStyle(fontSize: 12),
                  ),
                ),
              ],
            ),
          ),
      ],
    ),
  );
}

class _SubscriptionPainter extends CustomPainter {
  _SubscriptionPainter(this.chart, this.selected, this.pixelRatio);
  final SubscriptionChart chart;
  final DateTime? selected;
  final double pixelRatio;
  static const top = 12.0, bottom = 196.0;

  void _label(
    Canvas canvas,
    String text,
    Offset at, {
    double align = 0,
    bool background = false,
  }) {
    final painter = TextPainter(
      text: TextSpan(
        text: text,
        style: const TextStyle(fontSize: 11, color: _muted),
      ),
      textDirection: TextDirection.ltr,
    )..layout();
    final origin = Offset(at.dx - painter.width * align, at.dy);
    if (background) {
      canvas.drawRect(
        (origin & painter.size).inflate(2),
        Paint()..color = const Color(0xe6ffffff),
      );
    }
    painter.paint(canvas, origin);
  }

  void _dashed(
    Canvas canvas,
    Offset from,
    Offset to,
    Paint paint,
    double dash,
  ) {
    final length = (to - from).distance;
    final unit = (to - from) / math.max(1, length);
    for (var at = 0.0; at < length; at += dash * 2) {
      canvas.drawLine(
        from + unit * at,
        from + unit * math.min(length, at + dash),
        paint,
      );
    }
  }

  @override
  void paint(Canvas canvas, Size size) {
    const left = _SubscriptionChartState.left;
    final width = math.max(
      1.0,
      size.width - left - _SubscriptionChartState.right,
    );
    final span = math.max(
      1,
      chart.through.difference(chart.from).inMilliseconds,
    );
    double x(DateTime at) =>
        left + at.difference(chart.from).inMilliseconds / span * width;
    double y(double percent) =>
        bottom - percent.clamp(0, 100) / 100 * (bottom - top);

    for (final tick in const [0, 25, 50, 75, 100]) {
      final at = y(tick.toDouble());
      canvas.drawLine(
        Offset(left, at),
        Offset(left + width, at),
        Paint()..color = _line,
      );
      _label(canvas, '$tick%', Offset(left - 8, at - 7), align: 1);
    }
    final ticks = size.width < 450 ? 3 : 6;
    final daily = span > const Duration(hours: 48).inMilliseconds;
    for (var tick = 0; tick < ticks; tick++) {
      final at = chart.from.add(
        Duration(milliseconds: (span * tick / (ticks - 1)).round()),
      );
      final text = usageMoment(at);
      _label(
        canvas,
        daily && span > const Duration(days: 10).inMilliseconds
            ? text.substring(0, text.length - 6)
            : text,
        Offset(x(at), bottom + 10),
        align: tick / (ticks - 1),
      );
    }

    if (selected != null) {
      canvas.drawLine(
        Offset(x(selected!), top),
        Offset(x(selected!), bottom),
        Paint()..color = const Color(0xffaebdb5),
      );
    }
    for (final limit in chart.limits) {
      final color = chart.colors[limit.key]!;
      final line = Paint()
        ..color = color
        ..strokeWidth = 2
        ..strokeCap = StrokeCap.round
        ..strokeJoin = StrokeJoin.round
        ..style = PaintingStyle.stroke;
      final segments = subscriptionSegments(limit.series, chart.maxGap);
      for (var index = 0; index < segments.length; index++) {
        final segment = segments[index];
        // The reset lies between both readings; the marker stands at the first new one.
        if (index > 0 &&
            segments[index - 1].last.window != segment.first.window) {
          final at = x(segment.first.at);
          _dashed(
            canvas,
            Offset(at, y(segments[index - 1].last.percent)),
            Offset(at, bottom),
            Paint()
              ..color = color.withValues(alpha: .55)
              ..strokeWidth = 1,
            2,
          );
        }
        if (segment.length == 1) {
          canvas.drawCircle(
            Offset(x(segment.single.at), y(segment.single.percent)),
            2.5,
            Paint()..color = color,
          );
          continue;
        }
        final path = Path()
          ..moveTo(x(segment.first.at), y(segment.first.percent));
        for (final point in segment.skip(1)) {
          path.lineTo(x(point.at), y(point.percent));
        }
        canvas.drawPath(path, line);
      }
      if (selected != null) {
        for (final point in limit.series.where((p) => p.at == selected)) {
          final center = Offset(x(point.at), y(point.percent));
          canvas.drawCircle(center, 6, Paint()..color = Colors.white);
          canvas.drawCircle(center, 4, Paint()..color = color);
        }
      }
    }
    final threshold = chart.threshold;
    if (threshold != null && threshold <= 100) {
      final at = y(threshold);
      _dashed(
        canvas,
        Offset(left, at),
        Offset(left + width, at),
        Paint()
          ..color = _ink
          ..strokeWidth = 1.5,
        5,
      );
      _label(
        canvas,
        '${usagePercent(threshold)} = ${chart.thresholdLabel}',
        Offset(left + width, math.max(0, at - 18)),
        align: 1,
        background: true,
      );
    }
  }

  @override
  bool shouldRepaint(covariant _SubscriptionPainter oldDelegate) => true;
}

/// Which project uses which provider and model, in attempts.
class ProviderUsageTable extends StatelessWidget {
  const ProviderUsageTable({super.key, required this.rows});
  final List<Map<String, dynamic>> rows;

  @override
  Widget build(BuildContext context) {
    final total = rows.fold(
      0,
      (sum, r) => sum + (r['attemptCount'] as num).toInt(),
    );
    final byKind = <String, int>{};
    for (final row in rows) {
      byKind.update(
        row['kind'] as String,
        (v) => v + (row['attemptCount'] as num).toInt(),
        ifAbsent: () => (row['attemptCount'] as num).toInt(),
      );
    }
    String kind(String value) => switch (value) {
      'SUBSCRIPTION' => 'Abonnement',
      'LOCAL' => 'Lokaal',
      _ => value,
    };
    String share(num count) {
      final value = 100 * count / total;
      return value < 1 ? '<1%' : '${value.round()}%';
    }

    return Container(
      decoration: BoxDecoration(
        color: Colors.white,
        border: Border.all(color: _line),
        borderRadius: BorderRadius.circular(12),
      ),
      padding: const EdgeInsets.all(20),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const Text(
            'Gebruik per provider en model',
            style: TextStyle(fontSize: 16, fontWeight: FontWeight.w600),
          ),
          const SizedBox(height: 4),
          Text(
            total == 0
                ? 'Geen runs in deze periode'
                : 'Aandeel in $total runs · ${byKind.entries.map((e) => '${kind(e.key)} ${share(e.value)}').join(' · ')}',
            style: const TextStyle(fontSize: 12, color: _muted),
          ),
          if (total > 0) ...[
            const SizedBox(height: 10),
            LayoutBuilder(
              builder: (context, constraints) => SingleChildScrollView(
                scrollDirection: Axis.horizontal,
                child: ConstrainedBox(
                  constraints: BoxConstraints(minWidth: constraints.maxWidth),
                  child: DataTable(
                    columnSpacing: 24,
                    horizontalMargin: 0,
                    headingRowHeight: 38,
                    dataRowMinHeight: 38,
                    dataRowMaxHeight: double.infinity,
                    headingTextStyle: const TextStyle(
                      fontSize: 12,
                      color: _muted,
                    ),
                    dataTextStyle: const TextStyle(fontSize: 13, color: _ink),
                    columns: const [
                      DataColumn(label: Text('Project')),
                      DataColumn(label: Text('Provider')),
                      DataColumn(label: Text('Model')),
                      DataColumn(label: Text('Soort')),
                      DataColumn(label: Text('Runs'), numeric: true),
                      DataColumn(label: Text('Aandeel'), numeric: true),
                    ],
                    rows: [
                      for (final row in rows)
                        DataRow(
                          cells: [
                            DataCell(Text(row['project'] as String)),
                            DataCell(
                              Text(providerName(row['vendorId'] as String)),
                            ),
                            DataCell(Text(row['model'] as String)),
                            DataCell(Text(kind(row['kind'] as String))),
                            DataCell(Text('${row['attemptCount']}')),
                            DataCell(Text(share(row['attemptCount'] as num))),
                          ],
                        ),
                    ],
                  ),
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}
