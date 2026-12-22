import 'package:PiliPlus/pages/video/widgets/video_header.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  for (final vertical in [false, true]) {
    testWidgets(
      'pull and return keep the same player and move the detail panel, vertical=$vertical',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 640));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        const video = ValueKey('video');
        const detail = ValueKey('detail');
        final normal = vertical ? 416.0 : 202.5;
        double? reported;
        Future<void> frame(double expansion, {bool fullscreen = false}) =>
            tester.pumpWidget(
              Directionality(
                textDirection: TextDirection.ltr,
                child: Align(
                  alignment: Alignment.topLeft,
                  child: SizedBox(
                    width: 360,
                    height: 616,
                    child: CustomScrollView(
                      slivers: [
                        VideoHeader(
                          isVertical: vertical,
                          isFullScreen: fullscreen,
                          padding: const EdgeInsets.only(top: 24),
                          expansion: expansion,
                          callback: (height, _, _) => reported = height,
                          child: const SizedBox.expand(key: video),
                        ),
                        const SliverToBoxAdapter(
                          child: SizedBox(key: detail, height: 500),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            );
        await frame(0);
        final original = tester.element(find.byKey(video));
        for (final (progress, full) in [
          (0.0, false),
          (0.25, false),
          (1.0, false),
          (0.0, true),
          (0.75, false),
          (0.0, false),
        ]) {
          await frame(progress, fullscreen: full);
          final extent = full ? 616.0 : normal + (616 - normal) * progress;
          expect(reported, normal);
          expect(tester.element(find.byKey(video)), same(original));
          expect(
            tester.getSize(find.byKey(video)).height,
            closeTo(extent, 0.01),
          );
          expect(
            tester.getTopLeft(find.byKey(detail, skipOffstage: false)).dy,
            closeTo(extent, 0.01),
          );
          expect(tester.takeException(), isNull);
        }
      },
    );
  }
}
