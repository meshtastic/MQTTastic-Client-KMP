# MQTTastic Sample App

A Compose Multiplatform demo app showcasing the **MQTTastic** MQTT 5.0 client library. Runs on Android, iOS, Desktop (JVM), and Web (wasmJs).

## Screenshots

> Screenshots coming soon.

## Prerequisites

- **JDK 21**
- **An MQTT 5.0 broker** (e.g., [Mosquitto 2.x](https://mosquitto.org/))

### Quick Broker Setup

```bash
docker run -d --name mosquitto -p 1883:1883 -p 9001:9001 \
  eclipse-mosquitto:2 mosquitto -c /mosquitto-no-auth.conf
```

- **Port 1883** — TCP (Desktop, Android, iOS)
- **Port 9001** — WebSocket (browser / wasmJs target)

## Running the Sample

### Desktop (JVM)

```bash
./kotlin run -m desktop-app
```

### Android

```bash
./kotlin run -m android-app
```

Needs a connected device or running emulator.

### Web (wasmJs)

```bash
./kotlin run -m web-app
```

> **Note:** The browser target connects via WebSocket. Change the broker URI to `ws://localhost:9001` in the app.

### iOS

There is no iOS app module and no framework. `sample/shared` compiles for iosArm64 and iosSimulatorArm64 and keeps `MainViewController` in `src@ios` for an Xcode wrapper you supply.

## What It Demonstrates

| API | Description |
|-----|-------------|
| `MqttClient("id") { ... }` | Factory DSL with config builder |
| `will { ... }` | Nested DSL for Last Will and Testament |
| `defaultQos` / `defaultRetain` | Client-level publish defaults |
| `MqttLogger.println()` | Built-in console logging |
| `MqttEndpoint.parse(uri)` | URI-based endpoint parsing |
| `client.connect(endpoint)` / `client.close()` | Lifecycle management |
| `client.subscribe(topicFilter, qos)` | Topic subscriptions |
| `client.publish(topic, payload)` | Convenience publish |
| `client.connectionState` | Reactive `StateFlow` for connection status |
| `client.messages` | Reactive `SharedFlow` for incoming messages |
| `messagesForTopic(topic)` | Filtered message flow |
| `PublishProperties` | MQTT 5.0 publish properties (content type, user properties, etc.) |

## Project Structure

```
sample/
├── README.md
├── shared/                           # kmp/lib: shared Compose UI + view model
│   ├── module.yaml                   # platforms: jvm, android, iosArm64, iosSimulatorArm64, wasmJs
│   ├── src/org/meshtastic/mqtt/sample/
│   │   ├── App.kt                    # Shared Compose UI
│   │   ├── MqttSampleViewModel.kt    # State management
│   │   └── PlatformTransport.kt      # expect: which transports this platform has
│   ├── src@android/, src@jvm/, src@wasmJs/   # PlatformTransport actuals
│   ├── src@ios/MainViewController.kt # iOS entry point
│   └── test/
├── android-app/                      # android/app: MainActivity, manifest, res/
├── desktop-app/                      # jvm/app, mainClass MainKt
└── web-app/                          # wasm-js/app: Main.kt, resources/index.html
```

## Broker Configuration Notes

- **Desktop / Android / iOS** — Use TCP: `tcp://localhost:1883` or `tcp://broker.example.com:1883`
- **Web (wasmJs)** — Must use WebSocket: `ws://localhost:9001` (browsers cannot open raw TCP sockets)
- **TLS** — Use `ssl://` for TCP+TLS or `wss://` for WebSocket+TLS
