package com.local.camoverlay;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

/** Validated metadata for one short-lived MQTT card. Image bytes stay out of the timeline. */
final class NoticeCommand {
  static final long MAX_LIFETIME_MS = 120_000L;
  static final int MAX_JPEG_BYTES = 512 * 1024;
  static final int MAX_BASE64_CHARS = ((MAX_JPEG_BYTES + 2) / 3) * 4;
  private static final Pattern ID = Pattern.compile("[!-~]{1,128}");
  private static final Pattern HLS_PATH = Pattern.compile("/[0-9a-fA-F]{32}/live\\.m3u8");

  static final class Parsed {
    final NoticeCommand command;
    final String image;

    Parsed(NoticeCommand command, String image) {
      this.command = command;
      this.image = image;
    }
  }

  final String kind, source, eventId, title, message, videoUrl;
  final long eventAt, expiresAt, duration;

  private NoticeCommand(String kind, String source, String eventId, long eventAt,
                        long expiresAt, long duration, String title, String message, String videoUrl) {
    this.kind = kind;
    this.source = source;
    this.eventId = eventId;
    this.eventAt = eventAt;
    this.expiresAt = expiresAt;
    this.duration = duration;
    this.title = title;
    this.message = message;
    this.videoUrl = videoUrl;
  }

  static Parsed parse(JSONObject json, boolean retained, long now, URI trustedOrigin)
      throws JSONException {
    if (retained) throw new JSONException("retained");
    if (!"notify".equals(json.get("action")) || integer(json, "v") != 1L) {
      throw new JSONException("version");
    }
    String kind = string(json, "kind");
    if (!"result".equals(kind) && !"ring".equals(kind) && !"video".equals(kind)) {
      throw new JSONException("kind");
    }
    String source = string(json, "source"), eventId = string(json, "event_id");
    if (!ID.matcher(source).matches() || !ID.matcher(eventId).matches()) {
      throw new JSONException("identity");
    }
    long eventAt = integer(json, "event_at_ms");
    long expiresAt = integer(json, "expires_at_ms");
    long duration = integer(json, "duration_ms");
    if (eventAt <= 0L || eventAt >= expiresAt || duration < 1L || duration > MAX_LIFETIME_MS
        || !validExpiry(expiresAt, now)) {
      throw new JSONException("timing");
    }
    String title = string(json, "title");
    String message = optionalString(json, "message");
    if (title.codePointCount(0, title.length()) > 120
        || message.codePointCount(0, message.length()) > 500) {
      throw new JSONException("text length");
    }
    String videoUrl = optionalString(json, "video_url");
    if ("video".equals(kind) && !trustedVideo(videoUrl, trustedOrigin)) {
      throw new JSONException("video origin");
    }
    String image = optionalString(json, "image_b64");
    if (!"result".equals(kind) || image.isEmpty() || image.length() > MAX_BASE64_CHARS) image = null;
    return new Parsed(new NoticeCommand(kind, source, eventId, eventAt, expiresAt, duration,
        title, message, "video".equals(kind) ? videoUrl : null), image);
  }

  boolean isResult() { return "result".equals(kind); }
  boolean isVideo() { return "video".equals(kind); }
  String eventKey() { return source + '\0' + eventId; }

  static boolean validExpiry(long expiry, long now) {
    return now >= 0L && expiry > now && expiry - now <= MAX_LIFETIME_MS;
  }

  static URI origin(String setting) {
    URI uri = httpUri(setting);
    if (uri == null) return null;
    String path = uri.getRawPath();
    return path.isEmpty() || "/".equals(path) ? uri : null;
  }

  private static boolean trustedVideo(String url, URI origin) {
    URI stream = httpUri(url);
    return sameOrigin(origin, stream) && HLS_PATH.matcher(stream.getRawPath()).matches();
  }

  static boolean sameOrigin(URI left, URI right) {
    return left != null && right != null
        && left.getScheme().equalsIgnoreCase(right.getScheme())
        && left.getHost().equalsIgnoreCase(right.getHost())
        && port(left) == port(right);
  }

  private static URI httpUri(String value) {
    if (value.length() > HlsOrigin.MAX_BYTES) return null;
    try {
      URI uri = new URI(value);
      String scheme = uri.getScheme(), host = uri.getHost();
      int port = uri.getPort();
      if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
          || host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
          || uri.getRawFragment() != null || port == 0 || port > 65535) return null;
      String expectedAuthority = port < 0 ? host : host + ":" + port;
      return expectedAuthority.equalsIgnoreCase(uri.getRawAuthority()) ? uri : null;
    } catch (URISyntaxException invalid) {
      return null;
    }
  }

  private static int port(URI uri) {
    if (uri.getPort() >= 0) return uri.getPort();
    return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
  }

  private static String string(JSONObject json, String key) throws JSONException {
    Object value = json.get(key);
    if (!(value instanceof String)) throw new JSONException(key);
    return (String) value;
  }

  private static String optionalString(JSONObject json, String key) throws JSONException {
    return json.has(key) ? string(json, key) : "";
  }

  private static long integer(JSONObject json, String key) throws JSONException {
    Object value = json.get(key);
    if (!(value instanceof Integer) && !(value instanceof Long)) throw new JSONException(key);
    return ((Number) value).longValue();
  }
}
