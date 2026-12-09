import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:zju_connect/core/errors.dart';
import 'package:zju_connect/core/protocol.dart';
import 'package:zju_connect/core/reconnect.dart';
import 'package:zju_connect/l10n/strings.dart';
import 'package:zju_connect/models/settings.dart';
import 'package:zju_connect/state/providers.dart';

// Errors from a real drop on a phone (network change / screen off).
const _dnsTimeout = 'tunnel closed: dial tcp: lookup vpn.example.edu.cn: i/o timeout';
const _unreachable =
    'tunnel closed: dial tcp: lookup vpn.example.edu.cn on [::1]:53: dial udp 192.168.10.1:53: connect: network is unreachable';
const _canceled = 'open L3 tunnel: dial tcp: lookup vpn.example.edu.cn: operation was canceled';
const _kicked = 'kicked offline: the account signed in on another device (unexpected recv handshake reply (0x08))';

DropDecision _d({
  bool userStop = false,
  bool wasConnected = true,
  int attempts = 0,
  bool auto = true,
  String? error = _dnsTimeout,
  bool hasProfile = true,
}) =>
    decideAfterDrop(
      userStop: userStop,
      wasConnected: wasConnected,
      attempts: attempts,
      autoReconnect: auto,
      error: error,
      hasProfile: hasProfile,
    );

void main() {
  group('decideAfterDrop', () {
    test('a drop from a real session is retried and alerted once', () {
      final d = _d();
      expect(d.action, isNot(DropAction.none));
      expect(d.action, isNot(DropAction.notify));
      expect(d.alert, isTrue);
    });

    test('offline-looking errors wait for the network first', () {
      for (final e in [_dnsTimeout, _unreachable, _canceled]) {
        expect(_d(error: e).action, DropAction.waitNetworkThenRetry, reason: e);
      }
      expect(_d(error: 'tunnel closed: EOF').action, DropAction.retry);
      expect(_d(error: null).action, DropAction.retry);
    });

    test('a failed attempt keeps retrying until the maximum, without alerting', () {
      for (var n = 1; n < maxReconnectAttempts; n++) {
        final d = _d(wasConnected: false, attempts: n, error: _canceled);
        expect(d.action, DropAction.waitNetworkThenRetry, reason: 'attempt $n');
        expect(d.alert, isFalse, reason: 'no alert per retry');
      }
      final last = _d(wasConnected: false, attempts: maxReconnectAttempts, error: _canceled);
      expect(last.action, DropAction.notify);
      expect(last.gaveUp, isTrue);
      expect(last.alert, isFalse);
    });

    test('never after the user stopped it', () {
      expect(_d(userStop: true).action, DropAction.none);
      expect(_d(userStop: true, wasConnected: false, attempts: 3).action, DropAction.none);
    });

    test('a first connect that fails is not a drop', () {
      expect(_d(wasConnected: false, attempts: 0).action, DropAction.none);
    });

    test('kicked offline is alerted but never reconnected', () {
      final d = _d(error: _kicked);
      expect(d.action, DropAction.notify);
      expect(d.alert, isTrue);
      expect(d.gaveUp, isFalse);
    });

    test('login errors and a retry that hits one stop the chain', () {
      expect(_d(error: 'invalid username or password').action, DropAction.notify);
      final d = _d(wasConnected: false, attempts: 2, error: 'invalid username or password');
      expect(d.action, DropAction.notify);
      expect(d.gaveUp, isTrue);
    });

    test('auto reconnect off: alert only', () {
      final d = _d(auto: false);
      expect(d.action, DropAction.notify);
      expect(d.alert, isTrue);
    });

    test('no profile: no retry', () {
      expect(_d(hasProfile: false).action, DropAction.notify);
    });
  });

  test('backoff: the set delay first, then doubling up to five minutes', () {
    expect([for (var n = 1; n <= 10; n++) reconnectBackoff(5, n)], [5, 5, 5, 10, 20, 40, 80, 160, 300, 300]);
    expect(reconnectBackoff(600, 9), 600, reason: 'never below the set delay');
    expect(reconnectBackoff(0, 1), 1);
    // Twenty attempts take long enough to ride out a phone in the pocket.
    var total = 0;
    for (var n = 1; n <= maxReconnectAttempts; n++) {
      total += reconnectBackoff(5, n);
    }
    expect(total, greaterThan(3600));
  });

  test('waitForNetwork polls until the probe succeeds, stops when cancelled', () async {
    var calls = 0;
    final ok = await waitForNetwork(() async => ++calls >= 3,
        cancelled: () => false, interval: const Duration(milliseconds: 1));
    expect(ok, isTrue);
    expect(calls, 3);
    var stop = false;
    final f = waitForNetwork(() async => false, cancelled: () => stop, interval: const Duration(milliseconds: 1));
    stop = true;
    expect(await f, isFalse);
    expect(
        await waitForNetwork(() async => false,
            cancelled: () => false, interval: const Duration(milliseconds: 1), maxWait: Duration.zero),
        isTrue,
        reason: 'gives up waiting and lets the caller try');
  });

  test('CoreController keeps its public helpers', () {
    expect(CoreController.isReconnectable(_dnsTimeout), isTrue);
    expect(CoreController.isReconnectable(_kicked), isFalse);
    expect(CoreController.maxReconnectAttempts, maxReconnectAttempts);
    final p = CoreController.nativePolicy(AppSettings()
      ..autoReconnect = true
      ..reconnectDelay = 0
      ..vibrateOnDrop = false);
    expect(p, {'auto_reconnect': true, 'delay': 1, 'max': maxReconnectAttempts, 'notifications': true, 'vibrate': false});
  });

  test('native reconnect event parses', () {
    final e = CoreEvent.parse({'type': 'reconnect', 'state': 'scheduled', 'at': 1000, 'attempt': 2, 'max': 20, 'error': 'x'});
    expect(e, isA<ReconnectEvent>());
    final r = e! as ReconnectEvent;
    expect(r.phase, NativeReconnectPhase.scheduled);
    expect(r.pending, isTrue);
    expect(r.at, DateTime.fromMillisecondsSinceEpoch(1000));
    expect((r.attempt, r.max, r.error), (2, 20, 'x'));
    final w = CoreEvent.parse({'type': 'reconnect', 'state': 'waiting_network', 'at': 0, 'error': ''})! as ReconnectEvent;
    expect(w.phase, NativeReconnectPhase.waitingNetwork);
    expect(w.at, isNull);
    expect(w.error, isNull);
    final s = CoreEvent.parse({'type': 'reconnect', 'state': 'stopped', 'gave_up': true})! as ReconnectEvent;
    expect(s.pending, isFalse);
    expect(s.gaveUp, isTrue);
  });

  test('vibrate setting defaults on and survives JSON', () {
    expect(AppSettings.fromJson(const {}).vibrateOnDrop, isTrue);
    final s = AppSettings()..vibrateOnDrop = false;
    expect(AppSettings.fromJson(s.toJson()).vibrateOnDrop, isFalse);
    // Not a connection setting: changing it never asks to reconnect.
    expect(connectionSettingsKey(s), connectionSettingsKey(AppSettings()));
  });

  test('new strings exist in both languages', () {
    for (final k in ['reconnecting', 'reconnect_countdown', 'reconnect_waiting_network', 'reconnect_gave_up', 'vibrate_on_drop', 'vibrate_on_drop_desc']) {
      expect(S('zh').t(k), isNot(k));
      expect(S('en').t(k), isNot(k));
    }
    expect(S('zh').t('vibrate_on_drop'), '掉线震动提醒');
    expect(S('zh').t('reconnect_countdown', {'s': '5', 'n': '1', 'max': '20'}), '5 秒后自动重连 (1/20)');
  });

  group('Android copy of the rules', () {
    final kt = File('android/app/src/main/kotlin/com/taocrypt/pureconnect/ErrorRules.kt');
    final policy = File('android/app/src/main/kotlin/com/taocrypt/pureconnect/ReconnectPolicy.kt');

    test('ErrorRules.kt matches errors.dart (run tool/gen_android_errors.py)', () {
      final src = kt.readAsStringSync();
      final native = [
        for (final m in RegExp(r'"([a-z_]+)" to r\("""(.*?)"""\)').allMatches(src)) (m.group(1)!, m.group(2)!),
      ];
      expect(native, [for (final r in errorRules) (r.key, r.pattern.pattern)]);
      final set = RegExp(r'val reconnectable: Set<String> = setOf\((.*?)\)').firstMatch(src)!.group(1)!;
      expect({for (final m in RegExp(r'"([a-z_]+)"').allMatches(set)) m.group(1)!}, reconnectableErrors);
      for (final r in errorRules) {
        expect(src, contains('"${r.key}" to R.string.err_${r.key}'), reason: 'message for ${r.key}');
      }
    });

    test('error messages exist in both Android languages', () {
      for (final dir in ['values', 'values-zh']) {
        final xml = File('android/app/src/main/res/$dir/errors.xml').readAsStringSync();
        for (final r in errorRules) {
          expect(xml, contains('name="err_${r.key}"'), reason: '$dir ${r.key}');
        }
      }
      // Generated from the Dart table.
      final zh = File('android/app/src/main/res/values-zh/errors.xml').readAsStringSync();
      expect(zh, contains(humanizeErrorIn('zh', _kicked)));
    });

    test('Kotlin backoff is the Dart one', () {
      final src = policy.readAsStringSync();
      expect(src, contains('if (attempt <= 3) return b'));
      expect(src, contains('val cap = maxOf(b, $maxReconnectBackoff)'));
      expect(src, contains('(attempt - 3).coerceIn(0, 16)'));
    });

    test('vibration permission and channel', () {
      final manifest = File('android/app/src/main/AndroidManifest.xml').readAsStringSync();
      expect(manifest, contains('android.permission.VIBRATE'));
      expect(manifest, contains('android.permission.WAKE_LOCK'));
      final service = File('android/app/src/main/kotlin/com/taocrypt/pureconnect/CoreService.kt').readAsStringSync();
      expect(service, contains('ALERT_VIBRATE_CHANNEL = "alerts_vibrate"'));
    });
  });
}
