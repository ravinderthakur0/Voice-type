import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const _native = MethodChannel('voicetype/native');

Future<bool> confirmAction(
  BuildContext context,
  String title,
  String message,
  String action,
) async =>
    await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(title),
        content: Text(message),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: Text(action),
          ),
        ],
      ),
    ) ??
    false;

class ShortcutPage extends StatefulWidget {
  const ShortcutPage({super.key});

  @override
  State<ShortcutPage> createState() => _ShortcutPageState();
}

class _ShortcutPageState extends State<ShortcutPage> {
  List<Map<String, dynamic>> _entries = [];
  bool _enabled = false;
  bool _recentFirst = false;
  bool _busy = true;
  String _query = '';
  String _delimiters = ' \n';

  @override
  void initState() {
    super.initState();
    unawaited(_run(() async {}));
  }

  Future<void> _run(Future<void> Function() operation) async {
    setState(() => _busy = true);
    try {
      await operation();
      final state = await _native.invokeMapMethod<String, dynamic>(
        'shortcutState',
      );
      if (!mounted || state == null) return;
      final backup =
          jsonDecode(state['backup'] as String) as Map<String, dynamic>;
      setState(() {
        _entries = (backup['shortcuts'] as List)
            .cast<Map<String, dynamic>>()
            .where((entry) => entry['deleted'] != true)
            .toList();
        _enabled = state['enabled'] as bool;
        _delimiters = state['delimiters'] as String;
      });
    } on PlatformException catch (error) {
      if (mounted) _message(error.message ?? 'Could not update shortcuts.');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  void _message(String text) =>
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));

  Future<void> _edit([Map<String, dynamic>? entry]) async {
    final updated = await showDialog<Map<String, dynamic>>(
      context: context,
      builder: (_) => _ShortcutEditor(entry: entry),
    );
    if (updated == null || !mounted) return;
    await _run(() => _native.invokeMethod<void>('saveShortcut', updated));
  }

  Future<void> _delete(Map<String, dynamic> entry) async {
    if (!await confirmAction(
          context,
          'Delete ${entry['abbreviation']}?',
          'The deletion will be included in future backups.',
          'Delete',
        ) ||
        !mounted) {
      return;
    }
    await _run(
      () => _native.invokeMethod<void>('deleteShortcut', {'id': entry['id']}),
    );
  }

  Future<void> _settings(bool enabled, String delimiters) => _run(
    () => _native.invokeMethod<void>('shortcutSettings', {
      'enabled': enabled,
      'delimiters': delimiters,
    }),
  );

  Future<void> _editDelimiters() async {
    final value = await showDialog<String>(
      context: context,
      builder: (_) => _DelimiterEditor(value: _delimiters),
    );
    if (value != null && mounted) await _settings(_enabled, value);
  }

  Future<void> _import() async {
    await _run(() async {
      final data = await _native.invokeMapMethod<String, dynamic>(
        'readShortcutBackup',
      );
      if (data == null || !mounted) return;
      final strategy = await showDialog<String>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('Import shortcuts'),
          content: Text(
            'This backup contains ${data['count']} shortcuts and ${data['deleted']} recorded deletions. '
            'Merge keeps newer versions. Replace all removes shortcuts missing from the backup.',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('Cancel'),
            ),
            TextButton(
              onPressed: () => Navigator.pop(context, 'replace'),
              child: const Text('Replace all…'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, 'merge'),
              child: const Text('Merge'),
            ),
          ],
        ),
      );
      if (strategy == null || !mounted) return;
      if (strategy == 'replace' &&
          !await confirmAction(
            context,
            'Replace all shortcuts?',
            'The backup will replace your current shortcuts.',
            'Replace all',
          )) {
        return;
      }
      if (!mounted) return;
      await _native.invokeMethod<void>('importShortcuts', {
        'backup': data['backup'],
        'replace': strategy == 'replace',
      });
      if (mounted) _message('Shortcuts imported.');
    });
  }

  @override
  Widget build(BuildContext context) {
    final entries =
        _entries
            .where(
              (entry) =>
                  (entry['abbreviation'] as String).toLowerCase().contains(
                    _query,
                  ) ||
                  (entry['expansion'] as String).toLowerCase().contains(_query),
            )
            .toList()
          ..sort((a, b) {
            if (_recentFirst) {
              final byTime = (b['modifiedAt'] as int).compareTo(
                a['modifiedAt'] as int,
              );
              if (byTime != 0) return byTime;
            }
            return (a['abbreviation'] as String).toLowerCase().compareTo(
              (b['abbreviation'] as String).toLowerCase(),
            );
          });
    return Scaffold(
      appBar: AppBar(
        title: const Text('Shortcuts'),
        actions: [
          PopupMenuButton<String>(
            enabled: !_busy,
            onSelected: (action) {
              switch (action) {
                case 'import':
                  unawaited(_import());
                case 'export':
                  unawaited(
                    _run(() async {
                      final saved = await _native.invokeMethod<bool>(
                        'exportShortcuts',
                      );
                      if (mounted && saved == true) {
                        _message('Shortcut backup exported.');
                      }
                    }),
                  );
                case 'sort':
                  setState(() => _recentFirst = !_recentFirst);
                case 'delimiters':
                  unawaited(_editDelimiters());
              }
            },
            itemBuilder: (_) => [
              PopupMenuItem(
                value: 'sort',
                child: Text(_recentFirst ? 'Sort A–Z' : 'Sort by most recent'),
              ),
              const PopupMenuItem(
                value: 'delimiters',
                child: Text('Expansion delimiters'),
              ),
              const PopupMenuItem(
                value: 'import',
                child: Text('Import backup'),
              ),
              const PopupMenuItem(
                value: 'export',
                child: Text('Export backup'),
              ),
            ],
          ),
        ],
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: _busy ? null : () => _edit(),
        icon: const Icon(Icons.add),
        label: const Text('Add shortcut'),
      ),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.fromLTRB(16, 4, 16, 88),
          children: [
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Automatic expansion'),
              subtitle: const Text(
                'Requires VoiceType Accessibility. Keep passwords out of shortcuts.',
              ),
              value: _enabled,
              onChanged: _busy
                  ? null
                  : (value) => _settings(value, _delimiters),
            ),
            TextField(
              decoration: const InputDecoration(
                labelText: 'Search shortcuts',
                prefixIcon: Icon(Icons.search),
              ),
              onChanged: (value) =>
                  setState(() => _query = value.trim().toLowerCase()),
            ),
            const SizedBox(height: 12),
            Text('${_entries.length} saved shortcuts'),
            if (_busy) const LinearProgressIndicator(),
            if (!_busy && entries.isEmpty)
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 24),
                child: Text(
                  _query.isEmpty
                      ? 'Add an abbreviation and its expansion.'
                      : 'No shortcuts match your search.',
                ),
              ),
            for (final entry in entries)
              ListTile(
                title: Text(entry['abbreviation'] as String),
                subtitle: Text(
                  entry['expansion'] as String,
                  maxLines: 3,
                  overflow: TextOverflow.ellipsis,
                ),
                onTap: _busy ? null : () => _edit(entry),
                trailing: PopupMenuButton<String>(
                  enabled: !_busy,
                  onSelected: (action) {
                    if (action == 'delete') {
                      unawaited(_delete(entry));
                    } else {
                      unawaited(
                        _run(
                          () => _native.invokeMethod<void>('saveShortcut', {
                            ...entry,
                            'enabled': entry['enabled'] != true,
                          }),
                        ),
                      );
                    }
                  },
                  itemBuilder: (_) => [
                    PopupMenuItem(
                      value: 'toggle',
                      child: Text(
                        entry['enabled'] == true ? 'Disable' : 'Enable',
                      ),
                    ),
                    const PopupMenuItem(value: 'delete', child: Text('Delete')),
                  ],
                  icon: Icon(
                    entry['enabled'] == true
                        ? Icons.more_vert
                        : Icons.pause_circle_outline,
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _ShortcutEditor extends StatefulWidget {
  const _ShortcutEditor({this.entry});
  final Map<String, dynamic>? entry;

  @override
  State<_ShortcutEditor> createState() => _ShortcutEditorState();
}

class _ShortcutEditorState extends State<_ShortcutEditor> {
  final _form = GlobalKey<FormState>();
  late final _abbreviation = TextEditingController(
    text: widget.entry?['abbreviation'] as String?,
  );
  late final _expansion = TextEditingController(
    text: widget.entry?['expansion'] as String?,
  );

  @override
  void dispose() {
    _abbreviation.dispose();
    _expansion.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: Text(widget.entry == null ? 'Add shortcut' : 'Edit shortcut'),
    content: Form(
      key: _form,
      child: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            TextFormField(
              controller: _abbreviation,
              maxLength: 80,
              autocorrect: false,
              decoration: const InputDecoration(labelText: 'Abbreviation'),
              validator: (value) =>
                  value == null ||
                      value.isEmpty ||
                      RegExp(r'\s').hasMatch(value)
                  ? 'Enter an abbreviation without spaces.'
                  : null,
            ),
            TextFormField(
              controller: _expansion,
              minLines: 3,
              maxLines: 8,
              maxLength: 32000,
              decoration: const InputDecoration(labelText: 'Expansion text'),
              validator: (value) => value == null || value.trim().isEmpty
                  ? 'Enter expansion text.'
                  : null,
            ),
          ],
        ),
      ),
    ),
    actions: [
      TextButton(
        onPressed: () => Navigator.pop(context),
        child: const Text('Cancel'),
      ),
      FilledButton(
        onPressed: () {
          if (!_form.currentState!.validate()) return;
          Navigator.pop(context, <String, dynamic>{
            'id': widget.entry?['id'],
            'abbreviation': _abbreviation.text,
            'expansion': _expansion.text,
            'enabled': widget.entry?['enabled'] ?? true,
          });
        },
        child: const Text('Save'),
      ),
    ],
  );
}

class _DelimiterEditor extends StatefulWidget {
  const _DelimiterEditor({required this.value});
  final String value;

  @override
  State<_DelimiterEditor> createState() => _DelimiterEditorState();
}

class _DelimiterEditorState extends State<_DelimiterEditor> {
  late bool _space = widget.value.contains(' ');
  late bool _enter = widget.value.contains('\n');
  late final _punctuation = TextEditingController(
    text: widget.value.replaceAll(RegExp(r'[ \n]'), ''),
  );

  @override
  void dispose() {
    _punctuation.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: const Text('Expansion delimiters'),
    content: Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        CheckboxListTile(
          title: const Text('Space'),
          value: _space,
          onChanged: (v) => setState(() => _space = v ?? false),
        ),
        CheckboxListTile(
          title: const Text('Enter'),
          value: _enter,
          onChanged: (v) => setState(() => _enter = v ?? false),
        ),
        TextField(
          controller: _punctuation,
          maxLength: 14,
          decoration: const InputDecoration(labelText: 'Extra delimiters'),
        ),
      ],
    ),
    actions: [
      TextButton(
        onPressed: () => Navigator.pop(context),
        child: const Text('Cancel'),
      ),
      FilledButton(
        onPressed: () => Navigator.pop(
          context,
          (_space ? ' ' : '') + (_enter ? '\n' : '') + _punctuation.text,
        ),
        child: const Text('Save'),
      ),
    ],
  );
}

class ProofreadingModelCard extends StatefulWidget {
  const ProofreadingModelCard({super.key});

  @override
  State<ProofreadingModelCard> createState() => _ProofreadingModelCardState();
}

class _ProofreadingModelCardState extends State<ProofreadingModelCard> {
  Map<String, dynamic> _model = {};
  Timer? _timer;

  @override
  void initState() {
    super.initState();
    unawaited(_refresh());
  }

  Future<void> _refresh() async {
    try {
      final state = await _native.invokeMapMethod<String, dynamic>('aiStatus');
      if (!mounted || state == null) return;
      setState(() => _model = state);
      _timer?.cancel();
      if (state['downloading'] == true) {
        _timer = Timer(const Duration(milliseconds: 500), _refresh);
      }
    } on PlatformException {
      // The app may be switching activities.
    }
  }

  Future<void> _action(String method, [Object? argument]) async {
    try {
      await _native.invokeMethod<void>(method, argument);
      await _refresh();
    } on PlatformException catch (error) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(error.message ?? 'Model operation failed.')),
      );
    }
  }

  Future<void> _delete() async {
    if (await confirmAction(
          context,
          'Delete proofreading model?',
          'You can download it again from Models.',
          'Delete',
        ) &&
        mounted) {
      await _action('deleteAiModel');
    }
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final installed = _model['installed'] == true;
    final downloading = _model['downloading'] == true;
    final progress =
        (_model['progress'] as num?)?.toDouble().clamp(0.0, 1.0) ?? 0;
    final available = (_model['availableBytes'] as num?)?.toDouble();
    final error = _model['error'] as String?;
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Offline proofreading',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const Text('Qwen2.5 1.5B Instruct · 1.12 GB · Recommended'),
            const SizedBox(height: 8),
            const Text(
              'Long-press the floating mic to proofread the selected text or focused field. Long-press again to cancel.',
            ),
            if (downloading) ...[
              const SizedBox(height: 8),
              LinearProgressIndicator(value: progress.toDouble()),
              Text('${(progress * 100).floor()}%'),
            ],
            if (installed)
              SwitchListTile(
                contentPadding: EdgeInsets.zero,
                title: const Text('Proofread from floating mic'),
                value: _model['enabled'] == true,
                onChanged: (enabled) =>
                    _action('enableFocusedCorrection', enabled),
              ),
            if (installed) const Text('Installed and selected'),
            if (available != null)
              Text(
                '${(available / 1000000000).toStringAsFixed(1)} GB available',
              ),
            if (error != null)
              Text(
                error,
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            Align(
              alignment: Alignment.centerRight,
              child: downloading
                  ? TextButton(
                      onPressed: () => _action('cancelAiDownload'),
                      child: const Text('Cancel download'),
                    )
                  : installed
                  ? TextButton(
                      onPressed: _delete,
                      child: const Text('Delete model'),
                    )
                  : FilledButton.tonal(
                      onPressed: () => _action('downloadAiModel'),
                      child: Text(
                        error == null ? 'Download model' : 'Retry download',
                      ),
                    ),
            ),
          ],
        ),
      ),
    );
  }
}
