# Sonicare Android Gateway

Android gateway for **Philips Sonicare HX7410/02** toothbrushes using Bluetooth Low Energy (BLE).

The application connects to the toothbrush directly from an Android phone, reads the Condor V4 BLE data, and publishes telemetry to an MQTT broker. Home Assistant can consume the data through the community `philips_sonicare_ble` integration.

## Why this project?

This is useful when the Home Assistant host or its Bluetooth adapter is outside the toothbrush's BLE range.

**Sonicare HX7410 → BLE → Android phone → Wi-Fi/MQTT → Home Assistant**

The phone acts as a mobile BLE-to-MQTT gateway.

## Current version

**v0.1.36** (release candidate)

This version includes:

- Automatic BLE scanning and reconnect
- Condor V4 handshake and live subscriptions
- Battery, routine, brush-head and handle telemetry
- MQTT connection using HiveMQ MQTT Client
- MQTT gateway contract for the Home Assistant integration
- Optional legacy Home Assistant MQTT Discovery
- Retained state and Home Assistant sensor configuration
- Foreground service for an ongoing BLE connection
- Bounded partial wake lock to keep an active GATT session working with the screen off
- Automatic reconnect/search; no manual Scan/Connect buttons required

## Home Assistant integration

This gateway is designed to work with the community **Philips Sonicare BLE Home Assistant integration**:

https://github.com/mtheli/philips_sonicare_ble

The Android gateway owns the BLE connection and Condor session. It publishes the brush state and change indications over MQTT; the Home Assistant integration consumes those topics and creates the entities.

### MQTT gateway topics

For each bonded brush, the gateway publishes under:

`sonicare_gateway/<id>/`

The `<id>` is the bonded Bluetooth address in lowercase without colons. The gateway uses the stable address of the bonded device rather than the rotating address seen in BLE advertisements.

The main topics are:

- `status` — gateway availability (`online` / `offline`)
- `info` — brush and gateway information used by Home Assistant discovery
- `link` — BLE connection and Condor session state
- `state/<product>/<port>` — retained full state of a port
- `ind/<product>/<port>` — live change indications
- `cmd` — requests from Home Assistant to the gateway
- `resp` — responses to those requests

The gateway contract, including payloads, ordering and supported commands, is documented in the upstream project:

[MQTT gateway contract](https://github.com/mtheli/philips_sonicare_ble/blob/master/docs/MQTT_GATEWAY.md)

### Legacy MQTT Discovery

The app also retains its older, built-in Home Assistant MQTT Discovery sensors under the configurable legacy base topic (default: `sonicare/hx7410`). This option is enabled by default for backward compatibility.

**When using the `philips_sonicare_ble` integration, disable “Legacy discovery” in the app's MQTT settings.** The integration creates entities from the gateway topics itself; leaving the legacy discovery enabled creates duplicate entities for the same brush.

If you use the app without the community integration, you can leave legacy discovery enabled.

## MQTT configuration

The gateway supports:

- MQTT host and port
- Username/password authentication
- Optional TLS
- Configurable legacy base topic
- Optional legacy Home Assistant MQTT Discovery

Do not commit real MQTT credentials to the repository.

## Screen-off operation

The app runs its BLE connection in an Android foreground service. While a GATT session is active, it uses a bounded `PARTIAL_WAKE_LOCK` so Android can keep the BLE session running when the display is off. The wake lock is refreshed in a throttled manner and has a timeout as a safety limit; it is not intended to keep the phone awake indefinitely.

A Pixel 9 Pro XL test left the phone idle with the display off for more than an hour. After an automatic retry, the gateway connected while Android reported Doze/device-idle state and completed a full 120-second brushing session with the screen locked. The test confirmed an active GATT session in Doze; fresh BLE advertisement discovery after a long idle period is a separate, not-yet-proven case.

## Android application

The project is built with:

- Android SDK 36
- Kotlin
- Java 17
- Gradle 9.5.x
- HiveMQ MQTT Client 1.3.10

Minimum Android version: **Android 8.0 / API 26**.

Tested with a **Google Pixel 9 Pro XL** and Philips Sonicare HX7410/02.

## Architecture

```text
┌─────────────────────────┐
│ Philips Sonicare        │
│ HX7410/02               │
└────────────┬────────────┘
             │ BLE
             ▼
┌─────────────────────────┐
│ Android Gateway         │
│ BLE → Condor V4         │
│ BLE → MQTT              │
│ Foreground service      │
└────────────┬────────────┘
             │ Wi-Fi / MQTT
             ▼
┌─────────────────────────┐
│ MQTT Broker             │
└────────────┬────────────┘
             │ MQTT gateway topics
             ▼
┌─────────────────────────┐
│ Home Assistant          │
│ philips_sonicare_ble    │
└─────────────────────────┘
```

## Development

Clone the repository:

```bash
git clone https://github.com/Marthinek/sonicare-android-gateway.git
cd sonicare-android-gateway
```

Build the debug APK:

```bash
./gradlew clean assembleDebug
```

## Release

The current main-branch release candidate is **v0.1.36**. A tagged stable release will be published separately after the changes are merged and packaged.

See [GitHub Releases](https://github.com/Marthinek/sonicare-android-gateway/releases) for published builds.

## Credits and licensing

This project is licensed under the MIT License. See the [LICENSE](LICENSE) file.

The Condor protocol implementation in this gateway follows and adapts protocol definitions and handling from the community project [philips_sonicare_ble](https://github.com/mtheli/philips_sonicare_ble), maintained by **mtheli**. That project is also MIT-licensed. The upstream copyright and MIT permission notice are retained in this repository's [LICENSE](LICENSE).

Thanks to mtheli for the protocol research and for making the Home Assistant integration open source.

## Issues and support

Please report issues related to the **Android gateway itself** in this repository:

https://github.com/Marthinek/sonicare-android-gateway/issues

This includes Android app problems, BLE scanning/connection, Condor communication on the phone, and MQTT publishing.

For issues specific to the **Home Assistant integration**, its entities, or its Home Assistant-side protocol handling, please use the upstream integration repository:

https://github.com/mtheli/philips_sonicare_ble/issues

## Disclaimer

This is an independent community project and is not affiliated with, endorsed by, or sponsored by Philips. Philips Sonicare is a trademark of Koninklijke Philips N.V.
