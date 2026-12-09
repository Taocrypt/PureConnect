import 'package:flutter_test/flutter_test.dart';
import 'package:zju_connect/core/trusted_devices.dart';

void main() {
  test('parses the core device-limit challenge', () {
    const msg = '已达到绑定上限\n'
        '1) laptop  os=Windows  type=pc  bindTime=2026-10-01 10:00:00\n'
        '2) 3f2a9c  os=Android  type=mobile  bindTime=2026-11-02 08:30:00\n'
        'Trusted devices: 2/2, enter 1 number(s) to unbind, comma separated:';
    final c = TrustedDeviceChallenge.parse(msg)!;
    expect(c.devices.length, 2);
    expect(c.devices[0].name, 'laptop');
    expect(c.devices[1].os, 'Android');
    expect(c.devices[1].bindTime, '2026-11-02 08:30:00');
    expect(c.need, 1);
    expect(c.current, 2);
    expect(c.limit, 2);
    expect(c.serverMessage, '已达到绑定上限');
    expect(TrustedDeviceChallenge.answer({2, 1}), '1,2');
  });

  test('device names with spaces', () {
    const msg = '1) My Mac Book  os=macOS  type=pc  bindTime=\n'
        'Trusted devices: 3/2, enter 2 number(s) to unbind, comma separated:';
    final c = TrustedDeviceChallenge.parse(msg)!;
    expect(c.devices.single.name, 'My Mac Book');
    expect(c.need, 1); // clamped to the list
  });

  test('other code challenges are not device lists', () {
    expect(TrustedDeviceChallenge.parse('请输入短信验证码'), isNull);
  });
}
