import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:traccar_client_sdk/traccar_client_sdk.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('traccar_client_sdk');
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final pressed = DateTime.fromMillisecondsSinceEpoch(1798022400123);

  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  Future<RaisedAlarm?> raise() => TraccarClientSdk().raiseAlarm('sos-injury', time: pressed, wait: const Duration(seconds: 45));

  test('raiseAlarm sends the name, the time to the millisecond and the wait, and reads how the alarm stands', () async {
    MethodCall? sent;
    Object? answer = {'sentAt': null, 'hasPlace': true, 'dropped': false};
    messenger.setMockMethodCallHandler(channel, (call) async {
      sent = call;
      return answer;
    });
    final waiting = await raise();
    expect(sent!.method, 'raiseAlarm');
    expect(sent!.arguments, {'name': 'sos-injury', 'time': 1798022400123, 'waitSeconds': 45});
    expect((waiting!.sentAt, waiting.hasPlace, waiting.dropped), (null, true, false));
    answer = {'sentAt': 1798022405000, 'hasPlace': false, 'dropped': false};
    final done = await raise();
    expect((done!.sentAt, done.hasPlace), (DateTime.fromMillisecondsSinceEpoch(1798022405000), false));
    answer = {'sentAt': null, 'hasPlace': false, 'dropped': true};
    expect((await raise())!.dropped, isTrue);
  });

  test('raiseAlarm gives null when nothing was raised: no tracker, or a platform that does not keep alarms (iPhone)', () async {
    messenger.setMockMethodCallHandler(channel, (call) async => null);
    expect(await raise(), isNull);
    messenger.setMockMethodCallHandler(channel, null);
    expect(await raise(), isNull);
  });
}
