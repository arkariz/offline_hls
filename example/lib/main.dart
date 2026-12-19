import 'dart:async';

import 'package:flutter/material.dart';
import 'package:offline_hls/offline_hls.dart';
import 'package:path_provider/path_provider.dart';

/// Apple's public HLS example stream, lowest-bandwidth video variant.
final _streamUrl = Uri.parse(
  'https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_4x3/gear1/prog_index.m3u8',
);

const _jobId = 'bipbop';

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
        .where((s) => s.id == _jobId)
        .listen((s) => setState(() => _status = s));
    // The job may have been started by an earlier run of the app.
    _hls.jobs().then((jobs) {
      final mine = jobs.where((j) => j.id == _jobId);
      if (mounted && mine.isNotEmpty) setState(() => _status = mine.first);
    });
  }

  @override
  void dispose() {
    _subscription?.cancel();
    super.dispose();
  }

  Future<void> _start() async {
    final dir = await getApplicationDocumentsDirectory();
    await _hls.exportMp4(
      id: _jobId,
      url: _streamUrl,
      outputPath: '${dir.path}/bipbop.mp4',
    );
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
                OutlinedButton(
                  onPressed: running ? () => _hls.pause(_jobId) : null,
                  child: const Text('Pause'),
                ),
                OutlinedButton(
                  onPressed: phase == HlsJobPhase.paused ||
                          phase == HlsJobPhase.failed
                      ? () => _hls.resume(_jobId)
                      : null,
                  child: const Text('Resume'),
                ),
                OutlinedButton(
                  onPressed: status == null
                      ? null
                      : () async {
                          await _hls.remove(_jobId);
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
