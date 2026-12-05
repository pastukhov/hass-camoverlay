package com.local.camoverlay;

import org.json.JSONObject;

public final class HaDiscoveryTest {
  public static void main(String[] args) throws Exception {
    String base = "camoverlay/synthetic/v2/";
    String availability = "camoverlay/synthetic/availability";
    String payload = HaDiscovery.payload("synthetic", "Living room", "1.3.0", base, availability);
    if (args.length == 1 && "--json".equals(args[0])) {
      System.out.println(payload);
      return;
    }
    JSONObject config = new JSONObject(payload);
    JSONObject renamed = new JSONObject(HaDiscovery.payload("synthetic", "Hall", "1.3.0", base, availability));
    check(HaDiscovery.topic("synthetic").equals("homeassistant/device/camoverlay_synthetic/config"), "scoped topic");
    check(config.getString("availability_topic").equals(availability), "uses canonical Last Will topic");
    check(config.getJSONObject("dev").getJSONArray("identifiers").toString().equals(
        renamed.getJSONObject("dev").getJSONArray("identifiers").toString()), "display name leaves identity stable");
    check(renamed.getJSONObject("dev").getString("name").equals("Hall"), "name change reaches discovery");
    JSONObject components = config.getJSONObject("cmps");
    check(components.length() == 5 && components.getJSONObject("revision").getString("p").equals("sensor"),
        "four switches, one diagnostic sensor");
    for (String id : new String[]{"clock", "background", "notices", "fixed"}) {
      JSONObject toggle = components.getJSONObject(id);
      check(toggle.getString("command_topic").equals(base + "command")
          && toggle.getString("state_topic").equals(base + "state")
          && toggle.getString("json_attributes_topic").equals(base + "state")
          && toggle.getInt("qos") == 1 && !toggle.getBoolean("retain") && !toggle.getBoolean("optimistic"),
          "the switch uses existing state and QoS 1 v2 commands");
      check(toggle.getString("command_template").contains("this.attributes.revision"),
          "templates protect against overwriting a newer revision");
    }
    System.out.println("Home Assistant device discovery topic, stable identity and v2 switch configuration checks passed");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) throw new AssertionError(reason);
  }
}
