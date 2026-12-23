import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:traccar_client_sdk/traccar_client_sdk.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('traccar_client_sdk');
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final sdk = TraccarClientSdk();
  final pressed = DateTime.fromMillisecondsSinceEpoch(1798022400123);
  final calls = <MethodCall>[];

  void answers(Object? answer) => messenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call);
        return answer;
      });

  setUp(calls.clear);
  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  Future<RaisedAlarm?> ask() => sdk.raisedAlarm(time: pressed, wait: const Duration(seconds: 45));

  test('raiseAlarm sends the name and the time to the millisecond; false when there is no tracker', () async {
    answers(true);
    expect(await sdk.raiseAlarm('sos-injury', time: pressed), isTrue);
    expect(calls.single.method, 'raiseAlarm');
    expect(calls.single.arguments, {'name': 'sos-injury', 'time': 1798022400123});
    answers(false);
    expect(await sdk.raiseAlarm('sos-injury', time: pressed), isFalse);
  });

  test('raisedAlarm asks with the time and the wait, and reads how the alarm stands', () async {
    answers({'sentAt': null, 'hasPlace': true, 'dropped': false});
    final waiting = await ask();
    expect(calls.single.method, 'raisedAlarm');
    expect(calls.single.arguments, {'time': 1798022400123, 'waitSeconds': 45});
    expect((waiting!.sentAt, waiting.hasPlace, waiting.dropped), (null, true, false));
    answers({'sentAt': 1798022405000, 'hasPlace': false, 'dropped': false});
    final sent = await ask();
    expect((sent!.sentAt, sent.hasPlace), (DateTime.fromMillisecondsSinceEpoch(1798022405000), false));
    answers({'sentAt': null, 'hasPlace': false, 'dropped': true});
    expect((await ask())!.dropped, isTrue);
    answers(null);
    expect(await ask(), isNull);
  });

  test('a platform that does not keep alarms (iPhone) raises nothing and knows of none', () async {
    expect(await sdk.raiseAlarm('sos-injury', time: pressed), isFalse);
    expect(await ask(), isNull);
  });
}
