part of '../view.dart';

// Keep route handoff and pull state independent of the upstream page layout.
mixin _VideoPageTransitions on State<VideoDetailPageV>, TickerProvider {
  VideoDetailController get videoDetailController;
  PlPlayerController? get plPlayerController;
  CommonIntroController get introController;
  bool get isShowing;
  bool get isFullScreen;
  bool get isPortrait;
  EdgeInsets get padding;

  static final _mountedVideoPages = <_VideoPageTransitions>{};
  void _registerVideoPage() => _mountedVideoPages.add(this);
  void _unregisterVideoPage() => _mountedVideoPages.remove(this);

  final _restoring = ValueNotifier(false);
  bool get _restoringFromMiniPlayer => _restoring.value;
  final _pageRootKey = GlobalKey();
  int _restoreRectAttempts = 0;
  final Map<int, ({Offset start, bool exitsPortraitFullscreen})>
  _videoPullStarts = {};
  double _detailPullDistance = 0;
  bool _isPullingOutOfPortraitFullscreen = false;
  bool _pullActionInProgress = false;
  late final AnimationController _pagePullAnimation = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 300),
  );

  Rect? _videoPlayerRect({bool relativeToPage = false}) {
    final renderObject = videoDetailController.videoPlayerKey.currentContext
        ?.findRenderObject();
    if (renderObject is! RenderBox || !renderObject.hasSize) return null;
    if (relativeToPage) {
      final pageRenderObject = _pageRootKey.currentContext?.findRenderObject();
      if (pageRenderObject is RenderBox) {
        return renderObject.localToGlobal(
              Offset.zero,
              ancestor: pageRenderObject,
            ) &
            renderObject.size;
      }
    }
    return renderObject.localToGlobal(Offset.zero) & renderObject.size;
  }

  bool get _isDetailAtTop {
    final controller = videoDetailController.nestedScrollController;
    return controller.hasClients &&
        controller.position.pixels <= controller.position.minScrollExtent + 0.5;
  }

  bool get _isCommentTabSelected =>
      videoDetailController.showReply &&
      videoDetailController.tabCtr.length > 1 &&
      videoDetailController.tabCtr.index == 1;

  double get _pagePullTravelDistance => max(
    1,
    (_pageRootKey.currentContext?.size?.height ?? 0) -
        padding.top -
        (videoDetailController.useVerticalLayout
            ? videoDetailController.maxVideoHeight
            : videoDetailController.minVideoHeight),
  );

  bool get _canPullVideoIntoMiniPlayer {
    final player =
        plPlayerController ?? videoDetailController.plPlayerController;
    return Platform.isAndroid &&
        Pref.inAppMiniPlayer &&
        !isFullScreen &&
        isShowing &&
        !_restoringFromMiniPlayer &&
        !_pullActionInProgress &&
        _mountedVideoPages.length == 1 &&
        _mountedVideoPages.contains(this) &&
        !player.isCloseAll &&
        player.playerReady;
  }

  bool get _canPullOutOfPortraitFullscreen =>
      Platform.isAndroid &&
      isPortrait &&
      isFullScreen &&
      isShowing &&
      !videoDetailController.plPlayerController.controlsLock.value &&
      !_pullActionInProgress;

  bool _showInAppMiniPlayer() {
    final player =
        plPlayerController ?? videoDetailController.plPlayerController;
    if (!Platform.isAndroid ||
        !Pref.inAppMiniPlayer ||
        !isShowing ||
        _restoringFromMiniPlayer ||
        _mountedVideoPages.length != 1 ||
        !_mountedVideoPages.contains(this) ||
        player.isCloseAll ||
        !player.playerReady) {
      return false;
    }
    final routeArguments =
        Map<String, dynamic>.from(
          videoDetailController.args,
        )..addAll({
          'aid': videoDetailController.aid,
          'bvid': videoDetailController.bvid,
          'cid': videoDetailController.cid.value,
          'epId': videoDetailController.epId,
          'seasonId': videoDetailController.seasonId,
          'pgcType': videoDetailController.pgcType,
          'cover': videoDetailController.cover.value,
          'videoType': videoDetailController.videoType,
          'dimension': videoDetailController.currentDimension,
          if (videoDetailController.isFileSource)
            'entry': videoDetailController.entry,
        });
    // Season switching mutates the intro controller, not the original route args.
    if (!videoDetailController.isFileSource &&
        introController is PgcIntroController) {
      final pgc = introController as PgcIntroController;
      routeArguments['pgcItem'] = pgc.pgcItem;
      routeArguments['seasonId'] = pgc.seasonId;
      // A retained session may have moved between regular and section episodes.
      if (pgc.episodeType == .section) {
        routeArguments['sectionIndex'] = pgc.sectionIndex;
      } else {
        routeArguments.remove('sectionIndex');
      }
    }
    final detailTitle = introController.videoDetail.value.title;
    final title = detailTitle?.isNotEmpty == true
        ? detailTitle
        : routeArguments['title'] as String?;
    return InAppMiniPlayerService.instance.show(
      player: player,
      routeArguments: routeArguments,
      title: title,
      sourceRect: _videoPlayerRect(),
    );
  }

  void _pullVideoIntoMiniPlayer() {
    if (!_canPullVideoIntoMiniPlayer) return;
    _pullActionInProgress = true;
    if (!_showInAppMiniPlayer()) {
      _pullActionInProgress = false;
      return;
    }
    Navigator.of(context).pop();
  }

  final Set<int> _activeVideoPointers = {};

  void _onVideoPointerDown(PointerDownEvent event) {
    if (_videoPullStarts.isNotEmpty || _activeVideoPointers.isNotEmpty) {
      _activeVideoPointers.add(event.pointer);
      _videoPullStarts.clear();
      _resetPortraitFullscreenExitPull();
      return;
    }
    _activeVideoPointers.add(event.pointer);
    if (_canPullOutOfPortraitFullscreen) {
      _videoPullStarts[event.pointer] = (
        start: event.position,
        exitsPortraitFullscreen: true,
      );
    } else if (_canPullVideoIntoMiniPlayer) {
      _videoPullStarts[event.pointer] = (
        start: event.position,
        exitsPortraitFullscreen: false,
      );
    }
  }

  void _onVideoPointerMove(PointerMoveEvent event) {
    final gesture = _videoPullStarts[event.pointer];
    if (gesture == null) return;
    final delta = event.position - gesture.start;
    if (gesture.exitsPortraitFullscreen) {
      if (delta.dy < 0 && -delta.dy > delta.dx.abs() * kPagePullVerticalBias) {
        if (!_isPullingOutOfPortraitFullscreen) {
          setState(() => _isPullingOutOfPortraitFullscreen = true);
        }
        _pagePullAnimation.value =
            1 -
            pagePullProgressForDistance(
              -delta.dy,
              travelDistance: _pagePullTravelDistance,
            );
      }
      return;
    }
    if (isDownwardPull(
      delta,
      threshold: kVideoMiniPlayerPullThreshold,
      verticalBias: kPagePullVerticalBias,
    )) {
      _videoPullStarts.remove(event.pointer);
      _pullVideoIntoMiniPlayer();
    }
  }

  void _onVideoPointerEnd(PointerEvent event) {
    _activeVideoPointers.remove(event.pointer);
    final gesture = _videoPullStarts.remove(event.pointer);
    if (gesture == null) return;
    final delta = event.position - gesture.start;
    if (gesture.exitsPortraitFullscreen) {
      if (!_isPullingOutOfPortraitFullscreen) return;
      if (event is PointerUpEvent &&
          _canPullOutOfPortraitFullscreen &&
          isUpwardPull(
            delta,
            threshold: kPortraitFullscreenExitPullThreshold,
            verticalBias: kPagePullVerticalBias,
          )) {
        _animateOutOfPortraitFullscreen();
      } else {
        _resetPortraitFullscreenExitPull();
      }
      return;
    }
  }

  bool _onDetailScrollNotification(ScrollNotification notification) {
    if (!Platform.isAndroid ||
        !isPortrait ||
        isFullScreen ||
        _pullActionInProgress ||
        videoDetailController.plPlayerController.controlsLock.value ||
        _isCommentTabSelected ||
        notification.metrics.axis != Axis.vertical) {
      if (_detailPullDistance > 0 && notification is ScrollEndNotification) {
        _resetDetailPull();
      }
      return false;
    }

    if (notification is ScrollStartNotification) {
      _detailPullDistance = 0;
      if (!_pullActionInProgress) _resetPagePullAnimation();
      return false;
    }

    if (notification is OverscrollNotification &&
        shouldAccumulateDetailOverscroll(
          isAtTop: _isDetailAtTop,
          isCommentTab: _isCommentTabSelected,
          isUserDrag: notification.dragDetails != null,
          overscroll: notification.overscroll,
        )) {
      _detailPullDistance += -notification.overscroll;
      _pagePullAnimation.value = pagePullProgressForDistance(
        _detailPullDistance,
        travelDistance: _pagePullTravelDistance,
      );
      return false;
    }

    if (notification is ScrollEndNotification) {
      _finishDetailPull();
    }
    return false;
  }

  void _finishDetailPull() {
    final shouldExpand = _detailPullDistance >= kDetailFullscreenPullThreshold;
    _detailPullDistance = 0;
    if (shouldExpand) {
      _animateIntoPortraitFullscreen();
    } else if (!_pullActionInProgress) {
      _resetPagePullAnimation();
    }
  }

  void _resetDetailPull() {
    _detailPullDistance = 0;
    if (!_pullActionInProgress) _resetPagePullAnimation();
  }

  void _resetPagePullAnimation() {
    if (_pagePullAnimation.value == 0 || _pagePullAnimation.isAnimating) return;
    _pagePullAnimation.animateBack(
      0,
      duration: const Duration(milliseconds: 160),
      curve: Curves.easeOutCubic,
    );
  }

  Future<void> _animateIntoPortraitFullscreen() async {
    if (_pullActionInProgress || isFullScreen) return;
    _pullActionInProgress = true;
    try {
      await _pagePullAnimation.animateTo(
        1,
        duration: Duration(
          milliseconds: (300 * (1 - _pagePullAnimation.value)).round(),
        ),
        curve: Curves.easeOutCubic,
      );
      if (!mounted) return;
      await videoDetailController.plPlayerController.triggerFullScreen(
        orientation: DeviceOrientation.portraitUp,
      );
    } finally {
      if (mounted) {
        _pagePullAnimation.value = 0;
        _pullActionInProgress = false;
      }
    }
  }

  void _resetPortraitFullscreenExitPull() {
    if (_pullActionInProgress || !_isPullingOutOfPortraitFullscreen) return;
    _pullActionInProgress = true;
    _pagePullAnimation
        .animateTo(
          1,
          duration: const Duration(milliseconds: 160),
          curve: Curves.easeOutCubic,
        )
        .whenComplete(() {
          if (mounted) {
            setState(() {
              _isPullingOutOfPortraitFullscreen = false;
              _pagePullAnimation.value = 0;
              _pullActionInProgress = false;
            });
          }
        });
  }

  Future<void> _animateOutOfPortraitFullscreen() async {
    if (_pullActionInProgress ||
        !_isPullingOutOfPortraitFullscreen ||
        !isFullScreen) {
      return;
    }
    _pullActionInProgress = true;
    try {
      await _pagePullAnimation.animateTo(
        0,
        duration: Duration(
          milliseconds: (300 * _pagePullAnimation.value).round(),
        ),
        curve: Curves.easeOutCubic,
      );
      if (!mounted) return;
      await videoDetailController.plPlayerController.triggerFullScreen(
        status: false,
        orientation: DeviceOrientation.portraitUp,
      );
    } finally {
      if (mounted) {
        setState(() {
          _isPullingOutOfPortraitFullscreen = false;
          _pagePullAnimation.value = 0;
          _pullActionInProgress = false;
        });
      }
    }
  }

  void _scheduleMiniPlayerRestore() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_restoringFromMiniPlayer) return;
      _attachMiniPlayerRestore();
    });
  }

  void _attachMiniPlayerRestore() {
    if (!mounted || !_restoringFromMiniPlayer) return;
    final destinationRect = _videoPlayerRect(relativeToPage: true);
    if (destinationRect == null && _restoreRectAttempts++ < 10) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        _attachMiniPlayerRestore();
      });
      return;
    }
    InAppMiniPlayerService.instance.attachRestorePage(
      player: videoDetailController.plPlayerController,
      destinationRect: destinationRect,
      onCompleted: () {
        if (mounted) {
          _restoring.value = false;
        }
      },
    );
  }
}
