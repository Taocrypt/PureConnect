import 'dart:io';

import 'errors.dart';

/// Automatic reconnect: which drops are retried, and when.
///
/// Android runs the same rules natively in CoreService (ErrorRules.kt /
/// `CoreService.decideReconnect`) so a reconnect also happens while the
/// Flutter UI is gone; test/reconnect_test.dart keeps the two rule tables
/// identical. Desktop runs them here, in CoreController.

/// Most attempts in a row before giving up (reset after a connection).
const maxReconnectAttempts = 20;

/// Longest wait between two attempts once backing off (seconds).
const maxReconnectBackoff = 300;

/// Seconds before reconnect [attempt] (1-based) with the user's [base]
/// delay: the first three use it as is, later ones double up to
/// [maxReconnectBackoff] (never below [base]), so a network that keeps
/// failing (a phone whose ROM cuts background traffic with the screen off)
/// does not use up every attempt in a couple of minutes. CoreService.kt
/// `backoffDelay` is the same function.
int reconnectBackoff(int base, int attempt) {
  final b = base.clamp(1, 3600);
  if (attempt <= 3) return b;
  final shift = (attempt - 3).clamp(0, 16);
  final cap = b > maxReconnectBackoff ? b : maxReconnectBackoff;
  final v = b * (1 << shift);
  return v > cap ? cap : v;
}

/// Error keys (see [errorRules]) a retry can fix: the tunnel or the network
/// went away, not the login. `kicked` is deliberately absent: reconnecting
/// would sign the other device out in turn.
const reconnectableErrors = {
  'session_expired', 'shutdown', 'reconnect_later', 'tunnel', 'network', 'dns', 'no_node', 'core_crashed',
};

/// Whether a session that ended with [error] is worth retrying. No error
/// (the core just went away) and errors no rule knows count as retryable.
bool isReconnectable(String? error) {
  if (error == null) return true;
  final key = errorKey(error);
  return key == null || reconnectableErrors.contains(key);
}

/// The error says the device itself is offline (no route, DNS dead), so a
/// retry only makes sense once the network is back.
bool looksOffline(String? error) {
  if (error == null) return false;
  final key = errorKey(error);
  if (key == 'dns' || key == 'network') return true;
  return RegExp(r'network is unreachable|no route to host|lookup .*(i/o timeout|operation was canceled)|software caused connection abort',
          caseSensitive: false)
      .hasMatch(error);
}

enum DropAction {
  /// Nothing to do: the user stopped it, or it never connected.
  none,

  /// Tell the user it dropped (or that retrying gave up); no retry.
  notify,

  /// Retry after the delay.
  retry,

  /// Retry once the network is back, then after the delay.
  waitNetworkThenRetry,
}

class DropDecision {
  const DropDecision(this.action, {this.alert = false, this.gaveUp = false});
  final DropAction action;

  /// Show the "disconnected" alert (and vibrate on Android): once per drop,
  /// never for a failed retry.
  final bool alert;

  /// Retries ran out or stopped on an error a retry cannot fix.
  final bool gaveUp;

  @override
  String toString() => 'DropDecision($action, alert: $alert, gaveUp: $gaveUp)';
}

/// What to do after a session ended without the user stopping it.
///
/// [wasConnected]: this run reached "connected" (a real drop, not a failed
/// attempt). [attempts]: reconnect attempts already made in this chain; a
/// failed attempt ([wasConnected] false, [attempts] > 0) keeps retrying
/// until [maxAttempts].
DropDecision decideAfterDrop({
  required bool userStop,
  required bool wasConnected,
  required int attempts,
  required bool autoReconnect,
  required String? error,
  bool hasProfile = true,
  int maxAttempts = maxReconnectAttempts,
}) {
  if (userStop) return const DropDecision(DropAction.none);
  final retrying = attempts > 0;
  if (!wasConnected && !retrying) return const DropDecision(DropAction.none);
  final canRetry = autoReconnect && hasProfile && isReconnectable(error) && attempts < maxAttempts;
  if (!canRetry) {
    return DropDecision(DropAction.notify, alert: wasConnected, gaveUp: retrying);
  }
  return DropDecision(
    looksOffline(error) ? DropAction.waitNetworkThenRetry : DropAction.retry,
    alert: wasConnected,
  );
}

/// Desktop: whether the network looks back for [host]:[port] (the VPN
/// server). A host name only has to resolve (the server itself may sit
/// behind a front proxy); an IP literal needs a TCP connection to open.
Future<bool> serverReachable(String host, int port, {Duration timeout = const Duration(seconds: 4)}) async {
  try {
    final literal = InternetAddress.tryParse(host);
    if (literal == null) {
      final addrs = await InternetAddress.lookup(host).timeout(timeout);
      return addrs.isNotEmpty;
    }
    final s = await Socket.connect(literal, port, timeout: timeout);
    s.destroy();
    return true;
  } catch (_) {
    return false;
  }
}

/// Polls [probe] every [interval] until it says the network is back, until
/// [cancelled] says to stop, or until [maxWait] has passed (then the caller
/// simply tries: a probe that never succeeds must not stall reconnects for
/// good). False only when cancelled.
Future<bool> waitForNetwork(
  Future<bool> Function() probe, {
  required bool Function() cancelled,
  Duration interval = const Duration(seconds: 5),
  Duration maxWait = const Duration(minutes: 10),
}) async {
  final end = DateTime.now().add(maxWait);
  while (!cancelled()) {
    if (await probe()) return !cancelled();
    if (cancelled()) return false;
    if (DateTime.now().isAfter(end)) return true;
    await Future<void>.delayed(interval);
  }
  return false;
}
