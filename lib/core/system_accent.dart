import 'dart:async';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'desktop_window.dart';

/// Reads the system accent (0xAARRGGBB) through [invoke], retrying when the
/// call fails, hangs or answers null. A single early call is not trusted:
/// the swatch 「跟随系统」 only exists while this yields a colour, and the
/// provider below caches whatever the first read produced for the whole
/// run, so one MissingPluginException / null / lost reply at start-up used
/// to hide the swatch until the app restarted.
Future<Color?> readSystemAccent(
  Future<int?> Function() invoke, {
  int attempts = 5,
  Duration timeout = const Duration(seconds: 2),
  Duration Function(int attempt)? backoff,
}) async {
  for (var i = 0; i < attempts; i++) {
    if (i > 0) await Future<void>.delayed((backoff ?? _backoff)(i));
    try {
      final v = await invoke().timeout(timeout);
      if (v != null) return Color(v | 0xFF000000);
    } catch (_) {
      // MissingPluginException (handler not set yet), PlatformException,
      // TimeoutException: try again.
    }
  }
  return null;
}

Duration _backoff(int attempt) => Duration(milliseconds: 250 * (1 << (attempt - 1)).clamp(1, 8));

/// System accent colour used as the seed while following the system: the
/// Android 12+ wallpaper colour, the Windows accent (DWM colorization, with
/// the DWM AccentColor registry value as fallback) or the macOS accent
/// colour. Linux has none (null). The desktop runners send `accentChanged`
/// when the user picks another accent; DesktopShell then invalidates this.
final systemAccentProvider = FutureProvider<Color?>((ref) async {
  if (Platform.isAndroid) {
    return readSystemAccent(() => const MethodChannel('zju_connect/core').invokeMethod<int>('systemAccent'));
  }
  if (Platform.isWindows || Platform.isMacOS) {
    return readSystemAccent(() => DesktopWindow.channel.invokeMethod<int>('systemAccent'));
  }
  return null;
});
