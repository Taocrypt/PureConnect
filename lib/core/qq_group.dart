import 'dart:io';

import 'package:flutter/services.dart';
import 'package:url_launcher/url_launcher.dart';

const _channel = MethodChannel('zju_connect/core');

/// QQ-family apps that handle group links, tried in order.
const qqPackages = ['com.tencent.mobileqq', 'com.tencent.tim', 'com.tencent.qqlite'];

/// QQ's group card by group number (mobile QQ / TIM, macOS QQ).
String qqGroupCard(String group) =>
    'mqqapi://card/show_pslcard?src_type=internal&version=1&uin=$group&card_type=group&source=qrcode';

/// QQ's own scheme for a qm.qq.com invite link.
String qqGroupScheme(String inviteUrl) =>
    'mqqopensdkapi://bizAgent/qm/qr?url=${Uri.encodeComponent(inviteUrl)}';

/// Desktop QQ on Windows (tencent:// protocol handler).
String qqGroupWindows(String group) => 'tencent://groupwpa/?subcmd=all&uin=$group';

/// Opens the QQ group directly in QQ / TIM when possible, otherwise the
/// invite page in the browser (which also offers "open in QQ").
Future<void> openQqGroup(String inviteUrl, {String? group}) async {
  if (Platform.isAndroid) {
    final urls = [if (group != null) qqGroupCard(group), qqGroupScheme(inviteUrl), inviteUrl];
    for (final pkg in qqPackages) {
      for (final url in urls) {
        try {
          final ok = await _channel.invokeMethod<bool>('openUrl', {'url': url, 'package': pkg});
          if (ok == true) return;
        } catch (_) {}
      }
    }
  } else if (group != null && (Platform.isWindows || Platform.isMacOS)) {
    final uri = Uri.parse(Platform.isWindows ? qqGroupWindows(group) : qqGroupCard(group));
    try {
      if (await canLaunchUrl(uri) && await launchUrl(uri, mode: LaunchMode.externalApplication)) return;
    } catch (_) {}
  }
  await launchUrl(Uri.parse(inviteUrl), mode: LaunchMode.externalApplication);
}
