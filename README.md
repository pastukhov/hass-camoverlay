# CamOverlay

[Русский](README.ru.md)

CamOverlay displays intercom cards, images and live HLS video over the current app on Android TV. The Android phone app is a remote control. Both connect directly to an MQTT broker, so Home Assistant is optional.

## Install or update

Download the APK for your device from [GitHub Releases](https://github.com/pastukhov/hass-camoverlay/releases/latest).

| Device | APK | Minimum Android |
| --- | --- | --- |
| Android TV | [CamOverlay-TV.apk](https://github.com/pastukhov/hass-camoverlay/releases/latest/download/CamOverlay-TV.apk) | 4.2 (API 17) |
| Android phone | [CamOverlay-Remote.apk](https://github.com/pastukhov/hass-camoverlay/releases/latest/download/CamOverlay-Remote.apk) | 8.0 (API 26) |

Install the APK with Android's package installer. If the TV accepts APKs only from USB, copy the TV APK to a drive and open it from the TV's file manager. For updates, [open CamOverlay directly in Komi Store](https://komistore.app/app/?repo=pastukhov%2Fhass-camoverlay) and choose the APK for your device. In [Obtainium](https://github.com/ImranR98/Obtainium), add `https://github.com/pastukhov/hass-camoverlay`. In Obtainium, you can filter by `CamOverlay-TV\.apk$` or `CamOverlay-Remote\.apk$`.

Install updates over the existing fork app to keep its settings. The TV uses package `com.local.camoverlay.intercom` and the remote uses `com.local.camoverlay.remote`.

## Connect the TV and phone

1. Open CamOverlay on the TV and grant **Display over other apps**. Enter the MQTT broker host, port, credentials and a unique TV ID. Save and check that MQTT is connected. Enable autostart in the TV settings if your device requires it.
2. Open **Show QR for the remote** on the TV. Add the TV in CamOverlay Remote by scanning the QR or entering its MQTT ID manually. Use the phone's own broker credentials. The QR contains the broker address, port, TLS flag and TV ID.
3. In **Control** on the phone, choose the TV and send a test card. An application reply confirms that the TV applied the command.

CamOverlay Remote controls clocks, background dimming, fixed indicators, temporary cards and presets over [MQTT v2](docs/protocol/README.md). Notification mirroring is optional and requires Android notification access, TLS and broker permissions for the private topic. See [phone setup and ACLs](remote/README.md).

## Connect an intercom stream

The TV reads the trusted HLS origin from the retained topic `camoverlay/<device>/hls_origin`. Publish the origin as UTF-8 text, for example `http://broker.example:19846`. The origin host must match the configured MQTT broker host. The TV connects to the HLS server to fetch video.

Publish intercom cards and HLS session commands on `camoverlay/<device>/cmd` with retention disabled. For payloads, permissions and playback status, see the [TV guide](android/README.md#mqtt-notices).

## Release builds

Pushing a stable version tag runs the tests, signs both APKs and publishes the release on GitHub. Both APKs use the tag version and keep their signing certificates. See the [release workflow](release/README.md).

## Documentation

- [TV setup, MQTT v1 and local build](android/README.md)
- [Android remote, pairing and notification mirroring](remote/README.md)
- [MQTT v2 topics, permissions and schemas](docs/protocol/README.md)
- [Android release workflow](release/README.md)
- [Original Home Assistant integration, service examples and screenshots](docs/upstream.md)

[MIT License](LICENSE)
