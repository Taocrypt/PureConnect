import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:zju_connect/core/system_accent.dart';

void main() {
  Duration none(int _) => Duration.zero;

  test('a colour on the first try', () async {
    expect(await readSystemAccent(() async => 0x112233, backoff: none), const Color(0xFF112233));
  });

  test('retries a missing handler, a null answer and a lost reply', () async {
    var calls = 0;
    final color = await readSystemAccent(() {
      calls++;
      switch (calls) {
        case 1:
          throw MissingPluginException('systemAccent');
        case 2:
          return Future.value(null);
        case 3:
          return Completer<int?>().future; // never answers
        default:
          return Future.value(0xFF0067C0);
      }
    }, timeout: const Duration(milliseconds: 20), backoff: none);
    expect(calls, 4);
    expect(color, const Color(0xFF0067C0));
  });

  test('gives up with null after the attempts', () async {
    var calls = 0;
    final color = await readSystemAccent(() async {
      calls++;
      return null;
    }, attempts: 3, backoff: none);
    expect(calls, 3);
    expect(color, isNull);
  });
}
