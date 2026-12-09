import 'dart:io';

import 'package:flutter/services.dart';

const _channel = MethodChannel('zju_connect/core');

/// Download/PureConnect on Android once it is known writable; logs and debug
/// files (PCAP, TLS keys) are stored there. Null elsewhere or when Android
/// refused, in which case they stay in the app's data folder.
String? publicLogDir;

/// Folder name shown to the user.
const publicLogDirLabel = 'Download/PureConnect';

/// Finds Download/PureConnect. [request] may show the storage permission
/// prompt, which only Android 9 and older ask for.
Future<String?> resolvePublicLogDir({bool request = false}) async {
  if (!Platform.isAndroid) return null;
  try {
    final d = await _channel.invokeMethod<String>('publicLogDir', {'request': request});
    if (d != null && d.isNotEmpty) publicLogDir = d;
  } catch (_) {}
  return publicLogDir;
}

/// Makes a file written by path show up for MTP / other apps right away.
Future<void> scanPublicFile(String path) async {
  if (!Platform.isAndroid) return;
  try {
    await _channel.invokeMethod('scanFile', {'path': path});
  } catch (_) {}
}
