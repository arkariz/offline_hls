import 'dart:async';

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

  test('throws UnsupportedError off Android', () async {
    final off = OfflineHls.withHostApi(host, supported: false);
    expect(() => off.pause('a'), throwsUnsupportedError);
    expect(() => off.jobs(), throwsUnsupportedError);
    expect(() => off.statusStream, throwsUnsupportedError);
    expect(
      () => off.exportMp4(
          id: 'a', url: Uri.parse('https://e.test/x.m3u8'), outputPath: '/v'),
      throwsUnsupportedError,
    );
  });
}
