import 'dart:async';

import 'package:flutter/services.dart' show PlatformException;
import 'package:flutter_test/flutter_test.dart';
import 'package:offline_hls/offline_hls.dart';
import 'package:offline_hls/src/messages.g.dart' as pigeon;

class FakeHostApi implements pigeon.OfflineHlsHostApi {
  final calls = <String>[];
  final controller = StreamController<pigeon.HlsJobStatus>();

  @override
  Future<void> exportMp4(String id, String url, Map<String, String> headers,
      String outputPath) async {
    calls.add('exportMp4 $id $url $headers $outputPath');
  }

  @override
  Future<void> saveEncrypted(String id, String url, Map<String, String> headers,
          int? expiresInMs) async =>
      calls.add('saveEncrypted $id $url $headers $expiresInMs');

  PlatformException? playbackError;

  @override
  Future<String> playbackUrl(String id) async {
    if (playbackError != null) throw playbackError!;
    return 'http://127.0.0.1:1234/tok/$id/index.m3u8';
  }

  @override
  Future<void> stopPlayback() async => calls.add('stopPlayback');

  @override
  Future<List<pigeon.OfflineAssetInfo>> assets() async => [
        pigeon.OfflineAssetInfo(
          id: 'x',
          createdAt: 1000,
          expiresAt: 5000,
          sizeBytes: 77,
          isExpired: true,
        ),
        pigeon.OfflineAssetInfo(
            id: 'y', createdAt: 2000, sizeBytes: 1, isExpired: false),
      ];

  @override
  Future<void> removeAsset(String id) async => calls.add('removeAsset $id');

  @override
  Future<void> pause(String id) async => calls.add('pause $id');

  @override
  Future<void> resume(String id, String? newUrl) async =>
      calls.add('resume $id $newUrl');

  @override
  Future<void> remove(String id) async => calls.add('remove $id');

  @override
  Future<List<pigeon.HlsJobStatus>> jobs() async => [
        pigeon.HlsJobStatus(
          id: 'a',
          phase: pigeon.HlsJobPhase.failed,
          receivedBytes: 10,
          totalBytes: 40,
          totalIsEstimate: true,
          errorCode: 'url_expired',
        ),
      ];

  @override
  Stream<pigeon.HlsJobStatus> statusStream() => controller.stream;

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void main() {
  late FakeHostApi host;
  late OfflineHls hls;

  setUp(() {
    host = FakeHostApi();
    hls = OfflineHls.withHostApi(host);
  });

  test('exportMp4 passes the spec to the host', () async {
    await hls.exportMp4(
      id: 'a',
      url: Uri.parse('https://example.test/v.m3u8?sig=1'),
      headers: {'Cookie': 'x=y'},
      outputPath: '/data/v.mp4',
    );
    expect(host.calls, [
      'exportMp4 a https://example.test/v.m3u8?sig=1 {Cookie: x=y} /data/v.mp4',
    ]);
  });

  test('exportMp4 rejects an empty id and a relative output path', () {
    final url = Uri.parse('https://example.test/v.m3u8');
    expect(() => hls.exportMp4(id: '', url: url, outputPath: '/v.mp4'),
        throwsArgumentError);
    expect(() => hls.exportMp4(id: 'a', url: url, outputPath: 'v.mp4'),
        throwsArgumentError);
    expect(host.calls, isEmpty);
  });

  test('pause, resume with a new url, and remove reach the host', () async {
    await hls.pause('a');
    await hls.resume('a', newUrl: Uri.parse('https://example.test/v.m3u8?sig=2'));
    await hls.resume('a');
    await hls.remove('a');
    expect(host.calls, [
      'pause a',
      'resume a https://example.test/v.m3u8?sig=2',
      'resume a null',
      'remove a',
    ]);
  });

  test('jobs maps the host status', () async {
    final jobs = await hls.jobs();
    expect(jobs, hasLength(1));
    expect(jobs.single.phase, HlsJobPhase.failed);
    expect(jobs.single.errorCode, HlsErrorCode.urlExpired);
    expect(jobs.single.progress, 0.25);
    expect(jobs.single.totalIsEstimate, isTrue);
  });

  test('statusStream maps phases and fields', () async {
    final next = hls.statusStream.first;
    host.controller.add(pigeon.HlsJobStatus(
      id: 'a',
      phase: pigeon.HlsJobPhase.done,
      receivedBytes: 40,
      totalIsEstimate: false,
      outputPath: '/data/v.mp4',
    ));
    final s = await next;
    expect(s.phase, HlsJobPhase.done);
    expect(s.outputPath, '/data/v.mp4');
    expect(s.progress, isNull);
  });

  test('every host phase has a public phase of the same name', () {
    expect(pigeon.HlsJobPhase.values.map((p) => p.name),
        HlsJobPhase.values.map((p) => p.name));
  });

  test('saveEncrypted passes the expiry in milliseconds', () async {
    await hls.saveEncrypted(
      id: 'a',
      url: Uri.parse('https://example.test/v.m3u8'),
      expiresIn: const Duration(hours: 1),
    );
    await hls.saveEncrypted(id: 'b', url: Uri.parse('https://example.test/v.m3u8'));
    expect(host.calls, [
      'saveEncrypted a https://example.test/v.m3u8 {} 3600000',
      'saveEncrypted b https://example.test/v.m3u8 {} null',
    ]);
    expect(
      () => hls.saveEncrypted(
          id: 'c',
          url: Uri.parse('https://example.test/v.m3u8'),
          expiresIn: Duration.zero),
      throwsArgumentError,
    );
  });

  test('playbackUrl returns a Uri and maps platform errors', () async {
    expect(await hls.playbackUrl('a'),
        Uri.parse('http://127.0.0.1:1234/tok/a/index.m3u8'));
    for (final code in OfflineHlsErrorCode.values) {
      host.playbackError = PlatformException(code: code.wireCode, message: 'm');
      await expectLater(
        hls.playbackUrl('a'),
        throwsA(isA<OfflineHlsException>().having((e) => e.code, 'code', code)),
      );
    }
    host.playbackError = PlatformException(code: 'other');
    await expectLater(hls.playbackUrl('a'), throwsA(isA<PlatformException>()));
  });

  test('assets maps times and flags; stopPlayback and removeAsset reach the host',
      () async {
    final list = await hls.assets();
    expect(list, hasLength(2));
    expect(list[0].createdAt, DateTime.fromMillisecondsSinceEpoch(1000));
    expect(list[0].expiresAt, DateTime.fromMillisecondsSinceEpoch(5000));
    expect(list[0].isExpired, isTrue);
    expect(list[1].expiresAt, isNull);
    await hls.stopPlayback();
    await hls.removeAsset('x');
    expect(host.calls, ['stopPlayback', 'removeAsset x']);
  });

  test('throws UnsupportedError on unsupported platforms', () async {
    final off = OfflineHls.withHostApi(host, supported: false);
    expect(() => off.pause('a'), throwsUnsupportedError);
    expect(() => off.jobs(), throwsUnsupportedError);
    expect(() => off.playbackUrl('a'), throwsUnsupportedError);
    expect(() => off.assets(), throwsUnsupportedError);
    expect(() => off.stopPlayback(), throwsUnsupportedError);
    expect(() => off.removeAsset('a'), throwsUnsupportedError);
    expect(() => off.statusStream, throwsUnsupportedError);
    expect(
      () => off.exportMp4(
          id: 'a', url: Uri.parse('https://e.test/x.m3u8'), outputPath: '/v'),
      throwsUnsupportedError,
    );
  });

  test('exportMp4 throws UnsupportedError on iOS before reaching the host',
      () async {
    final ios = OfflineHls.withHostApi(host, mp4Supported: false);
    expect(
      () => ios.exportMp4(
          id: 'a', url: Uri.parse('https://e.test/x.m3u8'), outputPath: '/v'),
      throwsA(isA<UnsupportedError>().having(
          (e) => e.message, 'message', 'exportMp4 is not supported on iOS yet.')),
    );
    await ios.saveEncrypted(id: 'a', url: Uri.parse('https://e.test/x.m3u8'));
    expect(host.calls, ['saveEncrypted a https://e.test/x.m3u8 {} null']);
  });
}
