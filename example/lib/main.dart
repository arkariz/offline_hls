import 'dart:async';

import 'package:flutter/material.dart';
import 'package:offline_hls/offline_hls.dart';
import 'package:path_provider/path_provider.dart';
import 'package:video_player/video_player.dart';

/// Apple's public HLS example stream, lowest-bandwidth video variant.
/// `tool/bench/run_bench.sh` replaces it with `--dart-define=OFFLINE_HLS_STREAM=<url>`.
final _streamUrl = Uri.parse(
  const String.fromEnvironment('OFFLINE_HLS_STREAM').isNotEmpty
      ? const String.fromEnvironment('OFFLINE_HLS_STREAM')
      : 'https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_4x3/gear1/prog_index.m3u8',
);

/// Set by `tool/bench/run_bench.sh`: log every status so the benchmark can time the job.
const _bench = bool.fromEnvironment('OFFLINE_HLS_BENCH');

const _jobId = 'bipbop';
const _encryptedId = 'bipbop-encrypted';

void main() => runApp(const ExampleApp());

class ExampleApp extends StatelessWidget {
  const ExampleApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'offline_hls example',
      theme: ThemeData(colorSchemeSeed: Colors.indigo, useMaterial3: true),
      home: const ExportPage(),
    );
  }
}

class ExportPage extends StatefulWidget {
  const ExportPage({super.key});

  @override
  State<ExportPage> createState() => _ExportPageState();
}

class _ExportPageState extends State<ExportPage> {
  final _hls = OfflineHls.instance;
  HlsJobStatus? _status;
  StreamSubscription<HlsJobStatus>? _subscription;

  @override
  void initState() {
    super.initState();
    _subscription = _hls.statusStream
        .where((s) => s.id == _jobId || s.id == _encryptedId)
        .listen((s) {
      if (_bench) debugPrint('offline_hls_bench ${s.phase.name} ${s.receivedBytes}');
      setState(() => _status = s);
    });
    // The job may have been started by an earlier run of the app.
    _hls.jobs().then((jobs) {
      final mine = jobs.where((j) => j.id == _jobId || j.id == _encryptedId);
      if (mounted && mine.isNotEmpty) setState(() => _status = mine.first);
    });
  }

  @override
  void dispose() {
    _subscription?.cancel();
    super.dispose();
  }

  Future<void> _saveEncrypted() async {
    await _hls.saveEncrypted(
      id: _encryptedId,
      url: _streamUrl,
      expiresIn: const Duration(days: 7),
    );
  }

  Future<void> _playOffline() async {
    final messenger = ScaffoldMessenger.of(context);
    try {
      final url = await _hls.playbackUrl(_encryptedId);
      if (!mounted) return;
      await Navigator.of(context).push(
        MaterialPageRoute<void>(builder: (_) => PlayerPage(url: url)),
      );
    } on OfflineHlsException catch (e) {
      messenger.showSnackBar(SnackBar(content: Text(e.toString())));
    }
  }

  Future<void> _start() async {
    final messenger = ScaffoldMessenger.of(context);
    final dir = await getApplicationDocumentsDirectory();
    try {
      await _hls.exportMp4(
        id: _jobId,
        url: _streamUrl,
        outputPath: '${dir.path}/bipbop.mp4',
      );
    } on UnsupportedError catch (e) {
      // iOS has no MP4 export yet.
      messenger.showSnackBar(SnackBar(content: Text(e.message ?? '$e')));
    }
  }

  @override
  Widget build(BuildContext context) {
    final status = _status;
    final phase = status?.phase;
    final running = phase == HlsJobPhase.queued ||
        phase == HlsJobPhase.waitingNetwork ||
        phase == HlsJobPhase.downloading ||
        phase == HlsJobPhase.muxing;
    return Scaffold(
      appBar: AppBar(title: const Text('offline_hls')),
      body: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(_streamUrl.toString()),
            const SizedBox(height: 16),
            LinearProgressIndicator(
              value: phase == HlsJobPhase.done ? 1 : status?.progress,
            ),
            const SizedBox(height: 8),
            Text(status == null ? 'No job yet' : status.toString()),
            const SizedBox(height: 16),
            Wrap(
              spacing: 8,
              children: [
                FilledButton(
                  onPressed: running ? null : _start,
                  child: const Text('Export MP4'),
                ),
                FilledButton.tonal(
                  onPressed: running ? null : _saveEncrypted,
                  child: const Text('Save encrypted'),
                ),
                FilledButton.tonal(
                  onPressed: _playOffline,
                  child: const Text('Play offline'),
                ),
                OutlinedButton(
                  onPressed: running ? () => _hls.pause(_status!.id) : null,
                  child: const Text('Pause'),
                ),
                OutlinedButton(
                  onPressed: phase == HlsJobPhase.paused ||
                          phase == HlsJobPhase.failed
                      ? () => _hls.resume(_status!.id)
                      : null,
                  child: const Text('Resume'),
                ),
                OutlinedButton(
                  onPressed: status == null
                      ? null
                      : () async {
                          await _hls.remove(_status!.id);
                          if (mounted) setState(() => _status = null);
                        },
                  child: const Text('Remove'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

/// Plays an encrypted asset through the local server with `video_player`.
class PlayerPage extends StatefulWidget {
  const PlayerPage({super.key, required this.url});

  final Uri url;

  @override
  State<PlayerPage> createState() => _PlayerPageState();
}

class _PlayerPageState extends State<PlayerPage> {
  late final VideoPlayerController _controller;

  @override
  void initState() {
    super.initState();
    _controller = VideoPlayerController.networkUrl(widget.url)
      ..initialize().then((_) {
        if (!mounted) return;
        setState(() {});
        _controller.play();
      });
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final value = _controller.value;
    return Scaffold(
      appBar: AppBar(title: const Text('Play offline')),
      body: Center(
        child: value.hasError
            ? Text(value.errorDescription ?? 'Playback error')
            : value.isInitialized
                ? AspectRatio(
                    aspectRatio: value.aspectRatio,
                    child: VideoPlayer(_controller),
                  )
                : const CircularProgressIndicator(),
      ),
    );
  }
}
