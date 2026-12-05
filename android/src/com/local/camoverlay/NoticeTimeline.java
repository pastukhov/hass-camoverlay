package com.local.camoverlay;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Main-thread card ordering, presentation deadlines, and bounded replay protection. */
final class NoticeTimeline {
  private static final int MAX_RECENT = 128;

  static final class Window {
    NoticeCommand primary;
    NoticeCommand result;
    long deadline;

    Window(NoticeCommand primary, long deadline) {
      this.primary = primary;
      this.deadline = deadline;
      if (primary.isResult()) result = primary;
    }
  }

  private final Map<String, Long> seen = new LinkedHashMap<>();
  private final Set<String> supersededCalls = new LinkedHashSet<>();
  private String latestCallKey;
  private long latestCallAt, latestCallExpiry, latestCallDeadline;
  private boolean latestCallHasVideo;
  private Window current;

  Window current() { return current; }

  Window close() {
    Window old = current;
    current = null;
    return old;
  }

  /** A timer belongs to the window it was created for, even when another event takes over. */
  boolean isDue(Window window, long elapsed) {
    return current == window && elapsed >= window.deadline;
  }

  /** Returns the displayed window, or null when the command is skipped. */
  Window accept(NoticeCommand command, long now, long elapsed, long absoluteDeadline,
                long displayDeadline, boolean canShow) {
    if (!NoticeCommand.validExpiry(command.expiresAt, now)
        || elapsed >= absoluteDeadline || elapsed >= displayDeadline) return null;
    Iterator<Long> deadlines = seen.values().iterator();
    while (deadlines.hasNext()) {
      if (deadlines.next() <= elapsed) deadlines.remove();
    }
    String key = command.eventKey();
    String dedupKey = key + '\0' + command.kind;
    if (seen.containsKey(dedupKey) || seen.size() >= MAX_RECENT) return null;
    seen.put(dedupKey, absoluteDeadline);

    boolean sameWindow = current != null && current.primary.eventKey().equals(key);
    if (command.isResult()) {
      if (!canShow || supersededCalls.contains(key)
          || (current != null && !current.primary.isResult() && !sameWindow)) {
        return null;
      }
      if (!sameWindow) current = new Window(command, displayDeadline);
      else current.result = command;
      return current;
    }

    if (key.equals(latestCallKey)) {
      if (command.eventAt != latestCallAt || command.expiresAt != latestCallExpiry
          || latestCallHasVideo) return null;
      displayDeadline = Math.min(displayDeadline, latestCallDeadline);
    } else {
      if (supersededCalls.contains(key) || command.eventAt <= latestCallAt) {
        rememberSupersededCall(key);
        return null;
      }
      if (latestCallKey != null) rememberSupersededCall(latestCallKey);
      latestCallKey = key;
      latestCallAt = command.eventAt;
      latestCallExpiry = command.expiresAt;
      latestCallDeadline = absoluteDeadline;
    }
    latestCallHasVideo = command.isVideo();
    if (!canShow || elapsed >= displayDeadline) return null;
    if (!sameWindow) current = new Window(command, displayDeadline);
    else {
      current.primary = command;
      current.deadline = displayDeadline;
    }
    return current;
  }

  /** A recognition result can arrive well after its call's original deadline. */
  private void rememberSupersededCall(String key) {
    if (!supersededCalls.add(key) || supersededCalls.size() <= MAX_RECENT) return;
    Iterator<String> oldest = supersededCalls.iterator();
    oldest.next();
    oldest.remove();
  }

}
