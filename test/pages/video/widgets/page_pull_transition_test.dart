import 'package:PiliPlus/pages/video/widgets/video_header.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  for (final (ratio, normal) in [
    (16 / 9, 202.5),
    (4 / 3, 270.0),
    (9 / 16, 416.0),
  ]) {
    testWidgets(
      'pull and return keep the same player and move the detail panel, ratio=$ratio',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 640));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        const video = ValueKey('video');
        const detail = ValueKey('detail');
        final vertical = ratio < 16 / 9;
        final controller = ScrollController();
        addTearDown(controller.dispose);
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
                      controller: controller,
                      slivers: [
                        VideoHeader(
                          controller: controller,
                          ratio: ratio,
                          isVertical: vertical,
                          isFullScreen: fullscreen,
                          padding: const EdgeInsets.only(top: 24),
                          expansion: expansion,
                          callback: (min, max) =>
                              reported = vertical ? max : min,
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

        controller.jumpTo(40);
        await tester.pump();
        await frame(0, fullscreen: true);
        controller.jumpTo(0);
        await tester.pump();
        await frame(1);
        expect(controller.offset, 40);
        expect(tester.getSize(find.byKey(video)).height, 616);
        await frame(0);
        expect(tester.getSize(find.byKey(video)).height, normal - 40);
        expect(tester.element(find.byKey(video)), same(original));
      },
    );
  }
}
