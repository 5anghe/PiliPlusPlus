import 'package:PiliPlus/plugin/pl_player/controller.dart';
import 'package:PiliPlus/plugin/pl_player/models/play_status.dart';
import 'package:PiliPlus/services/in_app_mini_player_service.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:get/get.dart';

class _Player extends Fake implements PlPlayerController {
  int retains = 0;
  final releases = <bool>[];
  final listeners = <ValueChanged<PlayerStatus>>{};

  @override
  PlayerStatus playerStatus = .playing;
  @override
  Duration get currentDuration => const Duration(minutes: 4);
  @override
  Duration get currentPosition => const Duration(seconds: 59);
  @override
  bool get isCompleted => playerStatus.isCompleted;

  @override
  bool retainForInAppMiniPlayer() {
    retains++;
    return true;
  }

  @override
  void releaseFromInAppMiniPlayer({required bool restoredToVideoPage}) {
    releases.add(restoredToVideoPage);
  }

  @override
  void addStatusLister(ValueChanged<PlayerStatus> listener) {
    listeners.add(listener);
  }

  @override
  void removeStatusLister(ValueChanged<PlayerStatus> listener) {
    listeners.remove(listener);
  }
}

void main() {
  final service = InAppMiniPlayerService.instance;
  tearDown(service.dismiss);

  test('switching sources releases only the old mini player', () async {
    final first = _Player();
    final second = _Player();
    service.show(player: first, routeArguments: {'cid': 1});
    final stale = service.value!;
    service.show(player: first, routeArguments: {'cid': 2});
    expect(first.retains, 1);
    expect(service.value!.routeArguments['cid'], 2);
    first.playerStatus = .completed;
    first.listeners.single(.completed);
    service.show(player: second, routeArguments: {'cid': 3});
    service.markActive(stale);
    await Future<void>.delayed(Duration.zero);
    expect(first.releases, [false]);
    expect(first.listeners, isEmpty);
    expect(service.owns(second), isTrue);
    expect(service.value!.phase, InAppMiniPlayerPhase.entering);
    service.dismiss();
    service.dismiss();
    expect(second.releases, [false]);
  });

  for (final pageFirst in [true, false]) {
    testWidgets(
      'handoff waits for both page and animation, pageFirst=$pageFirst',
      (tester) async {
        final player = _Player();
        final arguments = <String, dynamic>{'cid': 42, 'progress': 1000};
        Map<dynamic, dynamic>? received;
        await tester.pumpWidget(
          GetMaterialApp(
            home: const SizedBox(),
            getPages: [
              GetPage(
                name: '/videoV',
                page: () {
                  received = Get.arguments;
                  return const SizedBox();
                },
              ),
            ],
          ),
        );
        service.show(player: player, routeArguments: arguments);
        service.markActive(service.value!);
        service.restore();
        await tester.pumpAndSettle();
        expect(received!['cid'], 42);
        expect(received!['progress'], 59000);
        expect(arguments['progress'], 1000);
        expect(service.canRestore(player, received!), isTrue);
        expect(service.canRestore(_Player(), received!), isFalse);
        final session = service.value!;
        var ready = 0;
        void attach() => service.attachRestorePage(
          player: player,
          destinationRect: const Rect.fromLTWH(0, 24, 360, 202.5),
          onCompleted: () => ready++,
        );
        void finish() => service.completeRestoreAnimation(session);
        (pageFirst ? attach : finish)();
        expect(ready, 0);
        expect(player.releases, isEmpty);
        (pageFirst ? finish : attach)();
        finish();
        expect(ready, 1);
        expect(service.value, isNull);
        expect(player.retains, 1);
        expect(player.releases, [true]);
        await tester.pumpWidget(const SizedBox());
        Get.reset();
      },
    );
  }
}
