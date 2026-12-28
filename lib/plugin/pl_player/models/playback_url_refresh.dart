import 'package:PiliPlus/http/live.dart';
import 'package:PiliPlus/http/loading_state.dart';
import 'package:PiliPlus/models/video/play/url.dart';
import 'package:PiliPlus/models_new/live/live_room_play_info/codec.dart';
import 'package:PiliPlus/models_new/live/live_room_play_info/stream.dart';
import 'package:PiliPlus/plugin/pl_player/models/data_source.dart';
import 'package:PiliPlus/utils/video_utils.dart';

/// Snapshot the selected representation. This may run after the page has handed
/// its session to the mini player, so never reinitialize or update the page here.
Future<NetworkSource?> Function() videoUrlRefresh({
  required Future<LoadingState<PlayUrlModel>> Function(int) fetch,
  required int quality,
  required String? codecs,
  required int? audioId,
  required bool dash,
}) => () async {
  final result = await fetch(quality);
  if (result case Success(:final response)) {
    if (!dash) {
      final files = response.durl;
      if (files == null ||
          files.length != 1 ||
          files.single.playUrls.isEmpty ||
          response.quality != quality) {
        return null;
      }
      return NetworkSource.fromPlayUrls(video: files.single.playUrls);
    }
    final video = response.dash?.video
        ?.where((v) => v.id == quality && v.codecs == codecs)
        .firstOrNull;
    if (video == null || video.playUrls.isEmpty) return null;
    final audio = audioId == null
        ? null
        : response.dash?.audio?.where((a) => a.id == audioId).firstOrNull;
    if (audioId != null && (audio == null || audio.playUrls.isEmpty)) {
      return null;
    }
    return NetworkSource.fromPlayUrls(
      video: video.playUrls,
      audio: audio?.playUrls,
    );
  }
  return null;
};

NetworkSource liveSource(
  CodecItem item,
  int index, {
  Future<NetworkSource?> Function()? refresh,
}) {
  final url = VideoUtils.getLiveCdnUrl(item, index: index);
  return NetworkSource(
    refresh: refresh,
    videoSource: url,
    audioSource: null,
    videoFallbackUrls: [
      for (final (i, _) in item.urlInfo.indexed)
        VideoUtils.getLiveCdnUrl(item, index: i),
    ],
  );
}

Future<NetworkSource?> Function() liveUrlRefresh({
  required int roomId,
  required bool onlyAudio,
  required Stream stream,
  required int formatIndex,
  required CodecItem item,
  required int index,
}) {
  final format =
      stream.format.elementAtOrNull(formatIndex) ?? stream.format.first;
  return () async {
    final result = await LiveHttp.liveRoomInfo(
      roomId: roomId,
      qn: item.currentQn.code,
      onlyAudio: onlyAudio,
    );
    if (result case Success(:final response) when response.liveStatus == 1) {
      final streams = response.playurlInfo?.playurl?.stream;
      if (streams == null) return null;
      for (final fresh in streams) {
        if (fresh.protocolName != stream.protocolName) continue;
        for (final f in fresh.format) {
          if (f.formatName != format.formatName) continue;
          for (final c in f.codec) {
            if (c.codecName == item.codecName &&
                c.currentQn.code == item.currentQn.code &&
                c.urlInfo.isNotEmpty) {
              return liveSource(c, index);
            }
          }
        }
      }
    }
    return null;
  };
}
