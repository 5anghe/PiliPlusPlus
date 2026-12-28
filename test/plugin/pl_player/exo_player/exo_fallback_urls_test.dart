import 'package:PiliPlus/models/common/video/cdn_type.dart';
import 'package:PiliPlus/models/video/play/url.dart';
import 'package:PiliPlus/plugin/pl_player/exo_player/exo_player_controller.dart';
import 'package:PiliPlus/plugin/pl_player/models/data_source.dart';
import 'package:PiliPlus/utils/video_utils.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  final binding = TestWidgetsFlutterBinding.ensureInitialized();
  const cos = 'https://upos-sz-mirrorcos.bilivideo.com/upgcxcode';
  const akamai = 'https://upos-hz-mirrorakam.akamaized.net/upgcxcode';
  const video = '$cos/video.m4s?upsig=abc';
  const videoBackup = '$akamai/video.m4s?hdnts=a%3Db~x%2by';
  const audio = '$cos/audio.m4s?upsig=def';
  const audioBackup = '$akamai/audio.m4s?hdnts=c%3Dd';

  setUp(() {
    VideoUtils.cdnService = CDNService.baseUrl;
    VideoUtils.disableAudioCDN = false;
  });

  test('selected DASH tracks keep separate signed URLs and CDN settings', () {
    VideoUtils.cdnService = CDNService.akamai;
    VideoUtils.disableAudioCDN = true;
    final selectedVideo = VideoItem.fromJson({
      'id': 80,
      'codecs': 'avc1',
      'baseUrl': video,
      'backupUrl': [videoBackup, video, videoBackup],
    }, null);
    final selectedAudio = AudioItem.fromJson({
      'id': 30280,
      'base_url': audio,
      'backup_url': [audioBackup, audioBackup],
    });
    final source = NetworkSource.fromPlayUrls(
      video: selectedVideo.playUrls,
      audio: selectedAudio.playUrls,
    );
    expect(source.videoSource, videoBackup);
    expect(source.videoFallbackUrls, [video]);
    expect(source.audioSource, audio);
    expect(source.audioFallbackUrls, [audioBackup]);
  });

  test('a rewritten primary keeps the original API mirrors intact', () {
    VideoUtils.cdnService = CDNService.ali;
    final urls = [video, videoBackup, video];
    final source = NetworkSource.fromPlayUrls(video: urls);
    expect(source.videoSource, VideoUtils.getCdnUrl(urls));
    expect(source.videoFallbackUrls, [video, videoBackup]);
  });

  test('expired signatures are skipped without changing the primary', () {
    const selected = '$video&deadline=1';
    const valid = '$akamai/v.m4s?hdnts=exp%3D4102444800~hmac%3Da%2bb';
    final source = NetworkSource.fromPlayUrls(
      video: [
        selected,
        '$cos/v.m4s?deadline=1&upsig=abc',
        '$akamai/v.m4s?hdnts=exp%3D123~hmac%3Dabc',
        '$cos/v.m4s?deadline=%FF',
        valid,
      ],
      audio: const [],
    );
    expect(source.videoSource, selected);
    expect(source.videoFallbackUrls, [valid]);
    expect(source.audioSource, '');
    expect(source.audioFallbackUrls, isEmpty);
  });

  test('rejects unsafe alternatives and duplicate forms of the primary', () {
    final source = NetworkSource.fromPlayUrls(
      video: [
        video,
        video.replaceFirst('.com/', '.com:443/'),
        '',
        'file:///local',
        'https:///missing-host',
        '//relative/path',
        'https://user:password@example.com/video',
        'https://example.com:65536/video',
        'https://example.com/\nvideo',
        'http://example.com/downgrade',
        videoBackup,
        videoBackup,
      ],
    );
    expect(source.videoFallbackUrls, [videoBackup]);
  });

  test('direct sources keep only their own immutable HTTP alternatives', () {
    final urls = [video, videoBackup, 'file:///local', videoBackup];
    final source = NetworkSource(
      videoSource: video,
      audioSource: null,
      videoFallbackUrls: urls,
      audioFallbackUrls: const [audioBackup],
    );
    urls.clear();
    expect(source.videoFallbackUrls, [videoBackup]);
    expect(source.videoFallbackUrls.clear, throwsUnsupportedError);
    expect(source.audioFallbackUrls, isEmpty);
  });

  test('new representations and single durl do not inherit old backups', () {
    final urls = [video, videoBackup];
    final first = NetworkSource.fromPlayUrls(
      video: urls,
      audio: [audio, audioBackup],
    );
    urls[1] = '$cos/new.m4s';
    final next = NetworkSource.fromPlayUrls(video: urls);
    expect(first.videoFallbackUrls, [videoBackup]);
    expect(next.videoFallbackUrls, ['$cos/new.m4s']);
    expect(next.audioSource, '');
    expect(next.audioFallbackUrls, isEmpty);
    const backup = 'http://example.com/next.mp4';
    final durl = Durl(url: 'http://example.org/next.mp4', backupUrl: [backup]);
    final single = NetworkSource.fromPlayUrls(video: durl.playUrls);
    expect(single.videoFallbackUrls, [backup]);
    expect(single.audioFallbackUrls, isEmpty);
    final manual = NetworkSource(videoSource: video, audioSource: audio);
    expect(manual.videoFallbackUrls, isEmpty);
    expect(manual.audioFallbackUrls, isEmpty);
  });

  test('open sends only the fallback lists of this generation', () async {
    const methods = MethodChannel('com.example.piliplus/exo_player');
    const events = MethodChannel('com.example.piliplus/exo_player_events');
    final messenger = binding.defaultBinaryMessenger;
    final opens = <MethodCall>[];
    messenger
      ..setMockMethodCallHandler(methods, (call) async {
        if (call.method == 'open') opens.add(call);
        return call.method == 'create' ? 1 : null;
      })
      ..setMockMethodCallHandler(events, (_) async => null);
    addTearDown(() {
      messenger
        ..setMockMethodCallHandler(methods, null)
        ..setMockMethodCallHandler(events, null);
    });
    final player = await ExoPlayerController.create();
    addTearDown(player.dispose);
    await player.open(
      videoUrl: video,
      audioUrl: audio,
      videoFallbackUrls: const [videoBackup],
      audioFallbackUrls: const [audioBackup],
      headers: const {},
    );
    expect(opens.single.arguments['videoFallbackUrls'], [videoBackup]);
    expect(opens.single.arguments['audioFallbackUrls'], [audioBackup]);
    await player.open(
      videoUrl: audio,
      videoFallbackUrls: const [audioBackup],
      headers: const {},
    );
    expect(opens.last.arguments['videoFallbackUrls'], [audioBackup]);
    expect(opens.last.arguments, isNot(contains('audioFallbackUrls')));
    await player.open(videoUrl: '/local.mp4', headers: const {});
    expect(opens.last.arguments, isNot(contains('videoFallbackUrls')));
    expect(opens.last.arguments, isNot(contains('audioFallbackUrls')));
  });
}
