import 'dart:async';
import 'dart:io' show Platform;

import 'package:PiliPlus/models/common/audio_normalization.dart';
import 'package:PiliPlus/models/video/play/url.dart' as http_model show Volume;
import 'package:PiliPlus/pages/audio/exo_audio_event_tracker.dart';
import 'package:PiliPlus/pages/sponsor_block/block_mixin.dart';
import 'package:PiliPlus/pages/video/controller.dart';
import 'package:PiliPlus/plugin/pl_player/backends/mpv/mpv_volume_limiter.dart';
import 'package:PiliPlus/plugin/pl_player/controller.dart';
import 'package:PiliPlus/plugin/pl_player/exo_player/exo_player_controller.dart';
import 'package:PiliPlus/plugin/pl_player/models/audio_normalization_filter.dart';
import 'package:PiliPlus/plugin/pl_player/models/player_media_track.dart';
import 'package:PiliPlus/plugin/pl_player/models/play_repeat.dart';
import 'package:PiliPlus/plugin/pl_player/models/play_status.dart';
import 'package:PiliPlus/services/service_locator.dart';
import 'package:PiliPlus/services/audio_session.dart';
import 'package:PiliPlus/services/shutdown_timer_service.dart';
import 'package:PiliPlus/utils/extension/num_ext.dart';
import 'package:PiliPlus/utils/extension/string_ext.dart';
import 'package:PiliPlus/utils/platform_utils.dart';
import 'package:PiliPlus/utils/storage.dart';
import 'package:PiliPlus/utils/storage_key.dart';
import 'package:PiliPlus/utils/storage_pref.dart';
import 'package:PiliPlus/utils/utils.dart';
import 'package:PiliPlus/utils/video_utils.dart' show playerHeaders;
import 'package:flutter_smart_dialog/flutter_smart_dialog.dart';
import 'package:get/get.dart';
import 'package:material_ui/material_ui.dart';
import 'package:media_kit/media_kit.dart';

mixin BaseAudioController<T>
    on
        GetxController,
        TickerProvider,
        BlockConfigMixin,
        BlockMixin,
        AudioNormalizationMixin {
  int? index;
  List<T>? playlist;
  final audioItem = Rxn<T>();

  Duration? start;
  VideoDetailController? videoDetailController;
  bool _hasInit = false;
  Player? _player;
  ExoPlayerController? _exoPlayer;
  StreamSubscription<ExoPlayerEvent>? _exoSubscription;
  ExoAudioEventTracker? _exoEventTracker;
  String? _lastExoFailure;
  int? _exoGeneration;
  bool _isDisposed = false;

  late final bool useExoPlayer = Platform.isAndroid && Pref.useExoPlayer;
  bool get playerReady => useExoPlayer ? _exoPlayer != null : _player != null;
  bool _openingMedia = false;

  List<PlayerInfoEntry> get playerInfoEntries {
    if (useExoPlayer) {
      final state = _exoPlayer?.state;
      if (state == null) return const [];
      final audio = state.tracks
          .where(
            (track) =>
                track.type == PlayerMediaTrackType.audio && track.selected,
          )
          .firstOrNull;
      return [
        const PlayerInfoEntry('Backend', 'Media3 ExoPlayer'),
        PlayerInfoEntry('Media', state.mediaDescription ?? 'N/A'),
        PlayerInfoEntry('AudioTrack', audio?.details ?? 'disabled'),
        PlayerInfoEntry(
          'PlaybackConfig',
          state.playbackConfiguration ?? 'N/A',
        ),
        PlayerInfoEntry('rate', state.speed.toString()),
        PlayerInfoEntry('Volume', (state.volume * 100).toStringAsFixed(0)),
        PlayerInfoEntry('AudioDecoder', state.audioDecoder ?? 'N/A'),
      ];
    }
    final player = _player;
    if (player == null) return const [];
    final state = player.state;
    return [
      const PlayerInfoEntry('Backend', 'MPV'),
      PlayerInfoEntry('Resolution', '${state.width}x${state.height}'),
      PlayerInfoEntry('VideoParams', state.videoParams.toString()),
      PlayerInfoEntry('AudioParams', state.audioParams.toString()),
      PlayerInfoEntry('Media', state.playlist.toString()),
      PlayerInfoEntry('AudioTrack', state.track.audio.toString()),
      PlayerInfoEntry('VideoTrack', state.track.video.toString()),
      PlayerInfoEntry('SubtitleTrack', state.track.subtitle.toString()),
      PlayerInfoEntry('rate', state.rate.toString()),
      PlayerInfoEntry('Volume', player.getProperty('volume').subLength(3)),
      PlayerInfoEntry('hwdec', player.getProperty('hwdec-current')),
    ];
  }

  String get playerOutputVolumePercent => useExoPlayer
      ? ((_exoPlayer?.state.volume ?? Pref.playerVolume / 100) * 100)
            .toStringAsFixed(0)
      : _player?.getProperty('volume').subLength(3) ??
            Pref.playerVolume.toStringAsFixed(0);

  Future<void> applyPlayerVolumePreference(double volume) async {
    await _applyPlayerOutputVolume(volume);
  }

  late bool isDragging = false;
  final RxInt position = RxInt(0);
  final RxInt duration = RxInt(0);

  late final AnimationController animController;

  List<StreamSubscription>? _subscriptions;

  late double speed = 1.0;

  void setSpeed(double value) {
    if (!playerReady || _isDisposed) return;
    speed = value;
    if (useExoPlayer) {
      unawaited(_exoPlayer?.setPlaybackSpeed(value));
    } else {
      unawaited(_player?.setRate(value));
    }
    updatePlaybackState();
  }

  late final Rx<PlayRepeat> playMode = Pref.audioPlayMode.obs;

  double? _lastVolume;
  double _audioFocusGain = 1;
  final _mpvVolumeLimiter = MpvVolumeLimiter();
  late final RxDouble desktopVolume = RxDouble(Pref.desktopVolume);
  late final AudioSessionPlayerCallbacks _audioSessionCallbacks;
  final Set<ValueChanged<Duration>> _blockPositionListeners = {};
  final Set<ValueChanged<bool>> _blockPlayingListeners = {};

  Timer? _statusTimer;

  void _startStatusTimer() {
    _statusTimer?.cancel();
    _statusTimer = Timer(
      const Duration(milliseconds: 500),
      updatePlaybackState,
    );
  }

  void _stopStatusTimer() {
    _statusTimer?.cancel();
    _statusTimer = null;
  }

  void toggleVolume() {
    if (_lastVolume == null) {
      _lastVolume = desktopVolume.value;
      setVolume(0, clearLastVolme: false);
    } else {
      setVolume(_lastVolume!);
    }
  }

  void setVolume(double volume, {bool clearLastVolme = true}) {
    if (clearLastVolme) {
      _lastVolume = null;
    }
    desktopVolume.value = volume;
    unawaited(_applyPlayerOutputVolume(volume * 100));
  }

  void syncVolume([_]) {
    final volume = desktopVolume.value;
    final syncVideoVolume = PlPlayerController.syncDesktopVolumeIfExists(
      volume,
    );
    if (syncVideoVolume != null) {
      unawaited(syncVideoVolume);
    }
    GStorage.setting.put(SettingBoxKey.desktopVolume, volume.toPrecision(3));
  }

  @override
  void onInit() {
    super.onInit();
    final args = Get.arguments;
    start = args['start'];
    if (args['heroTag'] case String heroTag) {
      try {
        videoDetailController = Get.find<VideoDetailController>(tag: heroTag);
      } catch (_) {}
    }

    animController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 200),
    );
    videoPlayerServiceHandler?.registerStandalonePlayer(
      hashCode.toString(),
      onPlay: onPlay,
      onPause: onPause,
      onSeek: onSeek,
      onSkipToNext: playNext,
      onSkipToPrevious: playPrev,
      hasEpisodes: () => (playlist?.length ?? 0) > 1,
    );
    _audioSessionCallbacks = AudioSessionPlayerCallbacks(
      isPlaying: isPlaying,
      play: onPlay,
      pause: onPause,
      setGain: _setAudioFocusGain,
    );
    audioSessionHandler?.registerStandalonePlayer(_audioSessionCallbacks);

    if (shutdownTimerService.isActive) {
      shutdownTimerService
        ..onPause = onPause
        ..isPlaying = isPlaying;
    }
  }

  bool isPlaying() {
    return useExoPlayer
        ? _exoPlayer?.state.playing ?? false
        : _player?.state.playing ?? false;
  }

  Future<void> onPlay() async {
    if (!playerReady || _isDisposed) return;
    final hasAudioFocus = await audioSessionHandler?.setActive(true) ?? true;
    if (!hasAudioFocus || _isDisposed || !playerReady) return;
    try {
      if (useExoPlayer) {
        final player = _exoPlayer!;
        if (player.state.completed) {
          await player.seek(Duration.zero);
        }
        await player.play();
      } else {
        await _player?.play();
      }
    } catch (_) {
      await audioSessionHandler?.setActive(false);
      rethrow;
    }
  }

  Future<void> onPause({bool isInterrupt = false}) async {
    if (useExoPlayer) {
      await _exoPlayer?.pause();
    } else {
      await _player?.pause();
    }
    if (!isInterrupt) {
      await audioSessionHandler?.setActive(false);
    }
  }

  @override
  Future<void> onSeek(Duration duration) async {
    if (!playerReady || _isDisposed) return;
    updatePlaybackState(position: duration);
    try {
      if (useExoPlayer) {
        await _exoPlayer?.seek(duration);
      } else {
        await _player?.seek(duration);
      }
    } catch (_) {
      updatePlaybackState();
      rethrow;
    }
  }

  Future<void> playOrPause() {
    return isPlaying() ? onPause() : onPlay();
  }

  void didChangeDependencies(BuildContext context) {}
  bool playPrev();
  bool playNext();
  void playIndex(int index);
  void updateCurrItem(T item) {
    audioItem.value = item;
  }

  String? _lastUnsupportedExoAudioNormalization;

  Map<String, Object>? _resolveExoAudioNormalization(
    http_model.Volume? volume,
  ) {
    if (!enableAudioNormalization) return null;
    final resolution = resolveExoAudioNormalization(
      config: Pref.audioNormalization,
      fallbackConfig: Pref.fallbackNormalization,
      volume: volume,
    );
    switch (resolution) {
      case ExoAudioNormalizationConfiguration():
        _lastUnsupportedExoAudioNormalization = null;
        return resolution.toMap();
      case ExoAudioDynamicNormalizationConfiguration():
        _lastUnsupportedExoAudioNormalization = null;
        return resolution.toMap();
      case UnsupportedExoAudioNormalization(
        :final filter,
        :final unsupportedStage,
      ):
        if (_lastUnsupportedExoAudioNormalization != filter) {
          _lastUnsupportedExoAudioNormalization = filter;
          SmartDialog.showToast(
            '音量均衡滤镜「${unsupportedStage ?? filter}」尚未适配 ExoPlayer，已保持原始音频',
          );
        }
        return null;
      case null:
        _lastUnsupportedExoAudioNormalization = null;
        return null;
    }
  }

  int _openRevision = 0;
  Future<void>? _initializing;

  Future<void> onOpenMedia(
    String url, {
    bool grpc = true,
    http_model.Volume? volume,
  }) async {
    if (_isDisposed) return;
    final revision = ++_openRevision;
    final (ua, referer) = playerHeaders(grpc);
    try {
      await _openMedia(
        url,
        revision: revision,
        ua: ua,
        referer: referer,
        volume: volume,
      );
    } catch (error, stackTrace) {
      if (revision != _openRevision) return;
      if (_isDisposed) return;
      _playerStatus = .paused;
      _playerBuffering = false;
      _stopStatusTimer();
      animController.reverse();
      updatePlaybackState(debugLabel: 'onAudioOpenFailed');
      for (final listener in _blockPlayingListeners) {
        listener(false);
      }
      SmartDialog.showToast('音频播放失败');
      Utils.reportError(
        'Standalone audio open failed: $error',
        stackTrace,
      );
    }
  }

  Future<void> _openMedia(
    String url, {
    required int revision,
    required String ua,
    String? referer,
    http_model.Volume? volume,
  }) async {
    await (_initializing ??= _initPlayerIfNeeded().whenComplete(
      () => _initializing = null,
    ));
    if (revision != _openRevision) return;
    if (!playerReady || _isDisposed) return;
    final hasAudioFocus = await audioSessionHandler?.setActive(true) ?? true;
    if (!hasAudioFocus || _isDisposed || !playerReady) return;
    if (revision != _openRevision) return;
    _stopStatusTimer();
    _openingMedia = true;
    try {
      if (useExoPlayer) {
        final player = _exoPlayer!;
        _lastExoFailure = null;
        // Advance before open so already queued events from the old source
        // cannot update notifications or run completion/focus side effects.
        _exoGeneration = (_exoGeneration ?? player.state.generation) + 1;
        _exoEventTracker?.dispose();
        _exoEventTracker = ExoAudioEventTracker();
        _playerStatus = .paused;
        _playerBuffering = false;
        await player.open(
          videoUrl: url,
          headers: {
            'User-Agent': ua,
            'Referer': ?referer,
          },
          position: start ?? Duration.zero,
          playWhenReady: true,
          audioNormalization: _resolveExoAudioNormalization(volume),
        );
      } else {
        final player = _player!;
        if (!isFileSource) {
          player.setMediaHeader(
            userAgent: ua,
            // mpv cannot clear referer option
            headers: {'Referer': ?referer},
          );
        }
        await player.open(
          Media(url, start: start, extras: audioFilterExtras(volume)),
          play: false,
        );
        if (revision == _openRevision && !_isDisposed) await onPlay();
      }
    } catch (_) {
      if (revision == _openRevision) {
        await audioSessionHandler?.setActive(false);
      }
      rethrow;
    } finally {
      if (revision == _openRevision) _openingMedia = false;
    }
    if (revision != _openRevision) return;
    start = null;
    if (!_isDisposed && !isFileSource) await initSkip();
  }

  PlayerStatus _playerStatus = .paused;
  bool _playerBuffering = false;
  void updatePlaybackState({Duration? position, String? debugLabel}) {
    if (_isDisposed) return;
    final handler = videoPlayerServiceHandler;
    if (handler == null ||
        !handler.isCurrentStandalonePlayer(hashCode.toString())) {
      return;
    }
    final currentPosition =
        (useExoPlayer ? _exoPlayer?.state.position : _player?.state.position) ??
        Duration(seconds: this.position.value);
    handler.onUpdateState(
      _playerStatus,
      _playerBuffering,
      false,
      position: position ?? currentPosition,
      speed: speed,
      debugLabel: debugLabel,
    );
  }

  Future<void> _initPlayerIfNeeded() async {
    if (_hasInit) return;

    assert(_player == null, _subscriptions = null);
    if (useExoPlayer) {
      try {
        final targetBuffer = Pref.bufferSize * 0x200000;
        final targetBufferBytes = targetBuffer.isFinite && targetBuffer > 0
            ? targetBuffer.round().clamp(64 * 1024, 0x7fffffff)
            : 4 * 1024 * 1024;
        final bufferDuration = Pref.bufferSec * Duration.millisecondsPerSecond;
        final bufferDurationMs = bufferDuration.isFinite && bufferDuration > 0
            ? bufferDuration.round().clamp(500, 0x7fffffff)
            : 16000;
        final player = await ExoPlayerController.create(
          enableHardwareDecoding: Pref.enableHA,
          targetBufferBytes: targetBufferBytes,
          bufferDurationMs: bufferDurationMs,
        );
        if (isClosed || _isDisposed) {
          await player.dispose();
          return;
        }
        _exoPlayer = player;
        _exoEventTracker = ExoAudioEventTracker();
        _exoSubscription = player.events.listen(_handleExoEvent);
        await player.setPlaybackSpeed(speed);
        await _applyPlayerOutputVolume(Pref.playerVolume);
        _hasInit = true;
      } catch (_) {
        await _exoSubscription?.cancel();
        _exoSubscription = null;
        await _exoPlayer?.dispose();
        _exoPlayer = null;
        rethrow;
      }
      return;
    }
    _player = await Player.create(
      configuration: PlayerConfiguration(
        options: {
          if (Platform.isAndroid) 'ao': Pref.audioOutput,
          ...Pref.initBuffer(),
        },
      ),
    );
    if (isClosed) {
      _player!.dispose();
      _player = null;
      return;
    }
    // >100% 的音量走 af 增益+限幅，避免直接放大 mpv volume 导致削波
    await _mpvVolumeLimiter.setVolumeCapped(
      _player,
      PlatformUtils.isDesktop ? desktopVolume.value : Pref.playerVolume / 100,
    );
    _hasInit = true;
    final stream = _player!.stream;
    _subscriptions = [
      stream.position.listen((position) {
        if (isDragging) return;
        final seconds = position.inSeconds;
        if (seconds != this.position.value) {
          if (_statusTimer?.isActive != true) {
            updatePlaybackState(position: position);
          }
          this.position.value = seconds;
          videoDetailController?.playedTime = position;
        }
        for (final listener in _blockPositionListeners) {
          listener(position);
        }
      }),
      stream.duration.listen((duration) {
        this.duration.value = duration.inSeconds;
      }),
      stream.playing.listen((playing) {
        if (playing) {
          animController.forward();
          _playerStatus = .playing;
          _stopStatusTimer();
          updatePlaybackState();
        } else {
          animController.reverse();
          _playerStatus = .paused;
          _startStatusTimer();
        }
        for (final listener in _blockPlayingListeners) {
          listener(playing);
        }
      }),
      stream.buffering.listen((bool buffering) {
        _playerBuffering = buffering;
        if (!_playerStatus.isCompleted) {
          _stopStatusTimer();
          updatePlaybackState();
        }
      }),
      stream.completed.listen((completed) {
        if (completed) {
          _handlePlaybackCompleted(_player!.state.duration);
        }
      }),
    ];
  }

  void _handleExoEvent(ExoPlayerEvent event) {
    if (_isDisposed ||
        (_exoGeneration != null && event.generation < _exoGeneration!)) {
      return;
    }
    if (_exoGeneration != event.generation) {
      _exoGeneration = event.generation;
      _exoEventTracker?.dispose();
      _exoEventTracker = ExoAudioEventTracker();
      _stopStatusTimer();
    }
    final transition = _exoEventTracker?.accept(event);
    if (transition == null || transition.ignored) return;

    if (event.failure case final failure?) {
      unawaited(audioSessionHandler?.setActive(false));
      animController.reverse();
      _stopStatusTimer();
      _playerStatus = .paused;
      _playerBuffering = false;
      speed = event.speed;
      updatePlaybackState(
        position: event.position,
        debugLabel: 'onAudioPlaybackFailed',
      );
      for (final listener in _blockPlayingListeners) {
        listener(false);
      }
      final diagnostics = failure.diagnostics(
        retryAttempt: 0,
        retryLimit: 0,
      );
      if (_lastExoFailure != diagnostics) {
        _lastExoFailure = diagnostics;
        SmartDialog.showToast(failure.userMessage);
        Utils.reportError(diagnostics, failure.diagnosticStackTrace);
      }
      return;
    }
    if (_lastExoFailure != null && !event.ready) return;
    if (event.ready) {
      _lastExoFailure = null;
    }

    if (!isDragging) {
      final seconds = event.position.inSeconds;
      if (seconds != position.value) {
        position.value = seconds;
        videoDetailController?.playedTime = event.position;
      }
    }
    for (final listener in _blockPositionListeners) {
      listener(event.position);
    }
    if (event.duration > Duration.zero) {
      duration.value = event.duration.inSeconds;
    }

    final bufferingChanged = _playerBuffering != event.buffering;
    final speedChanged = speed != event.speed;
    _playerBuffering = event.buffering;
    speed = event.speed;
    if (transition.completedNow) {
      _handlePlaybackCompleted(event.duration);
      return;
    }
    if (transition.statusChanged) {
      _playerStatus = event.playing ? .playing : .paused;
      if (event.playing) {
        animController.forward();
        _stopStatusTimer();
      } else {
        animController.reverse();
        _startStatusTimer();
      }
      // Buffering changes must be reflected immediately, including paused seeks.
      if (bufferingChanged && !_playerStatus.isCompleted) {
        _stopStatusTimer();
      }
      for (final listener in _blockPlayingListeners) {
        listener(event.playing);
      }
    }
    if (_statusTimer?.isActive != true || speedChanged) {
      updatePlaybackState(position: event.position);
    }
  }

  void _handlePlaybackCompleted(Duration mediaDuration) {
    videoDetailController?.playedTime = mediaDuration;
    animController.reverse();
    _playerStatus = .completed;
    _playerBuffering = false;
    _startStatusTimer();
    for (final listener in _blockPlayingListeners) {
      listener(false);
    }
    if (shutdownTimerService.isWaiting) {
      unawaited(audioSessionHandler?.setActive(false));
      shutdownTimerService.handleWaiting();
      return;
    }
    switch (playMode.value) {
      case PlayRepeat.pause:
        unawaited(audioSessionHandler?.setActive(false));
        break;
      case PlayRepeat.listOrder:
        if (!playNext()) {
          unawaited(audioSessionHandler?.setActive(false));
        }
        break;
      case PlayRepeat.singleCycle:
        unawaited(onPlay());
        break;
      case PlayRepeat.listCycle:
        if (!playNext()) {
          if (index != null && index != 0 && playlist != null) {
            playIndex(0);
          } else {
            unawaited(onPlay());
          }
        }
        break;
      case PlayRepeat.autoPlayRelated:
        unawaited(audioSessionHandler?.setActive(false));
        break;
    }
  }

  Future<void> _setAudioFocusGain(double gain) async {
    _audioFocusGain = gain.clamp(0, 1);
    await _applyPlayerOutputVolume(
      PlatformUtils.isDesktop ? desktopVolume.value * 100 : Pref.playerVolume,
    );
  }

  Future<void> _applyPlayerOutputVolume(double volumePercent) async {
    final adjustedVolume = volumePercent * _audioFocusGain;
    if (useExoPlayer) {
      await _exoPlayer?.setVolume((adjustedVolume / 100).clamp(0, 1));
    } else {
      await _mpvVolumeLimiter.setVolumeCapped(_player, adjustedVolume / 100);
    }
  }

  @override
  BlockConfigMixin get blockConfig => this;

  @override
  int get currPosInMilliseconds => useExoPlayer
      ? _exoPlayer?.state.position.inMilliseconds ?? 0
      : _player?.state.position.inMilliseconds ?? 0;

  @override
  int? get timeLength => useExoPlayer
      ? _exoPlayer?.state.duration.inMilliseconds ?? 0
      : _player?.state.duration.inMilliseconds ?? 0;
  @override
  bool get autoPlay => true;

  @override
  bool get preInitPlayer => true;

  @override
  bool get blockPlayerReady => playerReady;

  @override
  bool get blockMediaReady => useExoPlayer
      ? _exoPlayer?.isCurrentMediaReady ?? false
      : !_openingMedia &&
            (_player?.state.duration ?? Duration.zero) > Duration.zero;

  @override
  bool get blockPlayerPlaying => isPlaying();

  @override
  void addBlockPositionListener(ValueChanged<Duration> listener) {
    _blockPositionListeners.add(listener);
  }

  @override
  void removeBlockPositionListener(ValueChanged<Duration> listener) {
    _blockPositionListeners.remove(listener);
  }

  @override
  void addBlockPlayingListener(ValueChanged<bool> listener) {
    _blockPlayingListeners.add(listener);
  }

  @override
  void removeBlockPlayingListener(ValueChanged<bool> listener) {
    _blockPlayingListeners.remove(listener);
  }

  @override
  void onClose() {
    _isDisposed = true;
    _openRevision++;
    videoDetailController = null;
    _stopStatusTimer();
    shutdownTimerService
      ..onPause = null
      ..isPlaying = null
      ..reset();
    videoPlayerServiceHandler
      ?..onVideoDetailDispose(hashCode.toString())
      ..unregisterStandalonePlayer(hashCode.toString())
      ..clearIfNeeded();
    final releaseAudioFocus =
        audioSessionHandler?.isCurrentStandalonePlayer(
          _audioSessionCallbacks,
        ) ??
        isPlaying();
    audioSessionHandler?.unregisterStandalonePlayer(_audioSessionCallbacks);
    if (releaseAudioFocus) {
      unawaited(audioSessionHandler?.setActive(false));
    }
    _subscriptions?.forEach((e) => e.cancel());
    _subscriptions?.clear();
    _subscriptions = null;
    _player?.dispose();
    _player = null;
    _exoEventTracker?.dispose();
    _exoEventTracker = null;
    unawaited(_exoSubscription?.cancel());
    _exoSubscription = null;
    unawaited(_exoPlayer?.dispose());
    _exoPlayer = null;
    _blockPositionListeners.clear();
    _blockPlayingListeners.clear();
    animController.dispose();
    super.onClose();
  }
}
