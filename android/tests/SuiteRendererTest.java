package com.local.camoverlay;

import org.json.JSONObject;

public final class SuiteRendererTest {
  public static void main(String[] args) throws Exception {
    validateLayouts();
    keepBackgroundBehindIntercom();
    constrainImageSources();
    replaceAndRemoveNotices();
    prioritizeIntercomAndExpire();
    rejectWhenFull();
    System.out.println("SuiteRendererTest passed");
  }

  private static void validateLayouts() throws Exception {
    JSONObject base = new JSONObject("{\"enabled\":true,\"device_name\":\"Гостиная\","
        + "\"clock\":{\"enabled\":true,\"opacity\":0.7,\"format\":\"24h\",\"corner\":\"tl\"},"
        + "\"background\":{\"enabled\":true,\"color\":\"#99123456\"},"
        + "\"notice\":{\"layout\":\"compact\",\"shape\":\"pill\",\"show_source\":false}}");
    equal(null, OverlayStyle.validateSettings(base));
    JSONObject preview = OverlayStyle.combine(base, new JSONObject("{\"clock\":{\"corner\":\"br\",\"opacity\":null}}"));
    equal("tl", base.getJSONObject("clock").optString("corner"));
    equal("br", preview.getJSONObject("clock").optString("corner"));
    equal(true, preview.getJSONObject("clock").optBoolean("enabled"));
    equal(false, preview.getJSONObject("clock").has("opacity"));
    equal("invalid_clock", OverlayStyle.validateSettings(new JSONObject("{\"clock\":{\"opacity\":1.1}}")));
    equal("invalid_notice", OverlayStyle.validateSettings(new JSONObject("{\"notice\":{\"layout\":\"full\"}}")));
    equal("invalid_settings", OverlayStyle.validateSettings(new JSONObject("{\"private\":true}")));
    equal(null, OverlayStyle.validateFixed(new JSONObject("{\"id\":\"entry\",\"icon\":\"mdi:door\","
        + "\"shape\":\"pill\",\"expires_at_ms\":1920000000000}")));
    equal("invalid_fixed", OverlayStyle.validateFixed(new JSONObject("{\"text\":\"fixed\",\"image_url\":\"https://a/b\"}")));
    equal("unsupported_media", OverlayStyle.validateNotice(new JSONObject("{\"video_url\":\"https://a/live.m3u8\"}")));
    equal("empty_notice", OverlayStyle.validateNotice(new JSONObject("{\"id\":\"notice\"}")));
  }

  private static void keepBackgroundBehindIntercom() throws Exception {
    JSONObject enabled = new JSONObject("{\"background\":{\"enabled\":true}}");
    equal(true, OverlayStyle.showBackground(enabled, false));
    equal(false, OverlayStyle.showBackground(enabled, true));
    equal(true, OverlayStyle.showBackground(enabled, false));
    enabled.put("enabled", false);
    equal(false, OverlayStyle.showBackground(enabled, false));
    equal(false, OverlayStyle.showBackground(new JSONObject(), false));
  }

  private static void constrainImageSources() throws Exception {
    JSONObject settings = new JSONObject("{\"media\":{\"image_origins\":[\"https://example.test\",\"https://[::1]:9443/\"]}}");
    equal(null, OverlayStyle.validateSettings(settings));
    equal("https://example.test:443/cam.jpg?format=jpeg",
        OverlayStyle.allowedImage(settings, "https://example.test:443/cam.jpg?format=jpeg").toString());
    equal("https://[::1]:9443/image.png",
        OverlayStyle.allowedImage(settings, "https://[::1]:9443/image.png").toString());
    equal(null, OverlayStyle.allowedImage(settings, "http://example.test/cam.jpg"));
    equal(null, OverlayStyle.allowedImage(settings, "https://example.test.evil/cam.jpg"));
    equal(null, OverlayStyle.allowedImage(settings, "https://example.test:444/cam.jpg"));
    equal(null, OverlayStyle.allowedImage(settings, "https://user@example.test/cam.jpg"));
    equal(null, OverlayStyle.allowedImage(settings, "https://example.test/cam.jpg#x"));
    equal("invalid_media", OverlayStyle.validateSettings(
        new JSONObject("{\"media\":{\"image_origins\":[\"https://example.test/path\"]}}")));
  }

  private static void replaceAndRemoveNotices() {
    SuiteNoticeQueue<String> queue = new SuiteNoticeQueue<>();
    equal(true, queue.upsert("front", "original", 10_000, 1_000, 0));
    equal(true, queue.upsert("next", "pending", 10_000, 1_000, 0));
    equal("original", queue.current(0, false).data);
    equal(true, queue.upsert("front", "replacement", 10_000, 2_000, 250));
    equal("replacement", queue.current(250, false).data);
    equal(2_250L, queue.nextDeadline());
    queue.remove("front");
    equal("pending", queue.current(250, false).data);
    queue.remove("next");
    equal(null, queue.current(250, false));
    queue.clear();
    equal(Long.MAX_VALUE, queue.nextDeadline());
  }

  private static void prioritizeIntercomAndExpire() {
    SuiteNoticeQueue<String> queue = new SuiteNoticeQueue<>();
    queue.upsert("front", "notice", 5_000, 1_000, 0);
    queue.upsert("queued", "expires before the call ends", 500, 300, 0);
    equal("notice", queue.current(0, false).data);
    equal(null, queue.current(200, true));
    equal(500L, queue.nextDeadline());
    equal(null, queue.current(750, true));
    equal(1, queue.size());
    equal(5000L, queue.nextDeadline());
    equal("notice", queue.current(2_000, false).data);
    equal(2_800L, queue.nextDeadline());
    equal(null, queue.current(2_800, false));

    queue.upsert("absolute", "short TTL", 3_000, 2_000, 2_800);
    equal("absolute", queue.current(2_800, false).id);
    equal(null, queue.current(2_850, true));
    equal(null, queue.current(3_001, false));
  }

  private static void rejectWhenFull() {
    SuiteNoticeQueue<String> queue = new SuiteNoticeQueue<>();
    for (int i = 0; i < SuiteNoticeQueue.CAPACITY; i++) {
      equal(true, queue.upsert("id-" + i, "notice-" + i, 10_000, 1_000, 0));
    }
    equal(false, queue.upsert("overflow", "not admitted", 10_000, 1_000, 0));
    equal(true, queue.upsert("id-0", "replace in place", 10_000, 1_000, 0));
    equal("replace in place", queue.current(0, false).data);
    queue.remove("id-1");
    equal("notice-2", queue.current(1_000, false).data);
  }

  private static void equal(Object expected, Object actual) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError("Expected " + expected + ", got " + actual);
    }
  }
}
