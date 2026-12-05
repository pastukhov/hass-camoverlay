package com.local.camoverlay;

import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;

/** Bounded dispatch from a single MQTT reader to a FIFO main-thread executor. */
final class CommandQueue {
  private final Semaphore slots;
  private final Executor main;
  private boolean lastWasStop;

  CommandQueue(int capacity, Executor main) {
    slots = new Semaphore(capacity);
    this.main = main;
  }

  boolean submit(Runnable command) {
    if (!slots.tryAcquire()) return false;
    lastWasStop = false;
    main.execute(() -> {
      try { command.run(); } finally { slots.release(); }
    });
    return true;
  }

  void stop(Runnable stop) {
    if (lastWasStop) return;
    // Only admitted non-stop commands delimit separate stops, so stop traffic adds at
    // most one entry per pending command and one trailing entry to the main queue.
    lastWasStop = true;
    main.execute(stop);
  }
}
