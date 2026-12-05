# CamOverlay Intercom for Android TV

CamOverlay subscribes to `camoverlay/<device>/cmd` and displays notices and camera overlays over the current app. The TV fork installs as `com.local.camoverlay.intercom` and uses the launcher label **CamOverlay Домофон**.

## Configure the TV

1. Open CamOverlay and grant **Display over other apps**.
2. Enter the MQTT broker host, port, login, and device name. The device name selects the MQTT topic suffix. A camera URL is optional for the legacy `pip` and `full` commands.
3. Save and restart. Check that the service reports MQTT connected. On TVs that require an autostart setting, enable it for CamOverlay in the device settings.

Grant the TV MQTT identity read access to its `cmd` and `hls_origin` topics and write access to its `availability`, `state`, and `notice_status` topics. Publishers need write access to their target TVs’ exact `cmd` topics. Give write access to `hls_origin` to the provisioning identity.

For live video, publish a retained UTF-8 origin such as `http://broker.example:19846` to `camoverlay/<device>/hls_origin` using a provisioning identity. The HLS host must match the configured broker host. A live update takes effect as it arrives. A zero-byte retained publication clears both the TV’s origin and the broker’s retained value. The TV also clears its current origin after a malformed, oversized, or different-host update and reloads the origin on each connection. Text and JPEG notices work before the TV receives a valid HLS origin.

## MQTT notices

Publish `notify` on the exact command topic with QoS 0 and retain disabled. `event_at_ms` and `expires_at_ms` are Unix milliseconds. Use synchronized clocks. Keep `source`, `event_id`, and `event_at_ms` consistent for different stages of the same event. Keep the same `expires_at_ms` for `ring` and `video`.

| Field | Value |
| --- | --- |
| `action`, `v` | `"notify"`, `1` |
| `kind` | `"result"`, `"ring"`, or `"video"` |
| `source`, `event_id` | Printable ASCII identifiers, up to 128 characters each |
| `event_at_ms`, `expires_at_ms` | Event time and absolute deadline |
| `duration_ms` | Presentation limit from receipt, 1–120000 ms, bounded by the absolute deadline |
| `title`, `message` | Required title up to 120 characters, optional body up to 500 characters |
| `image_b64` | Optional JPEG for `result`, up to 512 KiB and 2 megapixels |
| `video_url` | Required for `video`, using the origin from MQTT and `/<32 hex>/live.m3u8` path |

HLS URLs use the provisioned scheme, host, and effective port without credentials, query, or fragment. Provision a trusted RingHls server that serves session-local segment paths. The player follows the playlist from that server.

The app drops retained replays and expired commands. The MQTT packet cap is 768 KiB. An invalid JPEG falls back to text. Notices received while the screen is off are skipped, and turning the screen off closes open notices and their video.

The non-retained `notice_status` topic reports `event_id`, `kind`, and `status`, with an optional fixed `reason`. Statuses are `window_attached`, `first_frame`, `skipped`, `closed`, and `media_error`. `first_frame` comes from the device’s native video rendering callback. `window_attached` also covers updates to the attached window for the same event.

## Build and sign on Linux

Use JDK 17, Android SDK Platform 34, and Android Build Tools 34.0.0. Set `JAVA_HOME` if JDK 17 is not first on `PATH`. Keep the signing keystore outside the checkout and reuse it for upgrades.

```bash
keytool -genkeypair -storetype PKCS12 -keyalg RSA -keysize 3072 -validity 10000 \
  -dname 'CN=CamOverlay Intercom' -alias camoverlay-intercom -keystore "$HOME/camoverlay-intercom.p12"
export CAMOVERLAY_KEYSTORE="$HOME/camoverlay-intercom.p12"
read -rsp 'Signing password: ' CAMOVERLAY_KS_PASS
printf '\n'
export CAMOVERLAY_KS_PASS
./android/build.sh
unset CAMOVERLAY_KS_PASS
```

`build.sh` accepts an optional output APK path and defaults to `android/build/camoverlay-intercom.apk`. It verifies the signature, ZIP alignment, application ID, and effective Android SDK versions of 17 (min) and 30 (target). To use a nonstandard SDK layout, set `CAMOVERLAY_ANDROID_JAR` and `CAMOVERLAY_BUILD_TOOLS`.

The PowerShell entry points in this directory use the corresponding SDK/JDK environment variables and an external signing key. The TV entry point uses `AndroidManifest.xml`; the phone entry point uses `AndroidManifest.phone.xml`.

## Host checks

Run `./android/tests/run.sh` with `CAMOVERLAY_JSON_JAR` pointing to an Android `org.json` JVM implementation, such as `com.vaadin.external.google.android:android-json:0.0.20131108.vaadin1`. Set the SDK path as for the build. These checks cover MQTT framing, retained configuration and live updates, reconnect, notice validation, and event ordering. Check overlay permission, physical visibility, JPEG rendering with Android's decoder, HLS playback, and screen-off behavior on the TV.
