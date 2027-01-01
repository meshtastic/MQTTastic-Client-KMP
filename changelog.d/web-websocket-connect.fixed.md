- `WebSocketTransport` connects on `wasmJs`. Every connection failed with "Max frame size switch is
  not supported in Js engine."
- `WebSocketTransport` offers each entry of `MqttEndpoint.WebSocket.protocols` as its own sub-protocol
  on `js` and `wasmJs`, and a JavaScript error raised while connecting surfaces as
  `MqttException.ConnectionFailed` instead of escaping `connect()`.
