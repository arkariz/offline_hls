import 'package:flutter_test/flutter_test.dart';
import 'package:offline_hls/offline_hls.dart';
import 'package:offline_hls/src/messages.g.dart' as pigeon;

class _Host implements pigeon.OfflineHlsHostApi {
  final requests = <pigeon.HlsExportRequest>[];
  final calls = <String>[];

  @override
  Future<void> export(pigeon.HlsExportRequest request) async =>
      requests.add(request);

  @override
  Future<void> resume(String id, String? newUrl) async =>
      calls.add('resume $id $newUrl');

  @override
  Future<void> resumeExport(
          String id, String? newUrl, String? newAudioUrl) async =>
      calls.add('resumeExport $id $newUrl $newAudioUrl');

  @override
  Future<void> setUnmeteredOnly(bool enabled) async =>
      calls.add('setUnmeteredOnly $enabled');

  @override
  Future<bool> isUnmeteredOnly() async => true;

  @override
  Future<List<pigeon.HlsJobStatus>> jobs() async => [
        pigeon.HlsJobStatus(
          id: 'g',
          phase: pigeon.HlsJobPhase.done,
          receivedBytes: 1,
          totalIsEstimate: false,
          outputUri: 'content://media/external_primary/video/media/7',
        ),
      ];

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void main() {
  final url = Uri.parse('https://example.com/v.m3u8');
  final audio = Uri.parse('https://example.com/a.m3u8');
  late _Host host;
  late OfflineHls hls;

  setUp(() {
    host = _Host();
    hls = OfflineHls.withHostApi(host);
  });

  test('exports to the gallery with a separate audio playlist', () async {
    await hls.export(
      id: 'g',
      url: url,
      headers: {'Referer': 'r'},
      audio: HlsAudioSource(audio, headers: const {'Cookie': 'c'}),
      target: const HlsExportTarget.gallery(
          relativePath: 'Movies/My App', displayName: 'Clip'),
      notificationTitle: 'Title',
    );
    final r = host.requests.single;
    expect(r.url, '$url');
    expect(r.headers, {'Referer': 'r'});
    expect(r.audioOnly, isFalse);
    expect(r.audioUrl, '$audio');
    expect(r.audioHeaders, {'Cookie': 'c'});
    expect(r.outputPath, isNull);
    expect(r.galleryPath, 'Movies/My App');
    expect(r.galleryName, 'Clip');
    expect(r.notificationTitle, 'Title');
  });

  test('exports audio to a file', () async {
    await hls.export(
      id: 'f',
      url: url,
      media: HlsMedia.audio,
      target: const HlsExportTarget.file('/data/a.m4a'),
    );
    final r = host.requests.single;
    expect(r.audioOnly, isTrue);
    expect(r.audioUrl, isNull);
    expect(r.outputPath, '/data/a.m4a');
    expect(r.galleryPath, isNull);
  });

  test('refuses arguments that cannot work', () {
    void refuses(HlsExportTarget target,
        {HlsMedia media = HlsMedia.video, HlsAudioSource? audio}) {
      expect(
          () => hls.export(
              id: 'x', url: url, media: media, audio: audio, target: target),
          throwsArgumentError);
    }

    HlsExportTarget gallery(String path, [String name = 'n']) =>
        HlsExportTarget.gallery(relativePath: path, displayName: name);

    refuses(const HlsExportTarget.file('relative.mp4'));
    refuses(gallery('Music/App'));
    refuses(gallery('Movies/App'), media: HlsMedia.audio);
    refuses(gallery('/Movies/App'));
    refuses(gallery('Movies/../DCIM'));
    refuses(gallery('Movies//App'));
    refuses(gallery('Movies', ''));
    refuses(gallery('Movies', 'a/b'));
    refuses(const HlsExportTarget.file('/a.m4a'),
        media: HlsMedia.audio, audio: HlsAudioSource(audio));
    expect(host.requests, isEmpty);
  });

  test('resume uses the audio URL only when given', () async {
    await hls.resume('a', newUrl: url);
    await hls.resume('a', newAudioUrl: audio);
    expect(host.calls, ['resume a $url', 'resumeExport a null $audio']);
  });

  test('unmetered setting and gallery URI', () async {
    await hls.setUnmeteredOnly(true);
    expect(host.calls, ['setUnmeteredOnly true']);
    expect(await hls.isUnmeteredOnly(), isTrue);
    final s = (await hls.jobs()).single;
    expect(s.outputUri,
        Uri.parse('content://media/external_primary/video/media/7'));
    expect(s.outputPath, isNull);
  });

  test('throws UnsupportedError on iOS', () {
    final ios = OfflineHls.withHostApi(host, mp4Supported: false);
    expect(
        () => ios.export(
            id: 'x', url: url, target: const HlsExportTarget.file('/a.mp4')),
        throwsUnsupportedError);
    expect(() => ios.setUnmeteredOnly(true), throwsUnsupportedError);
    expect(() => ios.isUnmeteredOnly(), throwsUnsupportedError);
    expect(() => ios.resume('x', newAudioUrl: audio), throwsUnsupportedError);
    expect(host.requests, isEmpty);
    expect(host.calls, isEmpty);
  });
}
