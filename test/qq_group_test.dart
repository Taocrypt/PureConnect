import 'package:flutter_test/flutter_test.dart';
import 'package:zju_connect/core/qq_group.dart';

void main() {
  test('builds QQ scheme with encoded invite url', () {
    expect(qqGroupScheme('https://qm.qq.com/q/tLAgIcTjFY'),
        'mqqopensdkapi://bizAgent/qm/qr?url=https%3A%2F%2Fqm.qq.com%2Fq%2FtLAgIcTjFY');
  });
  test('group card and windows schemes carry the group number', () {
    expect(qqGroupCard('1132248058'), contains('uin=1132248058&card_type=group'));
    expect(qqGroupWindows('1132248058'), 'tencent://groupwpa/?subcmd=all&uin=1132248058');
  });
}
