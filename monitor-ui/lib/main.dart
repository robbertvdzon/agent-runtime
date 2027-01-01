import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/material.dart';
import 'package:google_sign_in/google_sign_in.dart';
import 'package:http/http.dart' as http;

import 'browser_platform.dart';
import 'usage_dashboard.dart';
import 'transcript_model.dart';
import 'transcript_view.dart';
import 'google_signin_button_stub.dart'
    if (dart.library.html) 'google_signin_button_web.dart'
    as gis_button;

void main() => runApp(const RuntimeMonitor());

const frontendBuildId = String.fromEnvironment(
  'AGENT_RUNTIME_FRONTEND_BUILD_ID',
  defaultValue: 'development',
);

Uri freshGetUri(String path, {int? nonce}) {
  final uri = Uri.parse(path);
  return uri.replace(
    queryParameters: {
      ...uri.queryParameters,
      '_fresh': '${nonce ?? DateTime.now().microsecondsSinceEpoch}',
    },
  );
}

class RuntimeMonitor extends StatelessWidget {
  const RuntimeMonitor({super.key});
  @override
  Widget build(BuildContext context) {
    final colors =
        ColorScheme.fromSeed(
          seedColor: const Color(0xff007b62),
          brightness: Brightness.light,
        ).copyWith(
          primary: const Color(0xff006b55),
          onPrimary: Colors.white,
          surface: Colors.white,
          onSurface: const Color(0xff10211c),
          outline: const Color(0xff60736c),
        );
    return MaterialApp(
      title: 'Agent Runtime',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorScheme: colors,
        scaffoldBackgroundColor: const Color(0xfff7faf8),
        cardTheme: const CardThemeData(
          margin: EdgeInsets.zero,
          elevation: 0,
          color: Colors.white,
          shape: RoundedRectangleBorder(
            side: BorderSide(color: Color(0xffc7d4cf)),
            borderRadius: BorderRadius.all(Radius.circular(14)),
          ),
        ),
        navigationBarTheme: const NavigationBarThemeData(
          backgroundColor: Color(0xffeef8f4),
          indicatorColor: Color(0xffbde8db),
          labelTextStyle: WidgetStatePropertyAll(
            TextStyle(color: Color(0xff10211c), fontWeight: FontWeight.w600),
          ),
          iconTheme: WidgetStatePropertyAll(
            IconThemeData(color: Color(0xff17483d)),
          ),
        ),
        useMaterial3: true,
      ),
      home: const MonitorShell(),
    );
  }
}

enum ViewKind { active, queue, completed, workers, usage }

class ApiClient {
  String token = BrowserPlatform.readToken();
  Map<String, String> get headers => {'Authorization': 'Bearer $token'};

  Future<Map<String, dynamic>> get(String path) async {
    final response = await http
        .get(freshGetUri(path), headers: headers)
        .timeout(const Duration(seconds: 20));
    if (response.statusCode == 401) {
      throw const ApiError('Sessie verlopen', unauthorized: true);
    }
    if (response.statusCode < 200 || response.statusCode >= 300) {
      throw ApiError('Backend antwoordde met HTTP ${response.statusCode}');
    }
    return jsonDecode(response.body) as Map<String, dynamic>;
  }

  void saveToken(String value) {
    token = value.trim();
    BrowserPlatform.writeToken(token);
  }

  void clearToken() => saveToken('');

  Future<AuthConfig> authConfig() async {
    final response = await http
        .get(freshGetUri('/v1/auth/config'))
        .timeout(const Duration(seconds: 20));
    if (response.statusCode < 200 || response.statusCode >= 300) {
      throw ApiError('Google-login kon niet worden geladen');
    }
    final body = jsonDecode(response.body) as Map<String, dynamic>;
    return AuthConfig(
      googleClientId: body['googleClientId']?.toString() ?? '',
      googleEnabled: body['googleEnabled'] == true,
    );
  }

  Future<void> loginWithGoogle(String idToken) async {
    final response = await http
        .post(
          Uri.parse('/v1/auth/google'),
          headers: const {'Content-Type': 'application/json'},
          body: jsonEncode({'idToken': idToken}),
        )
        .timeout(const Duration(seconds: 20));
    if (response.statusCode < 200 || response.statusCode >= 300) {
      var message = 'Google-login is geweigerd';
      try {
        final body = jsonDecode(response.body) as Map<String, dynamic>;
        message = body['message']?.toString() ?? message;
      } catch (_) {}
      throw ApiError(message);
    }
    final body = jsonDecode(response.body) as Map<String, dynamic>;
    final sessionToken = body['token']?.toString() ?? '';
    if (sessionToken.isEmpty) {
      throw const ApiError('De server gaf geen sessietoken terug');
    }
    saveToken(sessionToken);
  }

  Future<void> download(String path, String filename, String mimeType) async {
    final bytes = await getBytes(path);
    BrowserPlatform.download(filename, mimeType, base64Encode(bytes));
  }

  Future<Uint8List> getBytes(String path) async {
    final response = await http
        .get(Uri.parse(path), headers: headers)
        .timeout(const Duration(seconds: 30));
    if (response.statusCode == 401) {
      throw const ApiError('Sessie verlopen', unauthorized: true);
    }
    if (response.statusCode < 200 || response.statusCode >= 300) {
      throw ApiError('Download antwoordde met HTTP ${response.statusCode}');
    }
    return response.bodyBytes;
  }
}

class AuthConfig {
  final String googleClientId;
  final bool googleEnabled;
  const AuthConfig({required this.googleClientId, required this.googleEnabled});
}

class ApiError implements Exception {
  final String message;
  final bool unauthorized;
  const ApiError(this.message, {this.unauthorized = false});
}

class LoginDialog extends StatefulWidget {
  final ApiClient api;
  final bool allowCancel;
  const LoginDialog({super.key, required this.api, required this.allowCancel});

  @override
  State<LoginDialog> createState() => _LoginDialogState();
}

class _LoginDialogState extends State<LoginDialog> {
  final tokenController = TextEditingController();
  GoogleSignIn? googleSignIn;
  StreamSubscription<GoogleSignInAccount?>? authSubscription;
  bool loading = true;
  bool showTokenLogin = false;
  String? error;

  @override
  void initState() {
    super.initState();
    _initialize();
  }

  @override
  void dispose() {
    authSubscription?.cancel();
    tokenController.dispose();
    super.dispose();
  }

  Future<void> _initialize() async {
    try {
      final config = await widget.api.authConfig();
      if (!config.googleEnabled || config.googleClientId.isEmpty) {
        throw const ApiError('Google-login is niet geconfigureerd');
      }
      final signIn = GoogleSignIn(
        clientId: config.googleClientId,
        scopes: const ['email'],
      );
      if (kIsWeb) {
        authSubscription = signIn.onCurrentUserChanged.listen(_loginAccount);
      }
      if (!mounted) return;
      setState(() {
        googleSignIn = signIn;
        loading = false;
      });
    } on ApiError catch (e) {
      if (!mounted) return;
      setState(() {
        error = e.message;
        loading = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() {
        error = 'Google-login kon niet worden geladen';
        loading = false;
      });
    }
  }

  Future<void> _startGoogleLogin() async {
    final signIn = googleSignIn;
    if (signIn == null || loading) return;
    setState(() {
      loading = true;
      error = null;
    });
    try {
      final account = await signIn.signIn();
      if (account != null) await _loginAccount(account);
    } catch (_) {
      if (!mounted) return;
      setState(() {
        error = 'Google-login is niet gelukt';
        loading = false;
      });
    }
  }

  Future<void> _loginAccount(GoogleSignInAccount? account) async {
    if (account == null) return;
    if (mounted) {
      setState(() {
        loading = true;
        error = null;
      });
    }
    try {
      final authentication = await account.authentication;
      final idToken = authentication.idToken;
      if (idToken == null) {
        throw const ApiError('Google gaf geen ID-token terug');
      }
      await widget.api.loginWithGoogle(idToken);
      if (mounted) Navigator.pop(context, true);
    } on ApiError catch (e) {
      await googleSignIn?.signOut().catchError((_) => null);
      if (!mounted) return;
      setState(() {
        error = e.message;
        loading = false;
      });
    } catch (_) {
      await googleSignIn?.signOut().catchError((_) => null);
      if (!mounted) return;
      setState(() {
        error = 'Google-login is niet gelukt';
        loading = false;
      });
    }
  }

  void _loginWithToken() {
    if (tokenController.text.trim().isEmpty) {
      setState(() => error = 'Vul een beheertoken in');
      return;
    }
    widget.api.saveToken(tokenController.text);
    Navigator.pop(context, true);
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: const Text('Inloggen bij Agent Runtime'),
    content: ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: 420),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const Text(
            'Gebruik je Google-account om de uitvoeringsmonitor te openen.',
          ),
          const SizedBox(height: 24),
          if (loading)
            const Center(child: CircularProgressIndicator())
          else if (googleSignIn != null && kIsWeb)
            Center(
              child: SizedBox(
                height: 40,
                child: gis_button.renderGoogleButton(),
              ),
            )
          else if (googleSignIn != null)
            FilledButton.icon(
              onPressed: _startGoogleLogin,
              icon: const Icon(Icons.login),
              label: const Text('Inloggen met Google'),
            ),
          if (error != null)
            Padding(
              padding: const EdgeInsets.only(top: 12),
              child: Text(error!, style: const TextStyle(color: Colors.red)),
            ),
          const SizedBox(height: 16),
          TextButton(
            onPressed: () => setState(() => showTokenLogin = !showTokenLogin),
            child: Text(
              showTokenLogin
                  ? 'Beheertoken verbergen'
                  : 'Inloggen met een beheertoken',
            ),
          ),
          if (showTokenLogin) ...[
            const SizedBox(height: 8),
            TextField(
              controller: tokenController,
              obscureText: true,
              autofocus: true,
              onSubmitted: (_) => _loginWithToken(),
              decoration: const InputDecoration(
                labelText: 'Beheertoken',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 12),
            OutlinedButton(
              onPressed: _loginWithToken,
              child: const Text('Inloggen met beheertoken'),
            ),
          ],
        ],
      ),
    ),
    actions: [
      if (widget.allowCancel)
        TextButton(
          onPressed: () => Navigator.pop(context, false),
          child: const Text('Annuleren'),
        ),
    ],
  );
}

class MonitorShell extends StatefulWidget {
  const MonitorShell({super.key});
  @override
  State<MonitorShell> createState() => _MonitorShellState();
}

class _MonitorShellState extends State<MonitorShell> {
  final api = ApiClient();
  final usageKey = GlobalKey<UsageDashboardState>();
  final usageSelection = UsageSelection();
  int refreshRequest = 0;
  late final TextEditingController searchController;
  ViewKind selected = ViewKind.active;
  Map<String, dynamic>? snapshot;
  String environment = '…';
  String? error;
  DateTime? snapshotAt;
  Timer? timer;
  Timer? frontendVersionTimer;
  bool frontendReloadPending = false;
  String search =
      Uri.base.queryParameters['title'] ??
      Uri.base.queryParameters['search'] ??
      '';
  String consumerFilter = Uri.base.queryParameters['consumer'] ?? '';
  DateTime? completedFrom = DateTime.tryParse(
    Uri.base.queryParameters['from'] ?? '',
  )?.toLocal();
  DateTime? completedUntil = DateTime.tryParse(
    Uri.base.queryParameters['until'] ?? '',
  )?.toLocal();
  String? cursor = Uri.base.queryParameters['cursor'];
  String? previousCursor;
  String? nextCursor;
  bool loginOpen = false;

  @override
  void initState() {
    super.initState();
    searchController = TextEditingController(text: search);
    timer = Timer.periodic(const Duration(seconds: 5), (_) {
      if (selected == ViewKind.active || selected == ViewKind.queue) {
        refresh(silent: true);
      }
    });
    frontendVersionTimer = Timer.periodic(
      const Duration(seconds: 30),
      (_) => _checkFrontendVersion(),
    );
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _checkFrontendVersion();
      api.token.isEmpty ? login() : refresh();
    });
  }

  @override
  void dispose() {
    timer?.cancel();
    frontendVersionTimer?.cancel();
    searchController.dispose();
    super.dispose();
  }

  Future<void> _checkFrontendVersion() async {
    if (frontendReloadPending || frontendBuildId == 'development') return;
    try {
      final response = await http
          .get(freshGetUri('/version.json'))
          .timeout(const Duration(seconds: 10));
      if (response.statusCode < 200 || response.statusCode >= 300) return;
      final remote = jsonDecode(response.body) as Map<String, dynamic>;
      final remoteBuildId = remote['buildId']?.toString() ?? '';
      if (remoteBuildId.isEmpty || remoteBuildId == frontendBuildId) return;
      frontendReloadPending = true;
      await BrowserPlatform.reloadLatest();
    } catch (_) {
      // A transient version-check failure must not disrupt the monitor.
    }
  }

  Future<void> login() async {
    if (loginOpen || !mounted) return;
    loginOpen = true;
    final hadToken = api.token.isNotEmpty;
    bool? loggedIn;
    try {
      loggedIn = await showDialog<bool>(
        context: context,
        barrierDismissible: hadToken,
        builder: (context) => LoginDialog(api: api, allowCancel: hadToken),
      );
    } finally {
      loginOpen = false;
    }
    if (loggedIn == true) await refresh();
  }

  Future<void> refresh({bool silent = false, bool refreshUsage = true}) async {
    if (api.token.isEmpty) return;
    final request = ++refreshRequest;
    final view = selected;
    try {
      final env = await api.get('/v1/management/environment');
      if (!mounted || request != refreshRequest || view != selected) return;
      if (view == ViewKind.usage) {
        setState(() => environment = env['environment']?.toString() ?? '…');
        if (refreshUsage) await usageKey.currentState?.reload();
        return;
      }
      final path = switch (view) {
        ViewKind.active => '/v2/management/jobs/running',
        ViewKind.queue => '/v2/management/queue',
        ViewKind.completed => _completedPath(),
        ViewKind.workers => '/v2/management/workers',
        ViewKind.usage => throw StateError('Usage loads independently'),
      };
      final data = await api.get(path);
      if (!mounted || request != refreshRequest || view != selected) return;
      setState(() {
        environment = env['environment']?.toString() ?? '…';
        snapshot = data;
        previousCursor = data['previousCursor']?.toString();
        nextCursor = data['nextCursor']?.toString();
        snapshotAt = DateTime.now();
        error = null;
      });
    } on ApiError catch (e) {
      if (!mounted || request != refreshRequest || view != selected) return;
      setState(() => error = e.message);
      if (e.unauthorized) {
        api.clearToken();
        await login();
      }
    } catch (_) {
      if (mounted && request == refreshRequest && view == selected) {
        setState(() => error = 'Verbinding onderbroken');
      }
    }
  }

  void choose(ViewKind value) {
    setState(() {
      selected = value;
      snapshot = null;
      error = null;
      cursor = null;
    });
    refresh(refreshUsage: false);
  }

  @override
  Widget build(BuildContext context) {
    final narrow = MediaQuery.sizeOf(context).width < 760;
    final body = Column(
      children: [
        _Header(
          environment: environment,
          onRefresh: refresh,
          onLogin: login,
          error: error,
          snapshotAt: snapshotAt,
        ),
        Expanded(
          child: Padding(
            padding: EdgeInsets.all(narrow ? 12 : 24),
            child: _content(),
          ),
        ),
      ],
    );
    if (narrow) {
      return Scaffold(
        body: body,
        bottomNavigationBar: NavigationBar(
          selectedIndex: selected.index,
          onDestinationSelected: (i) => choose(ViewKind.values[i]),
          destinations: const [
            NavigationDestination(
              icon: Icon(Icons.play_circle_outline),
              label: 'Actief',
            ),
            NavigationDestination(
              icon: Icon(Icons.schedule),
              label: 'Wachtrij',
            ),
            NavigationDestination(
              icon: Icon(Icons.check_circle_outline),
              label: 'Afgerond',
            ),
            NavigationDestination(icon: Icon(Icons.computer), label: 'Workers'),
            NavigationDestination(
              icon: UsageCostsIcon(),
              selectedIcon: UsageCostsIcon(selected: true),
              label: 'Gebruik',
            ),
          ],
        ),
      );
    }
    return Scaffold(
      body: Row(
        children: [
          NavigationRail(
            minWidth: 154,
            backgroundColor: const Color(0xffeef8f4),
            indicatorColor: const Color(0xffbde8db),
            selectedIconTheme: const IconThemeData(
              color: Color(0xff004f3f),
              size: 30,
            ),
            unselectedIconTheme: const IconThemeData(
              color: Color(0xff245348),
              size: 28,
            ),
            selectedLabelTextStyle: const TextStyle(
              color: Color(0xff003d31),
              fontWeight: FontWeight.w800,
            ),
            unselectedLabelTextStyle: const TextStyle(
              color: Color(0xff173f36),
              fontWeight: FontWeight.w600,
            ),
            selectedIndex: selected.index,
            onDestinationSelected: (i) => choose(ViewKind.values[i]),
            labelType: NavigationRailLabelType.all,
            destinations: const [
              NavigationRailDestination(
                icon: Icon(Icons.play_circle_outline),
                selectedIcon: Icon(Icons.play_circle),
                label: Text('Actieve jobs'),
              ),
              NavigationRailDestination(
                icon: Icon(Icons.schedule),
                label: Text('Wachtrij'),
              ),
              NavigationRailDestination(
                icon: Icon(Icons.check_circle_outline),
                label: Text('Afgeronde jobs'),
              ),
              NavigationRailDestination(
                icon: Icon(Icons.computer),
                label: Text('Workers'),
              ),
              NavigationRailDestination(
                icon: UsageCostsIcon(),
                selectedIcon: UsageCostsIcon(selected: true),
                label: Text('Gebruik & kosten'),
              ),
            ],
          ),
          Expanded(child: body),
        ],
      ),
    );
  }

  Future<Map<String, dynamic>> _loadUsage(String path) async {
    if (api.token.isEmpty) {
      throw const ApiError('Log in om het verbruik te bekijken');
    }
    try {
      return await api.get(path);
    } on ApiError catch (e) {
      if (e.unauthorized) {
        api.clearToken();
        await login();
      }
      rethrow;
    }
  }

  Widget _content() {
    if (selected == ViewKind.usage) {
      return UsageDashboard(
        key: usageKey,
        load: _loadUsage,
        selection: usageSelection,
        showSubscriptions: true,
      );
    }
    if (snapshot == null) {
      return const Center(child: CircularProgressIndicator());
    }
    final items = (snapshot!['items'] as List? ?? const [])
        .cast<Map<String, dynamic>>();
    if (selected == ViewKind.completed) {
      final consumers = (snapshot!['consumers'] as List? ?? const [])
          .map((value) => value.toString())
          .toList();
      return Column(
        children: [
          _CompletedFilters(
            searchController: searchController,
            consumer: consumerFilter,
            consumers: consumers,
            from: completedFrom,
            until: completedUntil,
            onSearch: (value) => _changeCompletedFilters(search: value),
            onConsumer: (value) => _changeCompletedFilters(consumer: value),
            onFrom: () => _pickCompletedDateTime(isFrom: true),
            onUntil: () => _pickCompletedDateTime(isFrom: false),
            onClear: _clearCompletedFilters,
          ),
          const SizedBox(height: 16),
          Expanded(
            child: JobList(
              items: items,
              emptyText: !_hasCompletedFilters
                  ? 'Er zijn nog geen afgeronde jobs'
                  : 'Geen jobs gevonden met deze filters',
              api: api,
            ),
          ),
          Row(
            mainAxisAlignment: MainAxisAlignment.end,
            children: [
              TextButton(
                onPressed: previousCursor == null
                    ? null
                    : () => _page(previousCursor),
                child: const Text('Vorige'),
              ),
              TextButton(
                onPressed: nextCursor == null ? null : () => _page(nextCursor),
                child: const Text('Volgende'),
              ),
            ],
          ),
        ],
      );
    }
    if (selected == ViewKind.workers) return WorkerList(items: items);
    return JobList(
      items: items,
      emptyText: selected == ViewKind.active
          ? 'Er worden nu geen jobs uitgevoerd'
          : 'De wachtrij is leeg',
      api: api,
    );
  }

  void _page(String? value) {
    cursor = value;
    _writeUrl();
    refresh();
  }

  bool get _hasCompletedFilters =>
      search.isNotEmpty ||
      consumerFilter.isNotEmpty ||
      completedFrom != null ||
      completedUntil != null;

  String _completedPath() {
    final parameters = <String, String>{'limit': '30'};
    if (search.isNotEmpty) parameters['title'] = search;
    if (consumerFilter.isNotEmpty) parameters['consumer'] = consumerFilter;
    if (completedFrom != null) {
      parameters['from'] = completedFrom!.toUtc().toIso8601String();
    }
    if (completedUntil != null) {
      parameters['until'] = completedUntil!.toUtc().toIso8601String();
    }
    if (cursor != null) parameters['cursor'] = cursor!;
    return Uri(
      path: '/v2/management/jobs/completed',
      queryParameters: parameters,
    ).toString();
  }

  void _changeCompletedFilters({String? search, String? consumer}) {
    setState(() {
      if (search != null) this.search = search.trim();
      if (consumer != null) consumerFilter = consumer;
      cursor = null;
    });
    _writeUrl();
    refresh();
  }

  Future<void> _pickCompletedDateTime({required bool isFrom}) async {
    final initial = (isFrom ? completedFrom : completedUntil) ?? DateTime.now();
    final date = await showDatePicker(
      context: context,
      initialDate: initial,
      firstDate: DateTime(2020),
      lastDate: DateTime(2100),
    );
    if (date == null || !mounted) return;
    final time = await showTimePicker(
      context: context,
      initialTime: TimeOfDay.fromDateTime(initial),
    );
    if (time == null || !mounted) return;
    final value = DateTime(
      date.year,
      date.month,
      date.day,
      time.hour,
      time.minute,
    );
    setState(() {
      if (isFrom) {
        completedFrom = value;
      } else {
        completedUntil = value;
      }
      cursor = null;
    });
    _writeUrl();
    refresh();
  }

  void _clearCompletedFilters() {
    searchController.clear();
    setState(() {
      search = '';
      consumerFilter = '';
      completedFrom = null;
      completedUntil = null;
      cursor = null;
    });
    _writeUrl();
    refresh();
  }

  void _writeUrl() {
    final parameters = <String, String>{};
    if (search.isNotEmpty) parameters['title'] = search;
    if (consumerFilter.isNotEmpty) parameters['consumer'] = consumerFilter;
    if (completedFrom != null) {
      parameters['from'] = completedFrom!.toUtc().toIso8601String();
    }
    if (completedUntil != null) {
      parameters['until'] = completedUntil!.toUtc().toIso8601String();
    }
    if (cursor != null) parameters['cursor'] = cursor!;
    BrowserPlatform.replaceQuery(Uri(queryParameters: parameters).query);
  }
}

class UsageCostsIcon extends StatelessWidget {
  final bool selected;
  const UsageCostsIcon({super.key, this.selected = false});

  @override
  Widget build(BuildContext context) {
    final color = selected ? const Color(0xff004f3f) : const Color(0xff245348);
    Widget bar(double height) => Container(
      width: 5,
      height: height,
      decoration: BoxDecoration(
        color: color,
        borderRadius: BorderRadius.circular(2),
      ),
    );
    return Semantics(
      label: 'Gebruik en kosten',
      child: SizedBox(
        width: 28,
        height: 28,
        child: Row(
          mainAxisAlignment: MainAxisAlignment.center,
          crossAxisAlignment: CrossAxisAlignment.end,
          children: [
            bar(10),
            const SizedBox(width: 3),
            bar(18),
            const SizedBox(width: 3),
            bar(25),
          ],
        ),
      ),
    );
  }
}

class _Header extends StatelessWidget {
  final String environment;
  final Future<void> Function({bool silent}) onRefresh;
  final Future<void> Function() onLogin;
  final String? error;
  final DateTime? snapshotAt;
  const _Header({
    required this.environment,
    required this.onRefresh,
    required this.onLogin,
    this.error,
    this.snapshotAt,
  });
  @override
  Widget build(BuildContext context) => Material(
    color: Colors.white,
    child: SafeArea(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 12),
        child: Row(
          children: [
            const Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    'Agent Runtime',
                    style: TextStyle(fontSize: 24, fontWeight: FontWeight.w800),
                  ),
                  Text('Uitvoeringsmonitor'),
                ],
              ),
            ),
            if (error != null)
              Tooltip(
                message: snapshotAt == null
                    ? error!
                    : '$error · laatste momentopname ${snapshotAt!.toLocal()}',
                child: const Icon(Icons.cloud_off, color: Colors.orange),
              ),
            const SizedBox(width: 10),
            Chip(label: Text(environment)),
            IconButton(
              tooltip: 'Verversen',
              onPressed: () => onRefresh(),
              icon: const Icon(Icons.refresh),
            ),
            IconButton(
              tooltip: 'Opnieuw inloggen',
              onPressed: onLogin,
              icon: const Icon(Icons.account_circle_outlined),
            ),
          ],
        ),
      ),
    ),
  );
}

class _CompletedFilters extends StatelessWidget {
  final TextEditingController searchController;
  final String consumer;
  final List<String> consumers;
  final DateTime? from;
  final DateTime? until;
  final ValueChanged<String> onSearch;
  final ValueChanged<String> onConsumer;
  final VoidCallback onFrom;
  final VoidCallback onUntil;
  final VoidCallback onClear;

  const _CompletedFilters({
    required this.searchController,
    required this.consumer,
    required this.consumers,
    required this.from,
    required this.until,
    required this.onSearch,
    required this.onConsumer,
    required this.onFrom,
    required this.onUntil,
    required this.onClear,
  });

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, constraints) => Wrap(
      spacing: 12,
      runSpacing: 12,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        SizedBox(
          width: constraints.maxWidth < 480 ? constraints.maxWidth : 480,
          child: SearchBar(
            controller: searchController,
            hintText: 'Filter op titel of job-ID',
            leading: const Icon(Icons.search),
            trailing: [
              IconButton(
                tooltip: 'Zoeken',
                onPressed: () => onSearch(searchController.text),
                icon: const Icon(Icons.arrow_forward),
              ),
            ],
            onSubmitted: onSearch,
          ),
        ),
        SizedBox(
          width: constraints.maxWidth < 250 ? constraints.maxWidth : 250,
          child: DropdownButtonFormField<String>(
            key: ValueKey('consumer-$consumer-${consumers.join(',')}'),
            initialValue: consumer,
            decoration: const InputDecoration(
              labelText: 'Consumer',
              border: OutlineInputBorder(),
            ),
            items: [
              const DropdownMenuItem(value: '', child: Text('Alle consumers')),
              ...consumers.map(
                (value) => DropdownMenuItem(value: value, child: Text(value)),
              ),
            ],
            onChanged: (value) => onConsumer(value ?? ''),
          ),
        ),
        OutlinedButton.icon(
          onPressed: onFrom,
          icon: const Icon(Icons.calendar_today_outlined),
          label: Text(
            from == null ? 'Vanaf' : 'Vanaf ${_formatFilterDateTime(from!)}',
          ),
        ),
        OutlinedButton.icon(
          onPressed: onUntil,
          icon: const Icon(Icons.event_outlined),
          label: Text(
            until == null ? 'Tot' : 'Tot ${_formatFilterDateTime(until!)}',
          ),
        ),
        TextButton.icon(
          onPressed: onClear,
          icon: const Icon(Icons.filter_alt_off_outlined),
          label: const Text('Wis filters'),
        ),
      ],
    ),
  );
}

class JobList extends StatelessWidget {
  final List<Map<String, dynamic>> items;
  final String emptyText;
  final ApiClient api;
  const JobList({
    super.key,
    required this.items,
    required this.emptyText,
    required this.api,
  });
  @override
  Widget build(BuildContext context) {
    if (items.isEmpty) {
      return Center(
        child: Semantics(
          liveRegion: true,
          child: Text(
            emptyText,
            style: Theme.of(context).textTheme.titleMedium,
          ),
        ),
      );
    }
    return ListView.separated(
      itemCount: items.length,
      separatorBuilder: (_, _) => const SizedBox(height: 10),
      itemBuilder: (context, index) {
        final item = items[index];
        return Card(
          clipBehavior: Clip.antiAlias,
          child: InkWell(
            onTap: () => Navigator.push(
              context,
              MaterialPageRoute(
                builder: (_) => JobDetail(api: api, id: item['id'].toString()),
              ),
            ),
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        item['technicalName']?.toString() ??
                            item['id'].toString(),
                        style: const TextStyle(
                          fontSize: 16,
                          fontWeight: FontWeight.w800,
                        ),
                      ),
                      const SizedBox(height: 8),
                      StatusLabel(
                        item['status']?.toString() ??
                            item['phase']?.toString() ??
                            'ONBEKEND',
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Text(
                    [
                          item['application'],
                          item['jobKind'],
                          '${item['provider']} · ${item['model']} · ${_formatExecutionMode(item['executionMode'])}',
                          item['waitingReason'],
                          item['progressMessage'],
                        ]
                        .where(
                          (value) =>
                              value != null && value.toString().isNotEmpty,
                        )
                        .join(' · '),
                  ),
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 16,
                    runSpacing: 8,
                    children: [
                      _JobFact(
                        icon: Icons.schedule,
                        label: 'Aangemaakt',
                        value: _formatInstant(item['createdAt']),
                      ),
                      if (item['completedAt'] != null)
                        _JobFact(
                          icon: Icons.event_available_outlined,
                          label: 'Afgerond',
                          value: _formatInstant(item['completedAt']),
                        ),
                      _JobFact(
                        icon: Icons.timer_outlined,
                        label: 'Looptijd',
                        value: _formatDuration(item['durationMillis']),
                      ),
                      _JobFact(
                        icon: Icons.attach_money,
                        label: 'Kosten',
                        value: _formatJobCosts(item),
                      ),
                    ],
                  ),
                  if (item['repositoryAlias'] != null) ...[
                    const SizedBox(height: 10),
                    Wrap(
                      spacing: 16,
                      runSpacing: 8,
                      children: [
                        _JobFact(
                          icon: Icons.source_outlined,
                          label: 'Repository',
                          value: item['repositoryAlias'].toString(),
                        ),
                        _JobFact(
                          icon: Icons.account_tree_outlined,
                          label: 'Branch',
                          value: item['repositoryBranch']?.toString() ?? '-',
                        ),
                        _JobFact(
                          icon: Icons.publish_outlined,
                          label: 'Publicatie',
                          value:
                              item['repositoryPublicationStatus']?.toString() ??
                              item['repositoryPublicationMode']?.toString() ??
                              '-',
                        ),
                      ],
                    ),
                  ],
                  if (item['verificationStatus'] != null) ...[
                    const SizedBox(height: 10),
                    Wrap(
                      spacing: 16,
                      runSpacing: 8,
                      children: [
                        _JobFact(
                          icon: Icons.fact_check_outlined,
                          label: 'Verificatie',
                          value: item['verificationStatus'].toString(),
                        ),
                        _JobFact(
                          icon: Icons.replay_outlined,
                          label: 'Agentrondes',
                          value:
                              item['verificationAgentRounds']?.toString() ??
                              '-',
                        ),
                      ],
                    ),
                  ],
                  const SizedBox(height: 12),
                  _ListPreview(
                    label: 'Prompt · eerste 240 tekens',
                    value: item['promptPreview']?.toString() ?? '',
                  ),
                  if ((item['outputPreview']?.toString() ?? '').isNotEmpty) ...[
                    const SizedBox(height: 10),
                    _ListPreview(
                      label: 'Output · eerste 240 tekens',
                      value: item['outputPreview'].toString(),
                    ),
                  ],
                  const SizedBox(height: 12),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      FileCountLabel(
                        icon: Icons.attach_file,
                        count: item['inputAttachmentCount'] as int? ?? 0,
                        singular: 'attachment',
                        plural: 'attachments',
                      ),
                      FileCountLabel(
                        icon: Icons.image_outlined,
                        count: item['artifactCount'] as int? ?? 0,
                        singular: 'artifact',
                        plural: 'artifacts',
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}

class _JobFact extends StatelessWidget {
  final IconData icon;
  final String label;
  final String value;
  const _JobFact({
    required this.icon,
    required this.label,
    required this.value,
  });

  @override
  Widget build(BuildContext context) => ConstrainedBox(
    constraints: const BoxConstraints(maxWidth: 320),
    child: Row(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.only(top: 2),
          child: Icon(icon, size: 17, color: const Color(0xff31564c)),
        ),
        const SizedBox(width: 5),
        Flexible(child: Text('$label: $value')),
      ],
    ),
  );
}

class _ListPreview extends StatelessWidget {
  final String label;
  final String value;
  const _ListPreview({required this.label, required this.value});

  @override
  Widget build(BuildContext context) => Container(
    width: double.infinity,
    padding: const EdgeInsets.all(12),
    decoration: BoxDecoration(
      color: const Color(0xfff0f6f3),
      borderRadius: BorderRadius.circular(10),
    ),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          label,
          style: const TextStyle(
            color: Color(0xff31564c),
            fontSize: 12,
            fontWeight: FontWeight.w800,
          ),
        ),
        const SizedBox(height: 4),
        Text(value, maxLines: 3, overflow: TextOverflow.ellipsis),
      ],
    ),
  );
}

class FileCountLabel extends StatelessWidget {
  final IconData icon;
  final int count;
  final String singular;
  final String plural;
  const FileCountLabel({
    super.key,
    required this.icon,
    required this.count,
    required this.singular,
    required this.plural,
  });

  @override
  Widget build(BuildContext context) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
    decoration: BoxDecoration(
      color: count > 0 ? const Color(0xffd7f1e8) : const Color(0xffedf1ef),
      border: Border.all(
        color: count > 0 ? const Color(0xff5c9d89) : const Color(0xffb8c2be),
      ),
      borderRadius: BorderRadius.circular(20),
    ),
    child: Wrap(
      crossAxisAlignment: WrapCrossAlignment.center,
      spacing: 6,
      runSpacing: 2,
      children: [
        Icon(icon, size: 17, color: const Color(0xff17483d)),
        Text(
          '$count ${count == 1 ? singular : plural}',
          style: const TextStyle(fontWeight: FontWeight.w700),
        ),
      ],
    ),
  );
}

class WorkerList extends StatelessWidget {
  final List<Map<String, dynamic>> items;
  const WorkerList({super.key, required this.items});
  @override
  Widget build(BuildContext context) {
    if (items.isEmpty) {
      return const Center(child: Text('Er zijn geen workers geregistreerd'));
    }
    return ListView.separated(
      itemCount: items.length,
      separatorBuilder: (_, _) => const SizedBox(height: 10),
      itemBuilder: (_, i) {
        final wrapper = items[i],
            worker = wrapper['worker'] as Map<String, dynamic>;
        return Card(
          child: ListTile(
            contentPadding: const EdgeInsets.all(16),
            title: Text(
              worker['workerId'].toString(),
              style: const TextStyle(fontWeight: FontWeight.w700),
            ),
            subtitle: Text(
              'Capaciteit ${wrapper['activeJobs']}/${worker['maxConcurrency']}\nProviders: ${(worker['providers'] as List? ?? []).join(', ')}\nCapabilities: ${(worker['capabilities'] as List? ?? []).join(', ')}\nRepositoryaliases: ${(worker['availableRepositoryAliases'] as List? ?? []).isEmpty ? 'geen' : (worker['availableRepositoryAliases'] as List).join(', ')}\nActuele job: ${wrapper['currentTechnicalName'] ?? 'geen'}',
            ),
            trailing: StatusLabel(worker['status'].toString()),
          ),
        );
      },
    );
  }
}

class StatusLabel extends StatelessWidget {
  final String value;
  const StatusLabel(this.value, {super.key});
  @override
  Widget build(BuildContext context) => Semantics(
    label: 'Status $value',
    child: Chip(label: Text(value.replaceAll('_', ' '))),
  );
}

class JobDetail extends StatefulWidget {
  final ApiClient api;
  final String id;
  const JobDetail({super.key, required this.api, required this.id});
  @override
  State<JobDetail> createState() => _JobDetailState();
}

class _JobDetailState extends State<JobDetail> {
  Map<String, dynamic>? detail;
  final transcript = <Map<String, dynamic>>[];
  final _partIds = <String>{};
  final _scrollController = ScrollController();
  TranscriptDocument _conversation = normalizeTranscript(const []);
  int? transcriptCursor;
  String transcriptStatus = 'Laden…';
  bool _loading = false;
  bool _active = false;
  bool _initialLoad = true;
  bool _followTail = true;
  bool _technicalDetails = false;
  bool _newActivity = false;
  String? _loadError;
  Timer? timer;
  @override
  void initState() {
    super.initState();
    load();
    timer = Timer.periodic(const Duration(seconds: 3), (_) => load());
  }

  @override
  void dispose() {
    timer?.cancel();
    _scrollController.dispose();
    super.dispose();
  }

  Future<void> load() async {
    if (_loading) return;
    _loading = true;
    final previousResult = jsonEncode(detail?['result']);
    try {
      final value = await widget.api.get('/v2/management/jobs/${widget.id}');
      if (!mounted) return;
      setState(() {
        detail = value;
        _loadError = null;
      });
      await loadTranscript();
      if (!mounted) return;
      // The job may have finished while its final transcript pages were loading.
      if (!_active && !_terminal(detail?['job']?['status'])) {
        final completed = await widget.api.get(
          '/v2/management/jobs/${widget.id}',
        );
        if (!mounted) return;
        setState(() => detail = completed);
      }
      if (!_active && _terminal(detail?['job']?['status'])) timer?.cancel();
      if (!_initialLoad && previousResult != jsonEncode(detail?['result'])) {
        if (_followTail && !_technicalDetails) {
          _scrollToLatest();
        } else {
          setState(() => _newActivity = true);
        }
      }
      _initialLoad = false;
    } catch (error) {
      if (mounted) {
        setState(() {
          transcriptStatus = 'Verbinding onderbroken';
          _loadError = error is ApiError ? error.message : 'Laden is mislukt.';
        });
      }
    } finally {
      _loading = false;
    }
  }

  Future<void> loadTranscript() async {
    var more = true;
    while (mounted && more) {
      final after = transcriptCursor;
      final page = await widget.api.get(
        '/v2/management/jobs/${widget.id}/transcript?limit=500${after == null ? '' : '&afterSequence=$after'}',
      );
      if (!mounted) return;
      final incoming = (page['items'] as List? ?? [])
          .cast<Map<String, dynamic>>();
      final next = (page['nextSequence'] as num?)?.toInt();
      final advanced = next != null && next > (after ?? 0);
      // Old servers have no hasMore flag. Drain those pages until the cursor
      // stops, including pages containing only non-transcript job events.
      more = page['hasMore'] as bool? ?? advanced;
      if (more && !advanced) {
        throw const ApiError('Het transcript kon niet verder worden geladen.');
      }
      var changed = false;
      for (final part in incoming) {
        final key =
            '${part['attemptId']}:${part['partId'] ?? part['sequence']}';
        if (_partIds.add(key)) {
          transcript.add(part);
          changed = true;
        }
      }
      setState(() {
        if (advanced) transcriptCursor = next;
        _active = page['active'] == true;
        transcriptStatus = _active ? 'Live' : 'Afgerond';
        if (changed) {
          _conversation = normalizeTranscript(transcript);
          if (!_initialLoad && (!_followTail || _technicalDetails)) {
            _newActivity = true;
          }
        }
      });
      if (changed &&
          _followTail &&
          !_technicalDetails &&
          (_active || !_initialLoad)) {
        _scrollToLatest();
      }
    }
  }

  bool _terminal(dynamic status) =>
      const {'SUCCEEDED', 'FAILED', 'CANCELLED'}.contains(status);

  void _scrollToLatest() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted ||
          !_scrollController.hasClients ||
          _technicalDetails ||
          !_followTail) {
        return;
      }
      _scrollController.jumpTo(_scrollController.position.maxScrollExtent);
    });
  }

  String get _statusLabel {
    if (_loadError != null || transcriptStatus == 'Laden…') {
      return transcriptStatus;
    }
    return switch (detail?['job']?['status']) {
      'FAILED' => 'Mislukt',
      'CANCELLED' => 'Geannuleerd',
      'QUEUED' || 'WAITING_FOR_WORKER' => 'Wacht op uitvoering',
      _ => transcriptStatus,
    };
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: Text(
        detail?['job']?['technicalName']?.toString() ?? 'Jobdetail',
        maxLines: 2,
        overflow: TextOverflow.ellipsis,
      ),
      actions: [
        IconButton(
          onPressed: load,
          tooltip: 'Verversen',
          icon: const Icon(Icons.refresh),
        ),
      ],
    ),
    floatingActionButton: _newActivity && !_technicalDetails
        ? FloatingActionButton.extended(
            onPressed: () {
              setState(() {
                _followTail = true;
                _newActivity = false;
              });
              _scrollToLatest();
            },
            icon: const Icon(Icons.arrow_downward),
            label: const Text('Nieuwe activiteit'),
          )
        : null,
    body: detail == null
        ? Center(
            child: _loadError == null
                ? const CircularProgressIndicator()
                : Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(_loadError!),
                      TextButton(
                        onPressed: load,
                        child: const Text('Opnieuw proberen'),
                      ),
                    ],
                  ),
          )
        : NotificationListener<UserScrollNotification>(
            onNotification: (notification) {
              if (notification.depth != 0 ||
                  notification.metrics.axis != Axis.vertical) {
                return false;
              }
              _followTail = notification.metrics.extentAfter < 80;
              if (_followTail && _newActivity) {
                setState(() => _newActivity = false);
              }
              return false;
            },
            child: ListView(
              controller: _scrollController,
              padding: const EdgeInsets.fromLTRB(16, 20, 16, 88),
              children: [
                Center(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 840),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Wrap(
                          alignment: WrapAlignment.spaceBetween,
                          crossAxisAlignment: WrapCrossAlignment.center,
                          spacing: 16,
                          runSpacing: 8,
                          children: [
                            Text(
                              'Transcript',
                              style: Theme.of(context).textTheme.headlineSmall,
                            ),
                            Semantics(
                              liveRegion: true,
                              child: Chip(label: Text(_statusLabel)),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        Text(
                          '${detail!['job']['provider']} · ${detail!['job']['model']} · ${_formatInstant(detail!['job']['createdAt'])}'
                          '${detail!['job']['durationMillis'] == null ? '' : ' · ${_formatDuration(detail!['job']['durationMillis'])}'}',
                          style: Theme.of(context).textTheme.bodySmall,
                        ),
                        if (_loadError != null)
                          Padding(
                            padding: const EdgeInsets.only(top: 12),
                            child: Text(
                              '$_loadError De eerder geladen berichten blijven zichtbaar.',
                            ),
                          ),
                        const SizedBox(height: 20),
                        if ((detail!['inputAttachments'] as List? ?? const [])
                            .isNotEmpty)
                          FileCollection(
                            title: 'Meegegeven attachments',
                            emptyText: 'Geen attachments meegegeven',
                            items: (detail!['inputAttachments'] as List)
                                .cast<Map<String, dynamic>>(),
                            api: widget.api,
                            pathFor: (item) =>
                                '/v2/management/jobs/${widget.id}/attachments/${item['id']}',
                          ),
                        if (detail!['errorCode'] != null)
                          _section(
                            'Fout',
                            '${detail!['errorCode']}\n${detail!['errorMessage'] ?? ''}',
                          ),
                        TranscriptView(
                          transcript: _conversation,
                          prompt: detail!['prompt']?.toString() ?? '',
                          agentLabel: switch (detail!['job']['provider']) {
                            'CLAUDE' || 'ANTHROPIC' => 'Claude',
                            'CODEX' || 'OPENAI' => 'Codex',
                            'MISTRAL' => 'Mistral',
                            'OLLAMA' => 'Ollama',
                            _ => 'Agent',
                          },
                          result: detail!['result']?['result'] == null
                              ? null
                              : detail!['result']['result'] is String
                              ? detail!['result']['result'] as String
                              : jsonEncode(detail!['result']['result']),
                          isRunning:
                              _active && detail!['job']['status'] == 'RUNNING',
                          activeAttemptIds: {
                            for (final attempt
                                in detail!['attempts'] as List? ?? const [])
                              if (attempt['status'] == 'RUNNING')
                                attempt['id'].toString(),
                          },
                          onTechnicalDetailsChanged: (value) {
                            setState(() => _technicalDetails = value);
                          },
                          technicalDetails: [
                            _section(
                              'Metadata',
                              const JsonEncoder.withIndent(
                                '  ',
                              ).convert(detail!['job']),
                            ),
                            _section(
                              'Technische attempts',
                              const JsonEncoder.withIndent(
                                '  ',
                              ).convert(detail!['attempts']),
                            ),
                            if (detail!['result']?['repositoryResult'] != null)
                              _section(
                                'Repositorypublicatie',
                                const JsonEncoder.withIndent('  ').convert(
                                  detail!['result']['repositoryResult'],
                                ),
                              ),
                            if (detail!['result'] != null)
                              _section(
                                'Oorspronkelijk resultaat',
                                const JsonEncoder.withIndent(
                                  '  ',
                                ).convert(detail!['result']['result']),
                              ),
                          ],
                        ),
                        const SizedBox(height: 20),
                        if (detail!['result']?['verificationResult'] != null)
                          VerificationPanel(
                            result:
                                (detail!['result']['verificationResult'] as Map)
                                    .cast<String, dynamic>(),
                          ),
                        if (detail!['result'] != null &&
                            (detail!['result']['artifacts'] as List? ??
                                    const [])
                                .isNotEmpty)
                          FileCollection(
                            title: 'Teruggekomen artifacts',
                            emptyText: 'Geen artifacts teruggekomen',
                            items: (detail!['result']['artifacts'] as List)
                                .cast<Map<String, dynamic>>(),
                            api: widget.api,
                            pathFor: (item) =>
                                '/v2/management/jobs/${widget.id}/artifacts/${item['id']}',
                          ),
                      ],
                    ),
                  ),
                ),
              ],
            ),
          ),
  );

  Widget _section(String title, String value) => Padding(
    padding: const EdgeInsets.only(bottom: 16),
    child: Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              title,
              style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w700),
            ),
            const SizedBox(height: 8),
            SelectableText(value),
          ],
        ),
      ),
    ),
  );
}

class VerificationPanel extends StatelessWidget {
  final Map<String, dynamic> result;
  const VerificationPanel({super.key, required this.result});

  @override
  Widget build(BuildContext context) {
    final commands = (result['commands'] as List? ?? const [])
        .cast<Map<String, dynamic>>();
    return Padding(
      padding: const EdgeInsets.only(bottom: 16),
      child: Card(
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                'Repositoryverificatie',
                style: Theme.of(context).textTheme.titleLarge,
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 16,
                runSpacing: 8,
                children: [
                  StatusLabel(result['status']?.toString() ?? 'ONBEKEND'),
                  Text('Agentrondes: ${result['agentRounds'] ?? '-'}'),
                  Text('Configuratieversie: ${result['configVersion'] ?? '-'}'),
                ],
              ),
              if (commands.isEmpty) ...[
                const SizedBox(height: 12),
                const Text('Er zijn geen verificatiecommando’s uitgevoerd.'),
              ],
              ...commands.map((command) {
                final argv = (command['argv'] as List? ?? const [])
                    .map((value) => value.toString())
                    .join(' ');
                final output = command['outputTail']?.toString();
                return Padding(
                  padding: const EdgeInsets.only(top: 12),
                  child: Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: const Color(0xfff1f7f4),
                      borderRadius: BorderRadius.circular(10),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '${command['id']} · ${command['status']}',
                          style: const TextStyle(fontWeight: FontWeight.w700),
                        ),
                        const SizedBox(height: 4),
                        SelectableText(argv),
                        Text(
                          'Exitcode: ${command['exitCode'] ?? '-'} · duur: ${_formatDuration(command['durationMillis'])}',
                        ),
                        if (output != null && output.isNotEmpty) ...[
                          const SizedBox(height: 8),
                          SelectableText(output),
                        ],
                      ],
                    ),
                  ),
                );
              }),
            ],
          ),
        ),
      ),
    );
  }
}

class FileCollection extends StatelessWidget {
  final String title;
  final String emptyText;
  final List<Map<String, dynamic>> items;
  final ApiClient api;
  final String Function(Map<String, dynamic>) pathFor;
  const FileCollection({
    super.key,
    required this.title,
    required this.emptyText,
    required this.items,
    required this.api,
    required this.pathFor,
  });

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(bottom: 16),
    child: Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              title,
              style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w800),
            ),
            const SizedBox(height: 12),
            if (items.isEmpty) Text(emptyText),
            ...items.map(
              (item) => Padding(
                padding: const EdgeInsets.only(bottom: 12),
                child: _FileItem(item: item, api: api, path: pathFor(item)),
              ),
            ),
          ],
        ),
      ),
    ),
  );
}

class _FileItem extends StatefulWidget {
  final Map<String, dynamic> item;
  final ApiClient api;
  final String path;
  const _FileItem({required this.item, required this.api, required this.path});

  @override
  State<_FileItem> createState() => _FileItemState();
}

class _FileItemState extends State<_FileItem> {
  Future<Uint8List>? preview;

  bool get isImage =>
      widget.item['mimeType']?.toString().startsWith('image/') == true;

  @override
  void initState() {
    super.initState();
    if (isImage) preview = widget.api.getBytes(widget.path);
  }

  @override
  void didUpdateWidget(covariant _FileItem oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.path != widget.path ||
        oldWidget.item['mimeType'] != widget.item['mimeType']) {
      preview = isImage ? widget.api.getBytes(widget.path) : null;
    }
  }

  @override
  Widget build(BuildContext context) {
    final filename = widget.item['filename']?.toString() ?? 'bestand';
    final mimeType =
        widget.item['mimeType']?.toString() ?? 'application/octet-stream';
    final size = widget.item['sizeBytes'] as int? ?? 0;
    return Container(
      width: double.infinity,
      decoration: BoxDecoration(
        color: const Color(0xfff5f9f7),
        border: Border.all(color: const Color(0xffc7d4cf)),
        borderRadius: BorderRadius.circular(12),
      ),
      clipBehavior: Clip.antiAlias,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (isImage)
            FutureBuilder<Uint8List>(
              future: preview,
              builder: (context, snapshot) {
                if (snapshot.hasData) {
                  return Container(
                    width: double.infinity,
                    constraints: const BoxConstraints(maxHeight: 480),
                    color: Colors.white,
                    child: Image.memory(
                      snapshot.data!,
                      fit: BoxFit.contain,
                      semanticLabel: 'Voorbeeld van $filename',
                    ),
                  );
                }
                if (snapshot.hasError) {
                  return const Padding(
                    padding: EdgeInsets.all(20),
                    child: Text(
                      'Afbeeldingsvoorbeeld kon niet worden geladen.',
                    ),
                  );
                }
                return const SizedBox(
                  height: 120,
                  child: Center(child: CircularProgressIndicator()),
                );
              },
            ),
          ListTile(
            leading: Icon(isImage ? Icons.image_outlined : Icons.description),
            title: Text(filename),
            subtitle: Text(
              '$mimeType · ${_formatBytes(size)}\nSHA-256 ${widget.item['sha256']}',
            ),
            trailing: IconButton(
              tooltip: 'Download $filename',
              icon: const Icon(Icons.download),
              onPressed: () =>
                  widget.api.download(widget.path, filename, mimeType),
            ),
          ),
        ],
      ),
    );
  }
}

String _formatInstant(dynamic raw) {
  final value = DateTime.tryParse(raw?.toString() ?? '')?.toLocal();
  return value == null ? 'Onbekend' : _formatDateTime(value);
}

String _formatDateTime(DateTime value) =>
    '${value.day.toString().padLeft(2, '0')}-${value.month.toString().padLeft(2, '0')}-${value.year} '
    '${value.hour.toString().padLeft(2, '0')}:${value.minute.toString().padLeft(2, '0')}:${value.second.toString().padLeft(2, '0')}';

String _formatFilterDateTime(DateTime value) =>
    '${value.day.toString().padLeft(2, '0')}-${value.month.toString().padLeft(2, '0')} '
    '${value.hour.toString().padLeft(2, '0')}:${value.minute.toString().padLeft(2, '0')}';

String _formatDuration(dynamic raw) {
  final milliseconds = raw is num ? raw.toInt() : int.tryParse('$raw');
  if (milliseconds == null) return 'Niet beschikbaar';
  final duration = Duration(milliseconds: milliseconds);
  final parts = <String>[];
  if (duration.inHours > 0) parts.add('${duration.inHours}u');
  final minutes = duration.inMinutes.remainder(60);
  if (minutes > 0 || duration.inHours > 0) parts.add('${minutes}m');
  final seconds = duration.inSeconds.remainder(60);
  parts.add('${seconds}s');
  return parts.join(' ');
}

String _formatJobCosts(Map<String, dynamic> job) {
  if (job['costAvailable'] != true) return 'Niet beschikbaar';
  return _formatCosts(
    (job['costs'] as List? ?? const []).cast<Map<String, dynamic>>(),
  );
}

String _formatCosts(List<Map<String, dynamic>> costs) {
  if (costs.isEmpty) return 'Geen prijsberekening beschikbaar';
  return costs
      .map(
        (cost) =>
            '${cost['currency']} ${cost['amount']} · ${_formatCostKind(cost['kind'])}',
      )
      .join(' · ');
}

String _formatCostKind(dynamic raw) {
  switch (raw?.toString()) {
    case 'DIRECT':
      return 'werkelijke API-kosten';
    case 'CALCULATED':
      return 'API-kosten (berekend)';
    case 'API_EQUIVALENT':
      return 'API-equivalent (abonnement)';
    case 'ALLOCATED':
      return 'toegerekende abonnementskosten';
    default:
      return 'bedrag';
  }
}

String _formatExecutionMode(dynamic raw) {
  switch (raw?.toString()) {
    case 'API':
      return 'API (werkelijk)';
    case 'SUBSCRIPTION':
      return 'SUBSCRIPTION (abonnement)';
    case 'MOCK':
      return 'MOCK';
    default:
      return raw?.toString() ?? 'onbekend';
  }
}

String _formatBytes(int bytes) {
  if (bytes >= 1024 * 1024) {
    return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MB';
  }
  if (bytes >= 1024) return '${(bytes / 1024).toStringAsFixed(1)} kB';
  return '$bytes bytes';
}
