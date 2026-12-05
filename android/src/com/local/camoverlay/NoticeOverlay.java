package com.local.camoverlay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Noninteractive notice window and media, owned by OverlayService on the main thread. */
final class NoticeOverlay {
  private final Context context;
  private final WindowManager wm;
  private final SuiteRenderer suite;
  private LinearLayout card;
  private TextView title, body, result;
  private FrameLayout videoContainer;
  private ImageView image;
  private StreamCell video;
  private int width;

  NoticeOverlay(Context context, SuiteRenderer suite) {
    this.context = context;
    this.suite = suite;
    wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
  }

  boolean isEnabled() { return suite.notificationsEnabled(); }

  boolean isAvailable() { return isEnabled() && OverlayService.canShow(context); }

  boolean render(NoticeTimeline.Window window, boolean newResult) {
    if (!isAvailable()) return false;
    if (card == null && !attach()) return false;
    NoticeCommand primary = window.primary;
    title.setText(primary.title);
    setText(body, primary.message);
    NoticeCommand extra = primary.isResult() ? null : window.result;
    String extraText = "";
    if (extra != null) {
      extraText = extra.title;
      if (!extra.message.isEmpty()) extraText += (extraText.isEmpty() ? "" : "\n") + extra.message;
    }
    setText(result, extraText);
    if (newResult) setImage(null);
    resizeImage(primary.isVideo());
    return true;
  }

  void setImage(Bitmap bitmap) {
    if (image == null) return;
    image.setImageBitmap(bitmap);
    image.setVisibility(bitmap != null ? View.VISIBLE : View.GONE);
  }

  void playVideo(String url, StreamCell.VideoEvents events) {
    if (card == null || video != null) return;
    video = StreamCell.createNativeVideo(context, url, false, events);
    videoContainer.addView(video.view, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
    videoContainer.setVisibility(View.VISIBLE);
    video.start();
  }

  void stopVideo() {
    if (video != null) {
      video.destroy();
      video = null;
    }
    if (videoContainer != null) {
      videoContainer.removeAllViews();
      videoContainer.setVisibility(View.GONE);
    }
    resizeImage(false);
  }

  void close() {
    if (card == null) return;
    stopVideo();
    setImage(null);
    try { wm.removeViewImmediate(card); } catch (IllegalArgumentException detached) { }
    card = null;
    title = body = result = null;
    image = null;
    videoContainer = null;
    suite.intercomChanged(false);
  }

  private boolean attach() {
    int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
    width = Math.min(dp(344), screenWidth - dp(32));
    if (wm == null || width <= dp(24)) return false;
    card = new LinearLayout(context);
    card.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
      if (view == card) suite.intercomHeight(bottom - top + dp(16));
    });
    card.setOrientation(LinearLayout.VERTICAL);
    int pad = dp(12);
    card.setPadding(pad, pad, pad, pad);
    GradientDrawable background = new GradientDrawable();
    background.setColor(0xF5222531);
    background.setCornerRadius(dp(10));
    card.setBackground(background);
    title = text(21, 2);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    body = text(16, 3);
    result = text(16, 3);
    image = new ImageView(context);
    image.setScaleType(ImageView.ScaleType.FIT_CENTER);
    image.setVisibility(View.GONE);
    videoContainer = new FrameLayout(context);
    videoContainer.setVisibility(View.GONE);
    card.addView(title);
    card.addView(body);
    card.addView(result);
    card.addView(videoContainer, new LinearLayout.LayoutParams(width - 2 * pad, (width - 2 * pad) * 9 / 16));
    card.addView(image);

    WindowManager.LayoutParams params = new WindowManager.LayoutParams(
        width, WindowManager.LayoutParams.WRAP_CONTENT, OverlayService.windowType(),
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT);
    params.gravity = Gravity.TOP | Gravity.RIGHT;
    params.x = dp(16);
    params.y = dp(16);
    try {
      wm.addView(card, params);
      suite.intercomChanged(true);
      return true;
    } catch (RuntimeException unavailable) {
      close();
      return false;
    }
  }

  private TextView text(int size, int lines) {
    TextView text = new TextView(context);
    text.setTextColor(Color.WHITE);
    text.setTextSize(size);
    text.setMaxLines(lines);
    text.setEllipsize(TextUtils.TruncateAt.END);
    return text;
  }

  private void setText(TextView view, String text) {
    view.setText(text);
    view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
  }

  private void resizeImage(boolean thumbnail) {
    if (image == null) return;
    int imageWidth = thumbnail ? dp(104) : width - dp(24);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(imageWidth, imageWidth * 9 / 16);
    lp.topMargin = dp(6);
    image.setLayoutParams(lp);
  }

  private int dp(int value) {
    return Math.round(value * context.getResources().getDisplayMetrics().density);
  }
}
