package com.local.camoverlay;

import java.net.URI;

/** Volatile trust for the current MQTT session, set only by its HLS configuration topic. */
final class HlsOrigin {
  static final int MAX_BYTES = 1024;
  private final String brokerHost;
  private volatile URI current;

  HlsOrigin(String brokerHost) {
    this.brokerHost = unbracket(brokerHost);
  }

  URI current() { return current; }

  /** A change creates a new trust snapshot. Empty or invalid provisioning revokes trust. */
  boolean update(String payload) {
    if (payload.isEmpty() || payload.length() > MAX_BYTES) return reset();
    URI candidate = NoticeCommand.origin(payload);
    if (candidate == null || !brokerHost.equalsIgnoreCase(unbracket(candidate.getHost()))) return reset();
    if (NoticeCommand.sameOrigin(current, candidate)) return false;
    current = candidate;
    return true;
  }

  boolean reset() {
    if (current == null) return false;
    current = null;
    return true;
  }

  private static String unbracket(String host) {
    return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
  }
}
