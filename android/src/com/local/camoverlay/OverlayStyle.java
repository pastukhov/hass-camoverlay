package com.local.camoverlay;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.Iterator;

/** Shared validation for stored display settings and short-lived cards. */
final class OverlayStyle {
  static final long DEFAULT_NOTICE_MS = 8_000L;
  static final long DEFAULT_PREVIEW_MS = 10_000L;
  static final long MAX_PREVIEW_MS = 30_000L;
  static final long MAX_NOTICE_MS = 120_000L;

  static JSONObject section(JSONObject settings, String key) {
    JSONObject value = settings.optJSONObject(key);
    return value == null ? new JSONObject() : value;
  }

  static boolean showBackground(JSONObject settings, boolean intercomActive) {
    return !intercomActive && settings.optBoolean("enabled", true)
        && section(settings, "background").optBoolean("enabled", false);
  }

  static String validateSettings(JSONObject settings) {
    Iterator<String> keys = settings.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      Object value = settings.opt(key);
      boolean valid;
      switch (key) {
        case "enabled":
        case "notices_enabled":
        case "fixed_enabled":
        case "debug":
        case "mqtt_banner":
        case "burn_in_shift":
        case "ha_discovery":
          valid = value instanceof Boolean;
          break;
        case "device_name":
          valid = text(value, 64) && !((String) value).trim().isEmpty();
          break;
        case "clock":
        case "background":
        case "notice":
        case "media":
          valid = value instanceof JSONObject && validSection(key, (JSONObject) value);
          break;
        default:
          return "invalid_settings";
      }
      if (!valid) return "invalid_" + key;
    }
    return null;
  }

  private static boolean validSection(String section, JSONObject data) {
    Iterator<String> keys = data.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      Object value = data.opt(key);
      switch (section) {
        case "clock":
          if (!clockField(key, value)) return false;
          break;
        case "background":
          if (!("enabled".equals(key) && value instanceof Boolean)
              && !("color".equals(key) && isColor(value))
              && !("opacity".equals(key) && number(value, 0, 1))) return false;
          break;
        case "notice":
          if (!layoutField(key, value)) return false;
          break;
        case "media":
          if (!"image_origins".equals(key) || !validOrigins(value)) return false;
          break;
        default:
          return false;
      }
    }
    return true;
  }

  private static boolean clockField(String key, Object value) {
    switch (key) {
      case "enabled": return value instanceof Boolean;
      case "format": return oneOf(value, "12h", "24h");
      case "font": return oneOf(value, "sans", "serif", "mono");
      case "size_sp": return integer(value, 12, 72);
      case "color": return isColor(value);
      case "corner": return oneOf(value, "tl", "tr", "bl", "br");
      case "opacity": return number(value, 0, 1);
      case "margin_dp": return integer(value, 0, 96);
      default: return false;
    }
  }

  private static boolean layoutField(String key, Object value) {
    switch (key) {
      case "duration_ms": return integer(value, 500, MAX_NOTICE_MS);
      case "layout": return oneOf(value, "regular", "compact", "icon");
      case "corner": return oneOf(value, "tl", "tr", "bl", "br");
      case "margin_dp": return integer(value, 0, 96);
      case "padding_dp": return integer(value, 0, 40);
      case "width_dp": return integer(value, 96, 720);
      case "title_sp": return integer(value, 12, 56);
      case "text_sp": return integer(value, 10, 48);
      case "font": return oneOf(value, "sans", "serif", "mono");
      case "text_color":
      case "background_color":
      case "border_color": return isColor(value);
      case "border_dp": return integer(value, 0, 8);
      case "shape": return oneOf(value, "square", "rounded", "pill");
      case "opacity": return number(value, 0, 1);
      case "show_title":
      case "show_text":
      case "show_source":
      case "show_image": return value instanceof Boolean;
      default: return false;
    }
  }

  static String validateFixed(JSONObject data) { return validateCard(data, true); }

  static String validateNotice(JSONObject data) { return validateCard(data, false); }

  private static String validateCard(JSONObject data, boolean fixed) {
    Iterator<String> keys = data.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      Object value = data.opt(key);
      boolean valid;
      switch (key) {
        case "id":
          valid = validId(value);
          break;
        case "title":
        case "source":
          valid = text(value, 160);
          break;
        case "text":
          valid = text(value, 500);
          break;
        case "message":
          valid = !fixed && !data.has("text") && text(value, 500);
          break;
        case "icon":
        case "small_icon":
        case "image":
          valid = value instanceof String && ((String) value).matches("(?:mdi[:-])?[a-z0-9][a-z0-9-]{0,62}");
          break;
        case "icon_color":
          valid = isColor(value);
          break;
        case "image_jpeg_base64":
          valid = !fixed && !data.has("image_url") && text(value, NoticeCommand.MAX_BASE64_CHARS);
          break;
        case "image_url":
          valid = !fixed && httpsUri(value) != null;
          break;
        case "video_url":
        case "video_format":
          return fixed ? "invalid_fixed" : "unsupported_media";
        case "visible":
          valid = fixed && value instanceof Boolean;
          break;
        case "expires_at_ms":
          valid = fixed && integer(value, 1, Long.MAX_VALUE);
          break;
        default:
          valid = (fixed && "duration_ms".equals(key))
              ? integer(value, 1, Long.MAX_VALUE) : layoutField(key, value);
          break;
      }
      if (!valid) return fixed ? "invalid_fixed" : "invalid_notice";
    }
    if (!fixed && data.optString("title").trim().isEmpty()
        && data.optString("text", data.optString("message")).trim().isEmpty()
        && data.optString("source").trim().isEmpty() && !data.has("icon") && !data.has("small_icon")
        && !data.has("image") && !data.has("image_url") && !data.has("image_jpeg_base64")) {
      return "empty_notice";
    }
    return null;
  }

  static boolean validId(Object value) {
    return value instanceof String && ((String) value).matches("[A-Za-z0-9_-]{1,64}");
  }

  static boolean validDuration(Object value, long max) {
    return integer(value, 500, max);
  }

  private static boolean text(Object value, int maxLength) {
    return value instanceof String && ((String) value).length() <= maxLength;
  }

  private static boolean number(Object value, double minimum, double maximum) {
    if (!(value instanceof Number)) return false;
    double number = ((Number) value).doubleValue();
    return number >= minimum && number <= maximum;
  }

  private static boolean integer(Object value, long minimum, long maximum) {
    if (!number(value, minimum, maximum)) return false;
    Number number = (Number) value;
    return number.doubleValue() == number.longValue();
  }

  private static boolean oneOf(Object value, String... options) {
    for (String option : options) {
      if (option.equals(value)) return true;
    }
    return false;
  }

  private static boolean isColor(Object value) {
    return value instanceof String && ((String) value).matches("#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})");
  }

  static JSONObject combine(JSONObject base, JSONObject patch) {
    JSONObject result = new JSONObject();
    try {
      Iterator<String> keys = base.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        result.put(key, base.get(key));
      }
      keys = patch.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        Object value = patch.get(key);
        if (value == JSONObject.NULL) result.remove(key);
        else if (value instanceof JSONObject) result.put(key, combine(section(base, key), (JSONObject) value));
        else result.put(key, value);
      }
    } catch (JSONException impossible) {
      throw new IllegalArgumentException(impossible);
    }
    return result;
  }

  private static boolean validOrigins(Object value) {
    if (!(value instanceof JSONArray)) return false;
    JSONArray origins = (JSONArray) value;
    if (origins.length() > 8) return false;
    for (int i = 0; i < origins.length(); i++) {
      URI address = httpsUri(origins.opt(i));
      if (address == null || address.getRawQuery() != null
          || (!address.getPath().isEmpty() && !"/".equals(address.getPath()))) return false;
    }
    return true;
  }

  static URI allowedImage(JSONObject settings, String url) {
    URI address = httpsUri(url);
    JSONArray origins = section(settings, "media").optJSONArray("image_origins");
    if (address == null || origins == null) return null;
    for (int i = 0; i < origins.length(); i++) {
      URI allowed = httpsUri(origins.opt(i));
      if (allowed != null && allowed.getHost().equalsIgnoreCase(address.getHost())
          && httpsPort(allowed) == httpsPort(address)) return address;
    }
    return null;
  }

  private static int httpsPort(URI address) {
    return address.getPort() < 0 ? 443 : address.getPort();
  }

  private static URI httpsUri(Object value) {
    if (!(value instanceof String) || ((String) value).length() > 2_048) return null;
    try {
      URI address = new URI((String) value);
      if (!"https".equals(address.getScheme()) || address.getHost() == null
          || address.getUserInfo() != null || address.getFragment() != null
          || address.getPort() == 0 || address.getPort() > 65535) return null;
      return address;
    } catch (java.net.URISyntaxException invalid) {
      return null;
    }
  }

  private OverlayStyle() { }
}
