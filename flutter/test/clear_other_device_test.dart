import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:traccar_client_sdk/traccar_client_sdk.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('traccar_client_sdk');
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test('clearOtherDevice sends the new ID and gives back whether anything was cleared; no answer reads as false', () async {
    MethodCall? sent;
    Object? answer = true;
    messenger.setMockMethodCallHandler(channel, (call) async {
      sent = call;
      return answer;
    });
    expect(await TraccarClientSdk().clearOtherDevice('B'), isTrue);
    expect(sent!.method, 'clearOtherDevice');
    expect(sent!.arguments, {'deviceId': 'B'});
    answer = null;
    expect(await TraccarClientSdk().clearOtherDevice('B'), isFalse);
  });
}
