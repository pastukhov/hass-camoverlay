package com.local.camoverlay;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded FIFO, with one active notice and replacement in place by ID. */
final class SuiteNoticeQueue<T> {
  static final int CAPACITY = 8;

  static final class Entry<T> {
    final String id;
    final T data;
    final long expires;
    private long remaining;
    private long hideAt;

    Entry(String id, T data, long expires, long duration) {
      this.id = id;
      this.data = data;
      this.expires = expires;
      remaining = duration;
    }

    private void start(long now) {
      if (hideAt == 0) hideAt = Math.min(expires, now + remaining);
    }

    private void pause(long now) {
      if (hideAt == 0) return;
      remaining = hideAt - now;
      hideAt = 0;
    }

    private long deadline() { return hideAt == 0 ? expires : hideAt; }
  }

  private final Map<String, Entry<T>> pending = new LinkedHashMap<>();
  private Entry<T> active;

  boolean upsert(String id, T data, long expires, long duration, long now) {
    prune(now);
    Entry<T> item = new Entry<>(id, data, expires, duration);
    if (active != null && active.id.equals(id)) {
      active = item;
    } else {
      if (!pending.containsKey(id) && pending.size() >= CAPACITY) return false;
      pending.put(id, item);
    }
    return true;
  }

  void remove(String id) {
    pending.remove(id);
    if (active != null && active.id.equals(id)) active = null;
  }

  Entry<T> current(long now, boolean blocked) {
    prune(now);
    if (blocked) {
      if (active != null) active.pause(now);
      return null;
    }
    if (active == null) {
      Iterator<Entry<T>> entries = pending.values().iterator();
      if (entries.hasNext()) {
        active = entries.next();
        entries.remove();
      }
    }
    if (active != null) active.start(now);
    return active;
  }

  long nextDeadline() {
    long deadline = active == null ? Long.MAX_VALUE : active.deadline();
    for (Entry<T> entry : pending.values()) deadline = Math.min(deadline, entry.expires);
    return deadline;
  }

  int size() { return pending.size() + (active != null ? 1 : 0); }

  void clear() {
    active = null;
    pending.clear();
  }

  private void prune(long now) {
    if (active != null && active.deadline() <= now) active = null;
    Iterator<Entry<T>> entries = pending.values().iterator();
    while (entries.hasNext()) {
      if (entries.next().expires <= now) entries.remove();
    }
  }
}
