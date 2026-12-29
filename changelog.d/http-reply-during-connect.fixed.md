- `connect()` to a port that answers with HTTP fails with `MqttException.ProtocolError` naming the
  cause, instead of retrying as MQTT 3.1.1 and failing with "Invalid flags for PUBACK".
