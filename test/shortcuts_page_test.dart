import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:voicetype/writing_tools.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('voicetype/native');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  testWidgets(
    'adds and searches shortcuts using the native bridge in dark mode',
    (tester) async {
      final entries = <Map<dynamic, dynamic>>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'shortcutState':
            return <String, dynamic>{
              'backup': jsonEncode({'shortcuts': entries}),
              'enabled': true,
              'delimiters': ' \n',
            };
          case 'saveShortcut':
            entries.add(call.arguments as Map);
        }
        return null;
      });

      await tester.pumpWidget(
        MaterialApp(theme: ThemeData.dark(), home: const ShortcutPage()),
      );
      await tester.pumpAndSettle();
      expect(find.text('0 saved shortcuts'), findsOneWidget);
      await tester.tap(find.text('Add shortcut'));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextFormField).at(0), 'addr');
      await tester.enterText(find.byType(TextFormField).at(1), 'Street\nCity');
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();
      expect(find.text('1 saved shortcuts'), findsOneWidget);
      expect(find.text('Street\nCity'), findsOneWidget);
      await tester.enterText(find.byType(TextField), 'nonexistent');
      await tester.pumpAndSettle();
      expect(find.text('No shortcuts match your search.'), findsOneWidget);
    },
  );
}
