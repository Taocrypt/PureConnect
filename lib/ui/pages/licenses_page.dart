import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart';

import '../../l10n/strings.dart';
import '../kit/app_glyphs.dart';
import '../kit/common.dart';
import '../kit/dashboard_kit.dart';

/// The packages behind [LicenseRegistry], grouped by package name: PureConnect
/// (and the projects registered with it in main.dart) first, the rest
/// alphabetically. Each package keeps its entries in registry order.
class LicensePackage {
  LicensePackage(this.name);
  final String name;
  final List<LicenseEntry> entries = [];
}

/// Names shown before every other package: PureConnect's own licence first.
const _pinned = ['PureConnect', 'zju-connect', 'FlClash', 'EZ4Connect', 'hitsz-connect-verge'];

@visibleForTesting
Future<List<LicensePackage>> collectLicenses([Stream<LicenseEntry>? source]) async {
  final byName = <String, LicensePackage>{};
  await for (final entry in source ?? LicenseRegistry.licenses) {
    for (final name in entry.packages) {
      byName.putIfAbsent(name, () => LicensePackage(name)).entries.add(entry);
    }
  }
  int rank(String n) {
    final i = _pinned.indexOf(n);
    return i < 0 ? _pinned.length : i;
  }

  return byName.values.toList()
    ..sort((a, b) {
      final r = rank(a.name).compareTo(rank(b.name));
      return r != 0 ? r : a.name.toLowerCase().compareTo(b.name.toLowerCase());
    });
}

/// 开源许可 (secondary page from 关于), in the app's own style: PureConnect's
/// AGPL-3.0 notice, then every package with its number of licences; a
/// package opens [LicenseDetailPage].
class LicensesPage extends StatefulWidget {
  const LicensesPage({super.key, required this.version, this.source});

  /// App version for the notice ('' when not known yet).
  final String version;

  /// Licences to list (tests); [LicenseRegistry.licenses] by default.
  final Stream<LicenseEntry>? source;

  @override
  State<LicensesPage> createState() => _LicensesPageState();
}

class _LicensesPageState extends State<LicensesPage> {
  late final Future<List<LicensePackage>> _packages = collectLicenses(widget.source);

  @override
  Widget build(BuildContext context) {
    final cs = context.colorScheme;
    return AppPage(
      canPop: true,
      title: context.tr('open_source_licenses'),
      body: FutureBuilder<List<LicensePackage>>(
        future: _packages,
        builder: (context, snap) {
          final packages = snap.data;
          return PageList(children: [
            SettingsGroup(children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(20, 16, 20, 16),
                child: Column(crossAxisAlignment: CrossAxisAlignment.start, spacing: 4, children: [
                  Text(
                    widget.version.isEmpty ? 'PureConnect' : 'PureConnect v${widget.version}',
                    style: AppTextStyle.headline.of(context, emphasized: true),
                  ),
                  Text('Copyright (C) PureConnect contributors', style: DashboardText.label(context)),
                  Text('GNU AGPL-3.0-only', style: DashboardText.label(context, color: cs.primary)),
                  const SizedBox(height: 4),
                  Text(context.tr('licenses_notice'),
                      style: AppTextStyle.subheadline.of(context).copyWith(color: cs.onSurfaceVariant, height: 1.5)),
                ]),
              ),
            ]),
            if (packages == null)
              const Padding(padding: EdgeInsets.all(32), child: Center(child: ActivityIndicator()))
            else
              SettingsGroup(title: context.tr('licenses_packages', {'n': '${packages.length}'}), children: [
                for (final p in packages)
                  SettingsTile(
                    glyph: p.name == 'PureConnect' ? AppGlyphs.verified : null,
                    title: p.name,
                    subtitle: context.tr('licenses_count', {'n': '${p.entries.length}'}),
                    chevron: true,
                    onTap: () => pushPage(context, (_) => LicenseDetailPage(package: p)),
                  ),
              ]),
          ]);
        },
      ),
    );
  }
}

/// One package's licence texts, paragraph by paragraph (built lazily: some
/// licences, like the AGPL, run to hundreds of paragraphs).
class LicenseDetailPage extends StatelessWidget {
  const LicenseDetailPage({super.key, required this.package});
  final LicensePackage package;

  @override
  Widget build(BuildContext context) {
    final cs = context.colorScheme;
    final mobile = isMobileLayout(context);
    final body = AppTextStyle.subheadline.of(context).copyWith(color: cs.onSurfaceVariant, height: 1.55);
    // Flattened: a header per licence when there are several, then its
    // paragraphs.
    final items = <Widget Function(BuildContext)>[];
    final many = package.entries.length > 1;
    for (final (i, entry) in package.entries.indexed) {
      if (many) {
        items.add((context) => Padding(
              padding: EdgeInsets.fromLTRB(4, i == 0 ? 4 : 28, 4, 8),
              child: Text(context.tr('licenses_nth', {'n': '${i + 1}', 'total': '${package.entries.length}'}),
                  style: DashboardText.cardTitle(context)),
            ));
      } else if (i > 0) {
        items.add((_) => const SizedBox(height: 24));
      }
      for (final para in entry.paragraphs) {
        final centered = para.indent == LicenseParagraph.centeredIndent;
        items.add((context) => Padding(
              padding: EdgeInsetsDirectional.only(start: 4 + (centered ? 0 : para.indent * 16.0), end: 4, top: 8),
              child: Text(para.text, textAlign: centered ? TextAlign.center : TextAlign.start, style: body),
            ));
      }
    }
    final bottom = (mobile ? dockInset(context) + 24 : 24) + MediaQuery.paddingOf(context).bottom;
    return AppPage(
      canPop: true,
      title: package.name,
      body: ListView.builder(
        padding: EdgeInsets.fromLTRB(mobile ? 16 : 24, 4, mobile ? 16 : 24, bottom),
        itemCount: items.length,
        itemBuilder: (context, i) => Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 760),
            child: SizedBox(width: double.infinity, child: items[i](context)),
          ),
        ),
      ),
    );
  }
}
