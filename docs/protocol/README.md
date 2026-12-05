# CamOverlay MQTT v2

Use `camoverlay/<device>/v2/` for the MQTT v2 exchange. `<device>`, `client_id` and `request_id` contain 1–64 ASCII letters, digits, underscores or hyphens. The TV remains the only writer of its state and capabilities.

| Topic | QoS | Retain | Publisher |
| --- | --- | --- | --- |
| `camoverlay/<device>/v2/command` | 1 | No | The controller |
| `camoverlay/<device>/v2/private` | 1 | No | The private mirroring client on the TLS listener |
| `camoverlay/<device>/v2/state` | 1 | Yes | The TV |
| `camoverlay/<device>/v2/capabilities` | 1 | Yes | The TV |
| `camoverlay/<device>/v2/reply/<client_id>` | 1 | No | The TV |
| `camoverlay/<device>/availability` | 0 | Yes | The TV and its broker Last Will |

Availability uses the existing topic and the values `online` and `offline`. MQTT 3.1.1 provides a single Last Will per connection, so both versions share the same topic. The full topic appears in `availability_topic` in capabilities. Cached state is usable for display while the TV is offline. For a live response, subscribe to your personal reply topic and send `state.get` with a fresh request ID. The TV republishes its state and capabilities on reconnect. A broker PUBACK confirms wire delivery to the broker. The application's outcome arrives separately on the reply topic. On a timeout, retry with the **same request envelope** while its deadline remains valid. Maintain a distinct `client_id` and use a fresh request ID for every new request. Retained command replays and QoS 0 v2 commands are rejected or ignored. A live MQTT 3.1.1 subscriber cannot detect whether the publisher requested retention because the broker clears the flag. Publishers and broker policy must keep this command topic non-retained.

`expires_at_ms` is the TV's wall-clock deadline in Unix milliseconds. The TV accepts deadlines at most five minutes ahead. Replies report `applied`, `conflict`, `rejected` or `unsupported` and the associated TV revision. Stable error codes include `expired`, `revision_required`, `revision_mismatch`, `queue_full`, `request_limit`, `state_unavailable`, `storage_failed`, `private_topic_required`, and `unknown_action`. For a conflict, read the current state and submit a fresh request only after the user has reviewed the new revision. The TV keeps a result for each admitted mutation until 30 seconds after the command deadline, limited to 512 unexpired results. A retry already in the ledger returns the original reply and revision, including after a restart. Late duplicates with their original deadline cannot reapply. State, revision and the result of a stored mutation are committed together in one app-private SQLite row. A crash during an ephemeral action can return `interrupted` on replay. The TV records this status before passing the action to the display so it cannot redisplay the payload on restart. The transport caps a packet at 768 KiB and the TV caps its public state at 192 KiB.

Schemas describe the [command envelope](command-v2.schema.json), [response](reply-v2.schema.json), [retained state](state-v2.schema.json), and [capabilities](capabilities-v2.schema.json). The [synthetic fixture](examples-v2.json) includes a clock setting, its reply, and the resulting state. The clock field is a fixture time for tests.

## Commands

| Action | `data` | Expected revision |
| --- | --- | --- |
| `state.get` | `{}` | Optional |
| `settings.patch` | A JSON Merge Patch containing display settings | Required |
| `fixed.upsert` | Indicator fields and `id` | Required |
| `fixed.remove` | `{ "id": "..." }` | Required |
| `preset.save` | `{ "id": "...", "name": "...", "settings": {...}, "fixed": {...} }` | Required |
| `preset.apply` / `preset.remove` | `{ "id": "..." }` | Required |
| `notice.upsert` | Card fields and `id` | Optional |
| `notice.remove` | `{ "id": "..." }` | Optional |
| `preview.show` | `{ "settings": {...}, "notice": {...}, "duration_ms": 10000 }` | Optional |
| `preview.clear` | `{}` | Optional |

Each applied durable command advances `revision`. Expiration of a fixed item also advances it. The state contains `settings`, `fixed` and `presets`, keyed by ID for the last two. For a fixed item, set `duration_ms` (at most 30 days) or `expires_at_ms` to set its deadline. The TV stores an absolute deadline and removes expiration when a patch sets `expires_at_ms` to `null`. Fixed items have no deadline when newly created without expiration. Presets save the current settings when `settings` is omitted. The optional fixed map supplies perpetual indicator templates, including an explicit empty map to clear indicators on apply. Omit it to preserve the current indicators. Saving a preset does not activate it. Preview settings override the active settings temporarily. `duration_ms` is limited to 30 seconds for previews and 120 seconds for ordinary cards. The command deadline also bounds their lifetime.

Settings include `enabled`, `notices_enabled`, `fixed_enabled`, `mqtt_banner`, `burn_in_shift`, `debug`, `device_name`, and the `clock`, `background`, `notice`, and `media` objects. Clock fields include `enabled`, `format` (`12h`, `24h`), `font` (`sans`, `serif`, `mono`), `size_sp`, `color`, `corner`, `opacity` and `margin_dp`. Background fields include `enabled`, `color` and `opacity`. Card and preset fields can override `layout` (`regular`, `compact`, `icon`), `corner` (`tl`, `tr`, `bl`, `br`), `font`, `margin_dp`, `padding_dp`, `width_dp`, `title_sp`, `text_sp`, `text_color`, `background_color`, `border_color`, `border_dp`, `shape` (`square`, `rounded`, `pill`), `opacity`, and `show_title`, `show_text`, `show_source`, `show_image`. Colors are `#RRGGBB` or `#AARRGGBB`. Opacity is a number from 0 to 1. Cards take `title`, `text`, `source`, `icon`, `small_icon`, `icon_color`, and `image` (an MDI name). `image_jpeg_base64` or `image_url` attaches a temporary photo. HTTPS URLs must match an exact origin in `media.image_origins`. The renderer recognizes network JPEG, PNG and WebP, or inline JPEG. The legacy intercom HLS path remains available through v1. General v2 video formats are currently reported unavailable.

## Broker access

Give each TV a distinct login allowed to subscribe only to its own command topics and trusted HLS origin. Give it publish permissions for its own state, capabilities, replies, availability (including Last Will), and v1 notice status. Give each controller a distinct login allowed to publish to the command topics of its assigned TVs, and subscribe to those TVs' capabilities, state and availability and to the reply topics with its own client ID. Legacy event publisher roles need the designated v1 `cmd` and notice status permissions. Restrict broad subscriptions and unauthorized retained writes on the broker. Control of a publishing ACL on a shared `command` topic grants the trusted controller the corresponding TV settings permissions. The JSON `client_id` routes replies and is not an authenticated user identity. Keep administrative credentials outside this topic. Check the same permissions with exact and wildcard subscriptions in broker acceptance testing.

Phone mirroring publishes `notice.upsert` and `notice.remove` on the exact `camoverlay/<device>/v2/private` topic with `private: true`. The ordinary command topic rejects that flag. A TV subscribes to the private topic only after a verified TLS connection with locally configured credentials and advertises `private_topic` and `features.private_notices` only after a successful QoS 1 SUBACK. Configure the private namespace with listener-scoped broker authentication and ACLs. Require TLS for both publishing and subscribing, and deny the exact private topic to identities connecting over plaintext, including through wildcard subscriptions. Restrict publish access to the matching phone mirroring identity and subscribe access to that TV. Use distinct accounts for the plaintext event publishers. Verify policy with both a TLS client and an authenticated plaintext client. The private payload is visible to the broker and never belongs in broker capture or debug logs. A TV reply confirms reachability. Verify exact and broad ACL enforcement separately.

The TV requires TLS 1.2 or newer and a certificate Subject Alternative Name matching the broker name or IP. Its TLS settings can use the platform trust store or load a broker CA with a local PEM file. Private text, temporary image URLs and inline photos are never persisted by the TV or sent back in its replies. `mqtt_tls` reports the current transport on the TV.

Configure the initial broker, credentials and CA locally on the TV. Remote broker migration is unavailable. The v2 command route never processes migration credentials and reports an unsupported action. The existing v1 plaintext broker profile remains usable for ordinary local control.

## Optional Home Assistant discovery

Enable `ha_discovery` in a `settings.patch` to offer clock, background, notifications and fixed indicator switches and a revision sensor. Use a Home Assistant release that supports MQTT device discovery and `this` in MQTT switch command templates. Give the TV's broker identity write access to `homeassistant/device/camoverlay_<device>/config` and the Home Assistant MQTT identity read access to that topic and to the TV's retained state and availability. Home Assistant's switches publish QoS 1 `settings.patch` to the same `v2/command` topic with their own last-read state revision. Switches display the TV's confirmed values. If a simultaneous change to that TV wins, the live state refreshes and the switch can be used again. Home Assistant uses its own clock to issue the 30-second command deadline. No additional write topics are needed for toggles. HA's identity only needs the `reply/homeassistant` read permission if automations monitor application replies.

The TV publishes a single retained configuration. The broker replays it to Home Assistant when it starts. Set `device_name` to update the discovered name with the same stable identifiers. Set `ha_discovery` to `false` before removing a device ID or broker profile. The TV will publish a retained empty payload to clear the old configuration, and retry publication after reconnect if required. If the device is already gone, remove that retained configuration on its old broker. The discovery prefix is `homeassistant`.
