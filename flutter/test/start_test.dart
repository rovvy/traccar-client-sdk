import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:traccar_client_sdk/traccar_client_sdk.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('traccar_client_sdk');
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test('start is for good; with a number of positions it is a test', () async {
    final calls = <MethodCall>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
    await TraccarClientSdk().start();
    await TraccarClientSdk().start(testPositions: 3);
    expect(calls.map((c) => c.method), ['start', 'start']);
    expect(calls.map((c) => c.arguments), [
      {'testPositions': null},
      {'testPositions': 3},
    ]);
  });
}
