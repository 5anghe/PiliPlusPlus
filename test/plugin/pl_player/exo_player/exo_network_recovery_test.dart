import 'dart:async';

import 'package:PiliPlus/http/loading_state.dart';
import 'package:PiliPlus/models/common/video/base_quality.dart';
import 'package:PiliPlus/models/common/video/cdn_type.dart';
import 'package:PiliPlus/models/video/play/url.dart';
import 'package:PiliPlus/models_new/live/live_room_play_info/codec.dart';
import 'package:PiliPlus/models_new/live/live_room_play_info/url_info.dart';
import 'package:PiliPlus/plugin/pl_player/exo_player/exo_player_controller.dart';
import 'package:PiliPlus/plugin/pl_player/models/data_source.dart';
import 'package:PiliPlus/plugin/pl_player/models/playback_url_refresh.dart';
import 'package:PiliPlus/utils/video_utils.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  final binding = TestWidgetsFlutterBinding.ensureInitialized();
  const methods = MethodChannel('com.example.piliplus/exo_player');
  const events = MethodChannel('com.example.piliplus/exo_player_events');
  const codec = StandardMethodCodec();
  final messenger = binding.defaultBinaryMessenger;
  final calls = <MethodCall>[];

  setUp(() {
    calls.clear();
    messenger
      ..setMockMethodCallHandler(methods, (call) async {
        calls.add(call);
        return call.method == 'create' ? 1 : null;
      })
      ..setMockMethodCallHandler(events, (_) async => null);
  });
  tearDown(() {
    messenger
      ..setMockMethodCallHandler(methods, null)
      ..setMockMethodCallHandler(events, null);
  });

  Future<void> request(ExoPlayerController player) async {
    binding.channelBuffers.push(
      events.name,
      codec.encodeSuccessEnvelope({
        'id': player.id,
        'type': 'refreshUrls',
        'generation': 1,
        'token': 7,
      }),
      (_) {},
    );
    await Future<void>.delayed(Duration.zero);
  }

  test('refresh preserves the exact DASH representation and audio', () async {
    VideoUtils.cdnService = CDNService.baseUrl;
    VideoUtils.disableAudioCDN = false;
    final dash = Dash(
      video: [
        for (final codec in ['avc1', 'hev1'])
          VideoItem.fromJson({
            'id': 80,
            'codecs': codec,
            'baseUrl': 'https://cdn.example/$codec',
            'backupUrl': ['https://backup.example/$codec'],
          }, null),
      ],
      audio: [
        for (final id in [30216, 30280])
          AudioItem.fromJson({'id': id, 'baseUrl': 'https://cdn.example/$id'}),
      ],
    );
    final fetch = videoUrlRefresh(
      fetch: (quality) async {
        expect(quality, 80);
        return Success(PlayUrlModel(dash: dash));
      },
      quality: 80,
      codecs: 'hev1',
      audioId: 30280,
      dash: true,
    );
    final source = await fetch();
    expect(source?.videoSource, 'https://cdn.example/hev1');
    expect(source?.audioSource, 'https://cdn.example/30280');
    expect(source?.videoFallbackUrls, ['https://backup.example/hev1']);
    final audio = dash.audio!.removeLast();
    expect(await fetch(), isNull);
    dash.audio!.add(audio);
    dash.video!.removeLast();
    expect(await fetch(), isNull);
  });

  test(
    'progressive refresh accepts only one file of the same quality',
    () async {
      VideoUtils.cdnService = CDNService.baseUrl;
      final result = PlayUrlModel(quality: 80)
        ..durl = [Durl(url: 'https://cdn.example/movie.mp4')];
      final refresh = videoUrlRefresh(
        fetch: (_) async => Success(result),
        quality: 80,
        codecs: null,
        audioId: null,
        dash: false,
      );
      expect((await refresh())?.videoSource, 'https://cdn.example/movie.mp4');
      result.quality = 64;
      expect(await refresh(), isNull);
      result.quality = 80;
      result.durl!.add(Durl(url: 'https://cdn.example/part2.mp4'));
      expect(await refresh(), isNull);
    },
  );

  test('live fallback keeps each host paired with its own signed suffix', () {
    VideoUtils.liveCdnUrl = null;
    final item = CodecItem(
      currentQn: const LiveQuality(80, 'test'),
      acceptQn: const [],
      baseUrl: '/live.flv',
      urlInfo: [
        UrlInfo(host: 'https://a.example', extra: '?sig=first'),
        UrlInfo(host: 'https://b.example', extra: '?sig=second'),
      ],
    );
    final source = liveSource(item, 1);
    expect(source.videoSource, 'https://b.example/live.flv?sig=second');
    expect(source.videoFallbackUrls, ['https://a.example/live.flv?sig=first']);
    expect(source.audioSource, isNull);
  });
  test('refresh returns matching token without reopening the player', () async {
    final player = await ExoPlayerController.create();
    addTearDown(player.dispose);
    await player.open(
      videoUrl: 'https://old/v',
      headers: {},
      bitrate: 750000,
      refreshSource: () async => NetworkSource(
        videoSource: 'https://new/v',
        audioSource: 'https://new/a',
        videoFallbackUrls: ['https://backup/v'],
      ),
    );
    expect(calls.last.arguments['bitrate'], 750000);
    await request(player);
    expect(calls.map((c) => c.method), [
      'create',
      'open',
      'resolvePlaybackUrls',
    ]);
    expect(calls.last.arguments, {
      'id': player.id,
      'generation': 1,
      'token': 7,
      'videoUrl': 'https://new/v',
      'audioUrl': 'https://new/a',
      'videoFallbackUrls': ['https://backup/v'],
      'audioFallbackUrls': <String>[],
    });
    expect(player.playWhenReady, isFalse);
  });

  for (final dispose in [false, true]) {
    test(
      'discard a late result after ${dispose ? "release" : "open"}',
      () async {
        final player = await ExoPlayerController.create();
        final result = Completer<NetworkSource?>();
        await player.open(
          videoUrl: 'https://old/v',
          headers: {},
          refreshSource: () => result.future,
        );
        await request(player);
        if (dispose) {
          await player.dispose();
        } else {
          await player.open(videoUrl: 'https://next/v', headers: {});
          addTearDown(player.dispose);
        }
        result.complete(
          NetworkSource(videoSource: 'https://stale/v', audioSource: null),
        );
        await Future<void>.delayed(Duration.zero);
        expect(calls.any((c) => c.method == 'resolvePlaybackUrls'), isFalse);
      },
    );
  }

  test(
    'missing refresh URL completes the native request with no URL',
    () async {
      final player = await ExoPlayerController.create();
      addTearDown(player.dispose);
      await player.open(
        videoUrl: 'https://old/v',
        headers: {},
        refreshSource: () async => null,
      );
      await request(player);
      expect(calls.last.method, 'resolvePlaybackUrls');
      expect(calls.last.arguments, {
        'id': player.id,
        'generation': 1,
        'token': 7,
      });
    },
  );
}
