---
applyTo: "transport-*/src/**/*.kt,transport-*/src@*/**/*.kt"
---

# Platform Transport Rules

- Transport modules contain ONLY `MqttTransport` implementations and minimal platform primitives required to realize the transport boundary. No protocol logic.
- If you find protocol logic here, move it to `core`.
- `MqttTransport` and `MqttTransportFactory` are public SPI in `core`. `transport-tcp` provides `TcpTransport`/`TcpTransportFactory` (all platforms except js and wasmJs); `transport-ws` provides `WebSocketTransport`/`WebSocketTransportFactory` (all platforms, including js and wasmJs). The consumer picks the factory; there is no expect/actual transport factory.
- Platform code sits in `src@jvm`, `src@android`, `src@native`, `src@apple`, `src@linux`, `src@mingw` and `src@web` (js and wasmJs). `transport-ws`'s `src@cio` (the `cio` alias) holds the single CIO `HttpClient` builder and the TLS trust plumbing.
- **TcpTransport:** Uses `io.ktor:ktor-network` + `io.ktor:ktor-network-tls`.
  - `receive()` must parse the fixed header byte, decode variable-length remaining length, then read exactly that many bytes. Handle partial reads.
  - This is the trickiest code in the project - test TCP framing edge cases thoroughly.
- **WebSocketTransport:** Uses `io.ktor:ktor-client-websockets` with platform-specific engines (CIO on JVM/Android/Apple/Linux, WinHttp on Windows, Js on browser).
  - One binary WebSocket frame = one MQTT packet. The WS layer handles framing.
  - `receive()` reads one frame and returns the complete MQTT packet bytes.
- `MqttTransport.connect()` takes an `MqttEndpoint` sealed class - `MqttEndpoint.Tcp(host, port, tls)` for TCP or `MqttEndpoint.WebSocket(url, protocols)` for WebSocket.
