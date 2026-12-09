/// Parses the aTrust "too many trusted devices" challenge (code kind
/// `device`) the core sends when binding this device would exceed the
/// account's limit. The core formats it as text (upstream PR #166):
///
/// ```text
/// [server message]
/// 1) NAME  os=OS  type=TYPE  bindTime=TIME
/// ...
/// Trusted devices: CUR/LIMIT, enter NEED number(s) to unbind, comma separated:
/// ```
///
/// The answer is the 1-based numbers joined with commas.
class TrustedDevice {
  const TrustedDevice({required this.number, required this.name, this.os = '', this.type = '', this.bindTime = ''});
  final int number;
  final String name, os, type, bindTime;
}

class TrustedDeviceChallenge {
  const TrustedDeviceChallenge({
    required this.devices,
    required this.need,
    this.current = 0,
    this.limit = 0,
    this.serverMessage = '',
  });
  final List<TrustedDevice> devices;
  final int need, current, limit;
  final String serverMessage;

  static final _line = RegExp(r'^\s*(\d+)\)\s+(.*?)\s+os=(.*?)\s+type=(.*?)\s+bindTime=(.*?)\s*$');
  static final _summary =
      RegExp(r'Trusted devices:\s*(\d+)\s*/\s*(\d+),\s*enter\s+(\d+)\s+number', caseSensitive: false);

  /// Null when the text doesn't look like a device list (then the plain
  /// code dialog is shown).
  static TrustedDeviceChallenge? parse(String message) {
    final devices = <TrustedDevice>[];
    final other = <String>[];
    int? cur, limit, need;
    for (final raw in message.split('\n')) {
      final m = _line.firstMatch(raw);
      if (m != null) {
        devices.add(TrustedDevice(
          number: int.parse(m[1]!),
          name: m[2]!.trim(),
          os: m[3]!.trim(),
          type: m[4]!.trim(),
          bindTime: m[5]!.trim(),
        ));
        continue;
      }
      final s = _summary.firstMatch(raw);
      if (s != null) {
        cur = int.parse(s[1]!);
        limit = int.parse(s[2]!);
        need = int.parse(s[3]!);
        continue;
      }
      if (raw.trim().isNotEmpty) other.add(raw.trim());
    }
    if (devices.isEmpty || need == null) return null;
    return TrustedDeviceChallenge(
      devices: devices,
      need: need.clamp(1, devices.length),
      current: cur ?? 0,
      limit: limit ?? 0,
      serverMessage: other.join('\n'),
    );
  }

  static String answer(Iterable<int> numbers) => (numbers.toList()..sort()).join(',');
}
