import 'package:PiliPlus/common/widgets/refresh_layout.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  testWidgets('refresh indicator mounts and unmounts with valid semantics', (
    tester,
  ) async {
    const indicatorKey = ValueKey('indicator');
    Widget layout(bool visible) => Directionality(
      textDirection: TextDirection.ltr,
      child: RefreshLayout(
        indicator: visible
            ? Semantics(
                key: indicatorKey,
                label: 'refresh indicator',
                child: const SizedBox.expand(),
              )
            : null,
        body: const SizedBox.expand(),
      ),
    );
    await tester.pumpWidget(layout(false));
    expect(find.byKey(indicatorKey), findsNothing);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(layout(true));
    expect(tester.getSize(find.byKey(indicatorKey)), const Size.square(49));
    expect(find.bySemanticsLabel('refresh indicator'), findsOneWidget);
    await tester.pumpWidget(layout(false));
    expect(find.byKey(indicatorKey), findsNothing);
    expect(tester.takeException(), isNull);
  });
}
