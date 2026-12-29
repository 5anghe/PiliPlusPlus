import 'package:PiliPlus/plugin/pl_player/exo_player/exo_player_controller.dart';
import 'package:PiliPlus/plugin/pl_player/exo_player/exo_player_view.dart';
import 'package:PiliPlus/plugin/pl_player/models/video_fit_type.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  final binding = TestWidgetsFlutterBinding.ensureInitialized();
  const methods = MethodChannel('com.example.piliplus/exo_player');
  const events = MethodChannel('com.example.piliplus/exo_player_events');
  const codec = StandardMethodCodec();

  setUp(() {
    final messenger = binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(methods, (call) async {
      return call.method == 'create' ? 1 : null;
    });
    messenger.setMockMethodCallHandler(events, (_) async => null);
  });

  tearDown(() {
    final messenger = binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(methods, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  Future<void> emit(
    ExoPlayerController player,
    Map<String, Object?> state, {
    bool accepted = true,
  }) async {
    final nextEvent = accepted ? player.events.first : null;
    binding.channelBuffers.push(
      events.name,
      codec.encodeSuccessEnvelope({'id': player.id, ...state}),
      (_) {},
    );
    if (nextEvent != null) {
      await nextEvent;
    } else {
      await Future<void>.delayed(Duration.zero);
    }
  }

  test(
    'a new source needs its own ready state before automatic skips',
    () async {
      final player = await ExoPlayerController.create();
      addTearDown(player.dispose);
      await emit(player, {'generation': 0, 'ready': true, 'positionMs': 30000});
      expect(player.isCurrentMediaReady, isTrue);

      await player.open(videoUrl: 'https://example.com/new.mp4', headers: {});
      expect(player.isCurrentMediaReady, isFalse);
      await emit(player, {
        'generation': 0,
        'ready': true,
        'positionMs': 31000,
      }, accepted: false);
      expect(player.isCurrentMediaReady, isFalse);

      // Native open may clear subtitles before prepare emits the new state.
      await emit(player, {'generation': 1, 'type': 'subtitle', 'subtitle': ''});
      expect(player.isCurrentMediaReady, isFalse);
      await emit(player, {'generation': 1, 'ready': false, 'positionMs': 0});
      expect(player.isCurrentMediaReady, isFalse);
      await emit(player, {'generation': 1, 'ready': true, 'positionMs': 0});
      expect(player.isCurrentMediaReady, isTrue);
    },
    timeout: const Timeout(Duration(seconds: 30)),
  );

  testWidgets('buffering preserves the rendered texture until a new open', (
    tester,
  ) async {
    final player = await ExoPlayerController.create();
    addTearDown(player.dispose);
    await player.open(videoUrl: 'https://example.com/a.mp4', headers: {});
    await tester.pumpWidget(
      ExoPlayerView(
        controller: player,
        fit: VideoFitType.contain,
        flipX: false,
        flipY: false,
      ),
    );
    final texture = find.byType(Texture);
    final element = tester.element(texture);

    Future<void> check(Map<String, Object?> event, Size size) async {
      await emit(player, event);
      await tester.pump();
      expect(tester.element(texture), same(element));
      expect(tester.widget<Texture>(texture).textureId, player.textureId);
      expect(tester.getSize(texture), size);
    }

    const fallback = Size(16, 9);
    const landscape = Size(1440, 1080);
    await check({'generation': 1, 'width': 0, 'height': 0}, fallback);
    await check({
      'generation': 1,
      'width': 1440,
      'height': 1080,
      'ready': true,
      'playing': true,
      'playWhenReady': true,
      'firstVideoFrameRendered': true,
      'positionMs': 42000,
    }, landscape);
    for (var i = 0; i < 2; i++) {
      // An invalid native size callback produces no resize event.
      await check({
        'generation': 1,
        'ready': false,
        'playing': false,
        'buffering': true,
      }, landscape);
      await check({
        'generation': 1,
        'type': 'progress',
        'positionMs': 42000,
      }, landscape);
      expect(player.isCurrentMediaReady, isFalse);
      expect(player.state.firstVideoFrameRendered, isTrue);
      expect(player.playWhenReady, isTrue);
      expect(player.state.position, const Duration(seconds: 42));
      await check({
        'generation': 1,
        'ready': true,
        'playing': true,
        'buffering': false,
      }, landscape);
    }

    await player.open(videoUrl: 'https://example.com/b.mp4', headers: {});
    await check({
      'generation': 2,
      'width': 0,
      'height': 0,
      'firstVideoFrameRendered': false,
    }, fallback);
    expect(player.state.firstVideoFrameRendered, isFalse);
    await check({
      'generation': 2,
      'width': 1080,
      'height': 1920,
    }, const Size(1080, 1920));
  });

  test('buffering suspends readiness until a ready state resumes', () async {
    final player = await ExoPlayerController.create();
    addTearDown(player.dispose);
    await emit(player, {'generation': 0, 'ready': true});
    expect(player.isCurrentMediaReady, isTrue);
    await emit(player, {'generation': 0, 'ready': false, 'buffering': true});
    expect(player.isCurrentMediaReady, isFalse);
    await emit(player, {
      'generation': 0,
      'type': 'subtitle',
      'subtitle': 'pending',
    });
    expect(player.isCurrentMediaReady, isFalse);
    await emit(player, {'generation': 0, 'ready': true, 'buffering': false});
    expect(player.isCurrentMediaReady, isTrue);
  }, timeout: const Timeout(Duration(seconds: 30)));
  test(
    'subtitle loading errors preserve playback and clear after the event',
    () async {
      final player = await ExoPlayerController.create();
      addTearDown(player.dispose);
      await emit(player, {
        'generation': 0,
        'ready': true,
        'playing': true,
        'playWhenReady': true,
        'positionMs': 42000,
      });
      await emit(player, {
        'generation': 0,
        'type': 'subtitleError',
        'subtitleError': '字幕加载失败，请重新选择字幕',
      });
      expect(player.state.subtitleError, isNotNull);
      expect(player.state.failure, isNull);
      expect(player.state.playing, isTrue);
      expect(player.state.position, const Duration(seconds: 42));
      expect(player.isCurrentMediaReady, isTrue);
      await emit(player, {
        'generation': 0,
        'type': 'progress',
        'positionMs': 43000,
      });
      expect(player.state.subtitleError, isNull);
      expect(player.state.playing, isTrue);
    },
  );
}
