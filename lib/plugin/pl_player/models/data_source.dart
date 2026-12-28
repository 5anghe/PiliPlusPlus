import 'package:PiliPlus/models_new/download/bili_download_entry_info.dart';
import 'package:PiliPlus/utils/path_utils.dart';
import 'package:PiliPlus/utils/video_utils.dart';
import 'package:path/path.dart' as path;

sealed class DataSource {
  final String videoSource;
  final String? audioSource;

  DataSource({
    required this.videoSource,
    required this.audioSource,
  });
}

class NetworkSource extends DataSource {
  final List<String> videoFallbackUrls;
  final List<String> audioFallbackUrls;
  final Future<NetworkSource?> Function()? refresh;
  final int? bitrate;

  NetworkSource({
    required super.videoSource,
    required super.audioSource,
    this.refresh,
    this.bitrate,
    Iterable<String> videoFallbackUrls = const [],
    Iterable<String> audioFallbackUrls = const [],
  }) : videoFallbackUrls = _fallbackUrls(videoSource, videoFallbackUrls),
       audioFallbackUrls = _fallbackUrls(audioSource, audioFallbackUrls);

  /// Each iterable belongs to one selected representation, never a DASH group.
  factory NetworkSource.fromPlayUrls({
    required Iterable<String> video,
    Iterable<String>? audio,
    Future<NetworkSource?> Function()? refresh,
    int? bitrate,
  }) => NetworkSource(
    videoSource: VideoUtils.getCdnUrl(video),
    audioSource: audio == null || audio.isEmpty
        ? ''
        : VideoUtils.getCdnUrl(audio, isAudio: true),
    refresh: refresh,
    bitrate: bitrate,
    videoFallbackUrls: video,
    audioFallbackUrls: audio ?? const [],
  );

  static List<String> _fallbackUrls(String? primary, Iterable<String> urls) {
    if (primary == null || urls.isEmpty) return const [];
    final selected = _httpUri(primary);
    if (selected == null) return const [];
    final seen = {selected};
    final alternatives = <String>[];
    final now = DateTime.now().millisecondsSinceEpoch ~/ 1000;
    for (final url in urls) {
      final uri = _httpUri(url);
      if (uri == null || (selected.isScheme('https') && uri.isScheme('http'))) {
        continue;
      }
      // Preserve the API's signed URL byte for byte, even with a custom CDN.
      if (seen.add(uri) && !_expired(uri, now)) alternatives.add(url);
    }
    return List.unmodifiable(alternatives);
  }

  static final _akamaiExpiry = RegExp(r'(?:^|~)exp=(\d+)(?:~|$)');

  static bool _expired(Uri uri, int now) {
    try {
      final query = uri.queryParameters;
      final deadline = int.tryParse(query['deadline'] ?? '');
      if (deadline != null && deadline <= now) return true;
      final exp = _akamaiExpiry.firstMatch(query['hdnts'] ?? '')?[1];
      final expiry = exp == null ? null : int.tryParse(exp);
      return expiry != null && expiry <= now;
    } on FormatException {
      // A malformed query must not block playback of the selected URL.
      return true;
    }
  }

  static final _unsafeChars = RegExp(r'[\x00-\x20\x7f\\]');

  static Uri? _httpUri(String url) {
    if (_unsafeChars.hasMatch(url)) return null;
    final uri = Uri.tryParse(url);
    if (uri == null ||
        !(uri.isScheme('https') || uri.isScheme('http')) ||
        uri.host.isEmpty ||
        uri.userInfo.isNotEmpty ||
        uri.hasFragment ||
        uri.port < 1 ||
        uri.port > 65535) {
      return null;
    }
    return uri;
  }
}

class FileSource extends DataSource {
  final String dir;
  final bool isMp4;

  static FileSource fromEntry(BiliDownloadEntryInfo entry) {
    final dir = entry.entryDirPath;
    final typeTag = entry.typeTag!;
    final isMp4 = entry.mediaType == 1;
    final videoSource = path.join(
      dir,
      typeTag,
      isMp4 ? PathUtils.videoNameType1 : PathUtils.videoNameType2,
    );
    final audioSource = entry.audioOnly || isMp4 || !entry.hasDashAudio
        ? null
        : path.join(dir, typeTag, PathUtils.audioNameType2);
    return ._(
      dir: dir,
      isMp4: isMp4,
      videoSource: videoSource,
      audioSource: audioSource,
    );
  }

  FileSource._({
    required this.dir,
    required this.isMp4,
    required super.videoSource,
    required super.audioSource,
  });
}
