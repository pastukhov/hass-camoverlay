package com.local.camoverlay;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.SystemClock;

import java.net.URI;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Dispatches validated card data to the overlay and keeps JPEG decoding off the main thread. */
final class NoticeController {
  interface Status {
    void publish(NoticeCommand command, String status, String reason);
  }

  private static final class Decoded {
    final NoticeTimeline.Window window;
    final NoticeCommand command;
    final Bitmap bitmap;

    Decoded(NoticeTimeline.Window window, NoticeCommand command, Bitmap bitmap) {
      this.window = window;
      this.command = command;
      this.bitmap = bitmap;
    }
  }

  private final Handler main;
  private final Status status;
  private final NoticeTimeline timeline = new NoticeTimeline();
  private final ThreadPoolExecutor decoder = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
      new ArrayBlockingQueue<>(1));
  private final AtomicReference<Decoded> decoded = new AtomicReference<>();
  private final Runnable applyImage = this::applyImage;
  private NoticeOverlay overlay;
  private URI activeVideoOrigin;
  private Runnable timer;
  private volatile boolean destroyed;

  NoticeController(Handler main, Status status) {
    this.main = main;
    this.status = status;
  }

  void setOverlay(NoticeOverlay overlay) {
    if (this.overlay != overlay) close();
    this.overlay = overlay;
  }

  void receive(NoticeCommand.Parsed parsed, long absoluteDeadline, long displayDeadline,
               boolean screenOn, boolean permission, URI originSnapshot) {
    NoticeCommand command = parsed.command;
    if (overlay != null && !overlay.isEnabled()) {
      status.publish(command, "skipped", "disabled");
      return;
    }
    long elapsed = SystemClock.elapsedRealtime();
    NoticeTimeline.Window previous = timeline.current();
    if (previous != null && timeline.isDue(previous, elapsed)) {
      close();
      previous = null;
    }
    NoticeCommand previousStage = previous != null ? previous.primary : null;
    NoticeTimeline.Window window = timeline.accept(command, System.currentTimeMillis(), elapsed,
        absoluteDeadline, displayDeadline, screenOn && permission && overlay != null);
    if (window == null) {
      String reason = !screenOn ? "screen_off" : !permission ? "overlay_permission"
          : overlay == null ? "overlay_unavailable" : "not_current";
      status.publish(command, "skipped", reason);
      return;
    }
    if (previous != window) clearView(previous);
    if (!overlay.render(window, command.isResult())) {
      timeline.close();
      clearView(previous == window ? previous : null);
      status.publish(command, "skipped", "attach_failed");
      return;
    }
    status.publish(command, "window_attached", null);
    if (window.primary != previousStage) scheduleClose(window);
    if (command.isResult()) decode(window, command, parsed.image);
    if (command.isVideo()) {
      activeVideoOrigin = originSnapshot;
      play(window, command);
    }
  }

  private void play(NoticeTimeline.Window window, NoticeCommand command) {
    if (!overlay.isAvailable()) {
      close();
      return;
    }
    try {
      overlay.playVideo(command.videoUrl, new StreamCell.VideoEvents() {
        private boolean rendered;
        private boolean failed;

        @Override public void firstFrame() {
          if (rendered || failed || !isCurrentVideo(window, command)) return;
          rendered = true;
          status.publish(command, "first_frame", null);
        }

        @Override public void mediaError() {
          if (failed || !isCurrentVideo(window, command)) return;
          failed = true;
          // Finish the VideoView error callback before releasing its media player.
          main.post(() -> reportMediaError(window, command));
        }
      });
    } catch (RuntimeException unavailable) {
      reportMediaError(window, command);
    }
  }

  private void reportMediaError(NoticeTimeline.Window window, NoticeCommand command) {
    if (!isCurrentVideo(window, command)) return;
    overlay.stopVideo();
    status.publish(command, "media_error", null);
  }

  private boolean isCurrentVideo(NoticeTimeline.Window window, NoticeCommand command) {
    return timeline.current() == window && window.primary == command && overlay != null && overlay.isAvailable()
        && !timeline.isDue(window, SystemClock.elapsedRealtime());
  }

  private void decode(NoticeTimeline.Window window, NoticeCommand command, String image) {
    decoder.getQueue().clear();
    if (image == null) return;
    try {
      decoder.execute(() -> {
        Bitmap bitmap = NoticeImage.decode(image);
        if (bitmap == null || destroyed) return;
        decoded.set(new Decoded(window, command, bitmap));
        main.removeCallbacks(applyImage);
        main.post(applyImage);
      });
    } catch (RejectedExecutionException stopped) { }
  }

  private void applyImage() {
    Decoded item = decoded.getAndSet(null);
    if (item != null && overlay != null && overlay.isAvailable() && timeline.current() == item.window
        && item.window.result == item.command
        && item.command.expiresAt > System.currentTimeMillis()
        && !timeline.isDue(item.window, SystemClock.elapsedRealtime())) overlay.setImage(item.bitmap);
  }

  private void scheduleClose(NoticeTimeline.Window window) {
    if (timer != null) main.removeCallbacks(timer);
    timer = () -> {
      if (timeline.isDue(window, SystemClock.elapsedRealtime())) close();
    };
    main.postDelayed(timer, Math.max(0L, window.deadline - SystemClock.elapsedRealtime()));
  }

  void close() {
    clearView(timeline.close());
  }

  void closeUntrustedVideo(URI currentOrigin) {
    if (activeVideoOrigin != null && activeVideoOrigin != currentOrigin) close();
  }

  private void clearView(NoticeTimeline.Window old) {
    activeVideoOrigin = null;
    if (timer != null) {
      main.removeCallbacks(timer);
      timer = null;
    }
    decoder.getQueue().clear();
    decoded.set(null);
    main.removeCallbacks(applyImage);
    if (overlay != null) overlay.close();
    if (old != null) status.publish(old.primary, "closed", null);
  }

  void destroy() {
    destroyed = true;
    close();
    decoder.shutdownNow();
    overlay = null;
  }
}
