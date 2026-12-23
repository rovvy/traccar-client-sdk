import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:traccar_client_sdk/traccar_client_sdk.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('status events from Android become TrackerStatus values, missing fields as null or false', () async {
    const channel = EventChannel('traccar_client_sdk/status');
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockStreamHandler(
      channel,
      MockStreamHandler.inline(onListen: (args, sink) {
        sink.success({
          'enabled': true,
          'startedAt': 1699999999000,
          'paused': false,
          'lastPositionTime': 1700000000000,
          'lastLatitude': 45.8,
          'lastLongitude': 24.15,
          'lastFixTime': 1700000000500,
          'lastUploadTime': 1700000001000,
          'lastUploadCode': 200,
          'lastSentTime': 1700000001000,
          'waitingForNetwork': true,
          'noAnswerSince': 1700000002000,
          'pending': 2,
          'profile': 'eco',
          'testTaken': 2,
        });
        sink.success({'enabled': false});
      }),
    );
    final events = await TraccarClientSdk().status.take(2).toList();
    expect(events[0].enabled, isTrue);
    expect(events[0].startedAt, 1699999999000);
    expect(events[0].lastLatitude, 45.8);
    expect(events[0].lastUploadCode, 200);
    expect(events[0].pending, 2);
    expect(events[0].lastFixTime, 1700000000500);
    expect(events[0].waitingForNetwork, isTrue);
    expect(events[0].noAnswerSince, 1700000002000);
    expect(events[0].profile, 'eco');
    expect(events[0].testTaken, 2);
    expect(events[1].enabled, isFalse);
    expect(events[1].startedAt, isNull);
    expect(events[1].lastSentTime, isNull);
    expect(events[1].pending, isNull);
    expect(events[1].lastFixTime, isNull);
    expect(events[1].waitingForNetwork, isNull);
    expect(events[1].profile, isNull);
    expect(events[1].testTaken, isNull);
  });

  test('battery profiles go to Android with every field; none by default', () async {
    const channel = MethodChannel('traccar_client_sdk');
    final calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
    await TraccarClientSdk().setConfig(const Config(serverUrl: 'https://example.com', deviceId: '1', batteryProfiles: [
      BatteryProfile(name: 'eco', enterPercent: 30, leavePercent: 40, intervalSeconds: 120, heartbeatIntervalSeconds: 600, withBatterySaver: true),
    ]));
    await TraccarClientSdk().setConfig(const Config(serverUrl: 'https://example.com', deviceId: '1'));
    final args = calls.map((c) => c.arguments as Map).toList();
    expect(args[0]['batteryProfiles'], [
      {'name': 'eco', 'enterPercent': 30, 'leavePercent': 40, 'intervalSeconds': 120, 'heartbeatIntervalSeconds': 600, 'withBatterySaver': true},
    ]);
    expect(args[1]['batteryProfiles'], isEmpty);
  });
}
