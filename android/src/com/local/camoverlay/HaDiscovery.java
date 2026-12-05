package com.local.camoverlay;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Optional Home Assistant device discovery for the same versioned TV settings. */
final class HaDiscovery {
    static final String SETTING = "ha_discovery";

    static String topic(String device) {
        return "homeassistant/device/camoverlay_" + device + "/config";
    }

    static String payload(String device, String name, String firmware, String base, String availability)
            throws JSONException {
        String id = "camoverlay_" + device;
        JSONObject components = new JSONObject()
                .put("clock", toggle(id, "clock", "Clock", "clock", "enabled", false, base))
                .put("background", toggle(id, "background", "Background", "background", "enabled", false, base))
                .put("notices", toggle(id, "notices", "Notifications", null, "notices_enabled", true, base))
                .put("fixed", toggle(id, "fixed", "Fixed indicators", null, "fixed_enabled", true, base))
                .put("revision", component(id, "revision", "sensor", "Revision", base)
                        .put("entity_category", "diagnostic").put("value_template", "{{ value_json.revision }}"));
        JSONObject product = new JSONObject().put("name", name).put("identifiers", new JSONArray().put(id))
                .put("model", "CamOverlay TV").put("sw_version", firmware);
        return new JSONObject().put("dev", product).put("o", new JSONObject().put("name", "CamOverlay"))
                .put("availability_topic", availability).put("cmps", components).toString();
    }

    private static JSONObject component(String id, String field, String platform, String name, String base)
            throws JSONException {
        return new JSONObject().put("p", platform).put("unique_id", id + "_" + field)
                .put("name", name).put("state_topic", base + "state").put("qos", 1);
    }

    private static JSONObject toggle(String id, String field, String name, String section, String key,
                                     boolean enabled, String base) throws JSONException {
        String setting = section == null ? "value_json.settings" : "value_json.settings.get('" + section + "', {})";
        String patch = "{'" + key + "': value == 'ON'}";
        if (section != null) patch = "{'" + section + "': " + patch + "}";
        String command = "{% set issued = now() %}{{ {'v': 2, 'client_id': 'homeassistant', "
                + "'request_id': 'ha-" + field + "-' ~ issued.strftime('%Y%m%d%H%M%S%f') ~ '-' ~ (range(65536) | random), "
                + "'action': 'settings.patch', 'expires_at_ms': ((as_timestamp(issued) * 1000) | int) + 30000, "
                + "'expected_revision': this.attributes.revision | int(-1), 'data': " + patch + "} | to_json }}";
        return component(id, field, "switch", name, base).put("optimistic", false).put("retain", false)
                .put("command_topic", base + "command").put("command_template", command)
                .put("json_attributes_topic", base + "state")
                .put("json_attributes_template", "{{ {'revision': value_json.revision} | to_json }}")
                .put("value_template", "{{ 'ON' if " + setting + ".get('" + key + "', "
                        + (enabled ? "true" : "false") + ") else 'OFF' }}");
    }

    private HaDiscovery() { }
}
