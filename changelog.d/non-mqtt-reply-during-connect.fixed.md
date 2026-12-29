- `TcpTransport` stops at a first byte no MQTT packet starts with, instead of reading a length out
  of a reply that is not MQTT. `connect()` to an HTTP, SSH or TLS port fails at once with
  `MqttException.ProtocolError` and `ReasonCode.MALFORMED_PACKET`, without a second attempt as
  MQTT 3.1.1.
