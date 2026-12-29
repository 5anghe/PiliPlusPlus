import 'dart:io';

import 'package:PiliPlus/pages/setting/models/model.dart';
import 'package:PiliPlus/pages/setting/models/video_settings.dart';
import 'package:PiliPlus/utils/storage.dart';
import 'package:PiliPlus/utils/storage_key.dart';
import 'package:PiliPlus/utils/storage_pref.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:get/get.dart';
import 'package:hive_ce/hive.dart';
import 'package:material_ui/material_ui.dart';

void main() {
  late Directory directory;
  setUpAll(() async {
    directory = await Directory.systemTemp.createTemp('pili-buffer-test-');
    Hive.init(directory.path);
    GStorage.setting = await Hive.openBox('setting');
  });
  setUp(() => GStorage.setting.clear());
  tearDownAll(() async {
    await Hive.close();
    await directory.delete(recursive: true);
  });

  testWidgets('the buffer settings accept a decimal size', (tester) async {
    final model = videoSettings.whereType<NormalModel>().singleWhere(
      (entry) => entry.title == '缓冲大小',
    );
    await tester.pumpWidget(
      GetMaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () => model.onTap!(context, () {}),
              child: const Text('打开设置'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开设置'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(EditableText), '6.25');
    await tester.runAsync(() async {
      await tester.tap(find.text('确定'));
      await GStorage.setting.flush();
    });
    await tester.pumpAndSettle();
    expect(Pref.exoBuffer().bytes, 6553600);
    expect(
      Pref.initBuffer(),
      containsPair('demuxer-max-back-bytes', '6553600'),
    );
  });

  test('default and fractional VOD settings feed both backends', () async {
    expect(Pref.exoBuffer(), (bytes: 4 * 1024 * 1024, durationMs: 16000));
    await GStorage.setting.putAll({
      SettingBoxKey.bufferSize: 6.25,
      SettingBoxKey.bufferSec: 3.5,
    });
    expect(Pref.exoBuffer(), (bytes: 6553600, durationMs: 3500));
    expect(Pref.exoBuffer(playbackSpeed: 1.5).durationMs, 5250);
    expect(Pref.initBuffer(1.5), containsPair('cache-secs', '5.250'));
    expect(Pref.initBuffer(), containsPair('demuxer-max-bytes', '6553600'));
    expect(
      Pref.initBuffer(),
      containsPair('demuxer-max-back-bytes', '6553600'),
    );
  });

  test('short VOD settings and corrupt stored values are safe', () async {
    await GStorage.setting.put(SettingBoxKey.bufferSec, 0.25);
    expect(Pref.exoBuffer().durationMs, 500);
    expect(Pref.initBuffer(), containsPair('cache-secs', '0.250'));
    for (final invalid in [0, -1, double.nan, double.infinity, 'bad']) {
      await GStorage.setting.putAll({
        SettingBoxKey.bufferSize: invalid,
        SettingBoxKey.bufferSec: invalid,
      });
      expect(Pref.exoBuffer(), (bytes: 4 * 1024 * 1024, durationMs: 16000));
      expect(
        Pref.initBuffer(),
        containsPair('demuxer-max-back-bytes', '4194304'),
      );
    }
  });

  test(
    'live uses its own settings and falls back to twice the VOD size',
    () async {
      await GStorage.setting.putAll({
        SettingBoxKey.bufferSize: 2.5,
        SettingBoxKey.liveBufferSize: 1.5,
        SettingBoxKey.liveBufferSec: 4,
      });
      expect(Pref.exoBuffer(isLive: true), (bytes: 1572864, durationMs: 4000));
      expect(
        Pref.initLiveBuffer(),
        containsPair('demuxer-max-back-bytes', '0'),
      );
      await GStorage.setting.put(SettingBoxKey.liveBufferSize, -1);
      await GStorage.setting.put(SettingBoxKey.liveBufferSec, 0);
      expect(Pref.exoBuffer(isLive: true), (
        bytes: 5242880,
        durationMs: 0x7fffffff,
      ));
    },
  );
}
