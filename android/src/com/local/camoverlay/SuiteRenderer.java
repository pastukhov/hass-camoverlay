package com.local.camoverlay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** TV display layers and transient notices. All state changes are owned by the main thread. */
final class SuiteRenderer {
  private static final String[] CORNERS = {"tl", "tr", "bl", "br"};
  private static final int[] GRAVITIES = {Gravity.TOP | Gravity.LEFT, Gravity.TOP | Gravity.RIGHT,
      Gravity.BOTTOM | Gravity.LEFT, Gravity.BOTTOM | Gravity.RIGHT};
  private static final long SHIFT_MS = 120_000L;
  private static final int[][] SHIFTS = {{0, 0}, {3, 0}, {3, 3}, {0, 3}, {5, 1}, {1, 5}};
  private static final long BANNER_MS = 3_000L;

  private final Context context;
  private final WindowManager wm;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Runnable timer = this::refresh;
  private final SuiteNoticeQueue<JSONObject> notices = new SuiteNoticeQueue<>();
  private final ThreadPoolExecutor images = new ThreadPoolExecutor(1, 1, 0L,
      TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
  private final SuiteIcons icons;
  private final BroadcastReceiver timeChanges = new BroadcastReceiver() {
    @Override public void onReceive(Context context, Intent intent) { refresh(); }
  };
  private JSONObject settings = new JSONObject();
  private JSONObject fixed = new JSONObject();
  private JSONObject previewSettings;
  private JSONObject previewNotice;
  private long previewUntil;
  private Boolean mqttConnected;
  private long bannerUntil;
  private boolean screenOn;
  private boolean intercomActive;
  private boolean destroyed;
  private FrameLayout window;
  private int intercomHeight;
  private Future<?> imageWork;
  private JSONObject imageOwner;
  private URI imageAddress;
  private String imageEncoded;
  private Bitmap image;
  private long imageGeneration;
  private String diagnostic = "idle";

  SuiteRenderer(Context context) {
    this.context = context;
    wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    icons = new SuiteIcons(context);
    screenOn = OverlayService.screenOn(context);
    IntentFilter time = new IntentFilter(Intent.ACTION_TIME_CHANGED);
    time.addAction(Intent.ACTION_TIMEZONE_CHANGED);
    time.addAction(Intent.ACTION_LOCALE_CHANGED);
    context.registerReceiver(timeChanges, time);
  }

  void apply(JSONObject settings, JSONObject fixed) {
    this.settings = settings;
    this.fixed = fixed;
    if (!notificationsEnabled(settings)) notices.clear();
    if (!settings.optBoolean("enabled", true)) clearPreview();
    refresh();
  }

  String dispatch(String action, JSONObject payload, long expiresAtMillis) {
    switch (action) {
      case "notice.upsert": return upsert(payload, expiresAtMillis);
      case "notice.remove":
        String id = payload.optString("id");
        if (!OverlayStyle.validId(payload.opt("id")) || payload.length() != 1) return "invalid_id";
        notices.remove(id);
        refresh();
        return null;
      case "preview.show": return preview(payload, expiresAtMillis);
      case "preview.clear":
        if (payload.length() != 0) return "invalid_preview";
        clearPreview();
        refresh();
        return null;
      default: return "unsupported_action";
    }
  }

  boolean overlayEnabled() { return settings.optBoolean("enabled", true); }

  boolean notificationsEnabled() { return notificationsEnabled(settings); }

  void screenChanged(boolean on) {
    screenOn = on;
    if (!on) {
      notices.clear();
      clearPreview();
      bannerUntil = 0;
    }
    refresh();
  }

  void mqttChanged(boolean connected) {
    if (!connected) {
      notices.clear();
      clearPreview();
    }
    if (mqttConnected == null ? connected : mqttConnected != connected) {
      if (screenOn) bannerUntil = SystemClock.elapsedRealtime() + BANNER_MS;
    }
    mqttConnected = connected;
    refresh();
  }

  void intercomChanged(boolean active) {
    if (active == intercomActive) return;
    intercomActive = active;
    if (!active) intercomHeight = 0;
    refresh();
  }

  void intercomHeight(int height) {
    if (!intercomActive || intercomHeight == height) return;
    intercomHeight = height;
    refresh();
  }

  void raise() {
    if (window == null || intercomActive) return;
    detach();
    refresh();
  }

  void destroy() {
    destroyed = true;
    main.removeCallbacks(timer);
    context.unregisterReceiver(timeChanges);
    notices.clear();
    clearPreview();
    setImageRequest(null, null);
    images.shutdownNow();
    detach();
  }

  private static boolean notificationsEnabled(JSONObject settings) {
    return settings.optBoolean("enabled", true) && settings.optBoolean("notices_enabled", true);
  }

  private String displayUnavailable() {
    if (!screenOn || !OverlayService.screenOn(context)) return "screen_off";
    if (!OverlayService.hasPermission(context)) return "overlay_permission";
    if (!overlayEnabled()) return "disabled";
    if (wm == null) return "renderer_unavailable";
    return null;
  }

  private String upsert(JSONObject data, long expiresAtMillis) {
    String error = OverlayStyle.validateNotice(data);
    if (error != null) return error;
    if (!OverlayStyle.validId(data.opt("id"))) return "invalid_id";
    error = displayUnavailable();
    if (error != null) return error;
    if (!notificationsEnabled()) return "disabled";
    long remaining = expiresAtMillis - System.currentTimeMillis();
    if (remaining <= 0) return "expired";
    long now = SystemClock.elapsedRealtime();
    long duration = data.optLong("duration_ms",
        OverlayStyle.section(settings, "notice").optLong("duration_ms", OverlayStyle.DEFAULT_NOTICE_MS));
    if (!intercomActive && previewNotice == null && !primeWindow()) return "attach_failed";
    if (!notices.upsert(data.optString("id"), data, now + remaining, duration, now)) return "queue_full";
    diagnostic = intercomActive ? "notice_queued_for_intercom" : "notice_accepted";
    refresh();
    return null;
  }

  private String preview(JSONObject data, long expiresAtMillis) {
    String error = displayUnavailable();
    if (error != null) return error;
    Iterator<String> keys = data.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (!"settings".equals(key) && !"notice".equals(key) && !"duration_ms".equals(key)) {
        return "invalid_preview";
      }
    }
    JSONObject patch = data.optJSONObject("settings");
    JSONObject card = data.optJSONObject("notice");
    if (patch == null && card == null || data.has("settings") && patch == null
        || data.has("notice") && card == null || data.has("duration_ms")
        && !OverlayStyle.validDuration(data.opt("duration_ms"), OverlayStyle.MAX_PREVIEW_MS)) {
      return "invalid_preview";
    }
    if (card != null) {
      error = OverlayStyle.validateNotice(card);
      if (error != null) return error;
    }
    JSONObject candidate = patch == null ? settings : OverlayStyle.combine(settings, patch);
    error = OverlayStyle.validateSettings(candidate);
    if (error != null) return error;
    long remaining = expiresAtMillis - System.currentTimeMillis();
    if (remaining <= 0) return "expired";
    if (!primeWindow()) return "attach_failed";
    previewSettings = patch;
    previewNotice = card;
    previewUntil = SystemClock.elapsedRealtime()
        + Math.min(remaining, data.optLong("duration_ms", OverlayStyle.DEFAULT_PREVIEW_MS));
    diagnostic = "preview_accepted";
    refresh();
    return null;
  }

  private void clearPreview() {
    previewSettings = null;
    previewNotice = null;
    previewUntil = 0;
  }

  private void refresh() {
    main.removeCallbacks(timer);
    if (destroyed) return;
    if (displayUnavailable() != null) {
      setImageRequest(null, null);
      detach();
      return;
    }

    long now = SystemClock.elapsedRealtime();
    long wall = System.currentTimeMillis();
    if (previewUntil <= now) clearPreview();
    JSONObject effective = previewSettings == null ? settings : OverlayStyle.combine(settings, previewSettings);
    boolean previewingNotice = previewNotice != null && !intercomActive;
    boolean enabled = effective.optBoolean("enabled", true);
    JSONObject clock = OverlayStyle.section(effective, "clock");
    JSONObject background = OverlayStyle.section(effective, "background");
    JSONObject noticeStyle = OverlayStyle.section(effective, "notice");
    SuiteNoticeQueue.Entry<JSONObject> active = notices.current(now,
        intercomActive || previewingNotice || !notificationsEnabled(effective));
    JSONObject card = enabled && previewingNotice ? previewNotice
        : active != null && notificationsEnabled(effective) ? active.data : null;
    ArrayList<JSONObject> shownFixed = new ArrayList<>();
    long fixedExpiry = collectFixed(effective, shownFixed, wall);
    boolean showClock = enabled && clock.optBoolean("enabled", false);
    // A settings change can attach this window above an already visible v1 video.
    boolean showBackground = OverlayStyle.showBackground(effective, intercomActive);
    boolean showDebug = enabled && effective.optBoolean("debug", false);
    boolean showBanner = enabled && effective.optBoolean("mqtt_banner", false) && bannerUntil > now;
    long deadline = notices.nextDeadline();
    if (previewUntil > now) deadline = Math.min(deadline, previewUntil);
    if (fixedExpiry != Long.MAX_VALUE) deadline = Math.min(deadline, now + (fixedExpiry - wall));
    if (showClock) deadline = Math.min(deadline, now + 60_000L - (wall % 60_000L + 60_000L) % 60_000L);
    if (showBanner) deadline = Math.min(deadline, bannerUntil);
    boolean shift = effective.optBoolean("burn_in_shift", false) && (showClock || !shownFixed.isEmpty());
    if (shift) deadline = Math.min(deadline, now + SHIFT_MS - now % SHIFT_MS);
    if (deadline != Long.MAX_VALUE) main.postDelayed(timer, Math.max(1L, deadline - now));

    JSONObject cardStyle = card == null ? new JSONObject() : OverlayStyle.combine(noticeStyle, card);
    setImageRequest(card != null && cardStyle.optBoolean("show_image", true) ? card : null, settings);
    if (!showClock && !showBackground && !showDebug && !showBanner && card == null && shownFixed.isEmpty()) {
      detach();
      return;
    }
    if (!primeWindow()) return;
    window.removeAllViews();
    window.setBackgroundColor(showBackground
        ? withOpacity(color(background, "color", Color.BLACK), opacity(background, 0.3f)) : Color.TRANSPARENT);
    int[] offset = shift ? SHIFTS[(int) ((now / SHIFT_MS) % SHIFTS.length)] : SHIFTS[0];
    LinearLayout[] stacks = new LinearLayout[CORNERS.length];
    for (int i = 0; i < CORNERS.length; i++) {
      LinearLayout stack = new LinearLayout(context);
      stack.setOrientation(LinearLayout.VERTICAL);
      stack.setGravity(i % 2 == 0 ? Gravity.LEFT : Gravity.RIGHT);
      FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, GRAVITIES[i]);
      if (i == 1) placement.topMargin = intercomHeight;
      window.addView(stack, placement);
      stacks[i] = stack;
    }
    if (card != null) {
      int corner = corner(cardStyle, 1);
      add(stacks, corner, createCard(cardStyle, false, image), cardStyle, 16, SHIFTS[0]);
    }
    if (showClock) {
      String pattern = "12h".equals(clock.optString("format")) ? "h:mm a" : "HH:mm";
      String formatted = new SimpleDateFormat(pattern, Locale.getDefault()).format(new Date(wall));
      TextView time = text(formatted, clock.optInt("size_sp", 36), 1,
          color(clock, "color", Color.WHITE), font(clock), true);
      time.setShadowLayer(dp(3), 0f, dp(1), Color.BLACK);
      time.setAlpha(opacity(clock, 1f));
      add(stacks, corner(clock, 0), time, clock, 18, offset);
    }
    for (JSONObject indicator : shownFixed) {
      JSONObject style = OverlayStyle.combine(noticeStyle, indicator);
      if (!indicator.has("layout")) put(style, "layout", "compact");
      if (!indicator.has("opacity")) put(style, "opacity", opacity(clock, 1f));
      add(stacks, corner(indicator, 3), createCard(style, true, null), style, 16, offset);
    }
    if (showBanner) {
      TextView banner = text(Boolean.TRUE.equals(mqttConnected) ? "MQTT подключён" : "MQTT отключён",
          16, 1, Color.WHITE, "sans", true);
      badge(banner);
      add(stacks, 2, banner, new JSONObject(), 16, SHIFTS[0]);
    }
    if (showDebug) {
      TextView debug = text("MQTT " + (Boolean.TRUE.equals(mqttConnected) ? "online" : "offline")
          + " · " + notices.size() + " · " + diagnostic, 12, 2, Color.WHITE, "monospace", false);
      badge(debug);
      add(stacks, 2, debug, new JSONObject(), 16, SHIFTS[0]);
    }
  }

  private long collectFixed(JSONObject effective, ArrayList<JSONObject> shown, long wall) {
    long next = Long.MAX_VALUE;
    if (!effective.optBoolean("enabled", true) || !effective.optBoolean("fixed_enabled", true)) return next;
    ArrayList<String> ids = new ArrayList<>();
    Iterator<String> keys = fixed.keys();
    while (keys.hasNext()) ids.add(keys.next());
    Collections.sort(ids);
    for (String id : ids) {
      JSONObject indicator = fixed.optJSONObject(id);
      if (indicator == null || !indicator.optBoolean("visible", true)) continue;
      long expiry = indicator.optLong("expires_at_ms", Long.MAX_VALUE);
      if (expiry <= wall) continue;
      next = Math.min(next, expiry);
      shown.add(indicator);
    }
    return next;
  }

  private boolean primeWindow() {
    if (window != null) return true;
    WindowManager.LayoutParams params = new WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        OverlayService.windowType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
    // Keep the full-screen, noninteractive window below Android's touch obscuring threshold.
    params.alpha = 0.78f;
    FrameLayout root = new FrameLayout(context);
    try {
      wm.addView(root, params);
      window = root;
      return true;
    } catch (RuntimeException unavailable) {
      diagnostic = "attach_failed";
      return false;
    }
  }

  private void detach() {
    if (window == null) return;
    try { wm.removeViewImmediate(window); } catch (IllegalArgumentException alreadyDetached) { }
    window = null;
  }

  private void setImageRequest(JSONObject card, JSONObject trust) {
    URI address = card == null ? null : OverlayStyle.allowedImage(trust, card.optString("image_url"));
    String encoded = card == null ? null : card.optString("image_jpeg_base64", null);
    if (imageOwner == card && equal(imageAddress, address) && equal(imageEncoded, encoded)) return;
    if (imageWork != null) imageWork.cancel(true);
    imageWork = null;
    images.getQueue().clear();
    image = null;
    imageOwner = card;
    imageAddress = address;
    imageEncoded = encoded;
    long generation = ++imageGeneration;
    if (address == null && encoded == null) {
      if (card != null && card.has("image_url")) diagnostic = "image_origin_denied";
      return;
    }
    try {
      imageWork = images.submit(() -> {
        Bitmap loaded = address == null ? NoticeImage.decode(encoded) : SuiteImage.fetch(address);
        main.post(() -> {
          if (destroyed || generation != imageGeneration) {
            if (loaded != null) loaded.recycle();
            return;
          }
          imageWork = null;
          image = loaded;
          diagnostic = loaded == null ? "image_unavailable" : "image_displayed";
          refresh();
        });
      });
    } catch (RejectedExecutionException stopped) {
      diagnostic = "image_unavailable";
    }
  }

  private View createCard(JSONObject data, boolean fixed, Bitmap bitmap) {
    String style = data.optString("layout", "regular");
    boolean iconOnly = "icon".equals(style);
    boolean compact = "compact".equals(style) || iconOnly;
    int pad = dp(data.optInt("padding_dp", compact ? 8 : 12));
    int margin = dp(data.optInt("margin_dp", 16));
    int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
    int width = Math.max(dp(48), Math.min(screenWidth - 2 * margin, dp(data.optInt("width_dp", 344))));
    boolean exactWidth = !compact || data.has("width_dp");
    LinearLayout card = new LinearLayout(context) {
      @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int available = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED ? width
            : Math.min(width, MeasureSpec.getSize(widthSpec));
        super.onMeasure(MeasureSpec.makeMeasureSpec(available,
            exactWidth ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST), heightSpec);
      }
    };
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(pad, pad, pad, pad);
    card.setBackground(cardBackground(data, fixed));
    card.setAlpha(opacity(data, 1f));
    int textColor = color(data, "text_color", Color.WHITE);
    int iconColor = color(data, "icon_color", 0xFFA8DEFC);
    int titleSize = data.optInt("title_sp", compact ? 18 : 23);
    int bodySize = data.optInt("text_sp", compact ? 14 : 16);
    String font = font(data);
    LinearLayout row = new LinearLayout(context);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setOrientation(LinearLayout.HORIZONTAL);

    String icon = data.optString("icon", data.optString("image"));
    String smallIcon = data.optString("small_icon");
    View large = icons.view(icon, dp(iconOnly ? 42 : compact ? 24 : 36), iconColor);
    if (large != null) row.addView(large);
    if (bitmap != null && compact) {
      ImageView thumbnail = photo(bitmap);
      row.addView(thumbnail, new LinearLayout.LayoutParams(dp(iconOnly ? 54 : 86), dp(iconOnly ? 54 : 48)));
    }
    LinearLayout labels = new LinearLayout(context);
    labels.setOrientation(LinearLayout.VERTICAL);
    String title = data.optBoolean("show_title", true) ? data.optString("title") : "";
    String body = data.optBoolean("show_text", true) ? data.optString("text", data.optString("message")) : "";
    String source = data.optBoolean("show_source", true) ? data.optString("source") : "";
    if (!source.isEmpty()) {
      LinearLayout origin = new LinearLayout(context);
      origin.setGravity(Gravity.CENTER_VERTICAL);
      View small = icons.view(smallIcon, dp(14), iconColor);
      if (small != null) origin.addView(small);
      origin.addView(text(source, Math.max(11, bodySize - 2), 1, withOpacity(textColor, 0.80f), font, false));
      labels.addView(origin);
    }
    if (!title.isEmpty()) labels.addView(text(title, titleSize, iconOnly ? 1 : 2, textColor, font, true));
    if (!body.isEmpty()) labels.addView(text(body, bodySize, compact ? 2 : 4, textColor, font, false));
    if (labels.getChildCount() > 0) {
      LinearLayout.LayoutParams labelPlacement = new LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
      if (row.getChildCount() > 0) labelPlacement.leftMargin = dp(8);
      row.addView(labels, labelPlacement);
    }
    if (source.isEmpty() && !smallIcon.isEmpty()) {
      View small = icons.view(smallIcon, dp(17), iconColor);
      if (small != null) row.addView(small);
    }
    if (row.getChildCount() > 0) card.addView(row);
    if (bitmap != null && !compact) {
      int imageWidth = Math.max(dp(40), width - 2 * pad);
      card.addView(photo(bitmap), new LinearLayout.LayoutParams(imageWidth, imageWidth * 9 / 16));
    }
    if (card.getChildCount() == 0 && (data.has("image_url") || data.has("image_jpeg_base64"))) {
      card.addView(text("Изображение", bodySize, 1, textColor, font, false));
    } else if (card.getChildCount() == 0 && (!icon.isEmpty() || !smallIcon.isEmpty())) {
      View fallback = icons.view("information-outline", dp(24), iconColor);
      if (fallback != null) card.addView(fallback);
    }
    return card;
  }

  private ImageView photo(Bitmap bitmap) {
    ImageView photo = new ImageView(context);
    photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
    photo.setImageBitmap(bitmap);
    return photo;
  }

  private GradientDrawable cardBackground(JSONObject style, boolean fixed) {
    GradientDrawable background = new GradientDrawable();
    background.setColor(color(style, "background_color", fixed ? 0xE5172634 : 0xF0172634));
    String shape = style.optString("shape", fixed ? "pill" : "rounded");
    background.setCornerRadius(dp("pill".equals(shape) ? 80 : "square".equals(shape) ? 0 : 10));
    background.setStroke(dp(style.optInt("border_dp", fixed ? 1 : 0)),
        color(style, "border_color", 0x6692C8EA));
    return background;
  }

  private TextView text(String value, int sp, int lines, int color, String font, boolean bold) {
    TextView text = new TextView(context);
    text.setText(value);
    text.setTextSize(sp);
    text.setTextColor(color);
    text.setTypeface(Typeface.create(font, bold ? Typeface.BOLD : Typeface.NORMAL));
    text.setMaxLines(lines);
    text.setEllipsize(TextUtils.TruncateAt.END);
    text.setMaxWidth(context.getResources().getDisplayMetrics().widthPixels);
    return text;
  }

  private void badge(TextView text) {
    text.setPadding(dp(9), dp(5), dp(9), dp(5));
    text.setBackground(cardBackground(new JSONObject(), true));
  }

  private void add(LinearLayout[] stacks, int index, View view, JSONObject style, int fallbackMargin,
                   int[] offset) {
    int margin = style.optInt("margin_dp", fallbackMargin);
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    int horizontal = dp(margin + offset[0]);
    int vertical = dp(margin + offset[1]);
    if (index % 2 == 0) params.leftMargin = horizontal;
    else params.rightMargin = horizontal;
    if (index < 2) params.topMargin = stacks[index].getChildCount() == 0 ? vertical : dp(5);
    else params.bottomMargin = stacks[index].getChildCount() == 0 ? vertical : dp(5);
    stacks[index].addView(view, index < 2 ? stacks[index].getChildCount() : 0, params);
  }

  private int dp(int value) {
    return Math.round(value * context.getResources().getDisplayMetrics().density);
  }

  private static int corner(JSONObject data, int fallback) {
    String name = data.optString("corner");
    for (int i = 0; i < CORNERS.length; i++) {
      if (CORNERS[i].equals(name)) return i;
    }
    return fallback;
  }

  private static String font(JSONObject data) {
    String font = data.optString("font", "sans");
    return "mono".equals(font) ? "monospace" : "sans".equals(font) ? "sans-serif" : font;
  }

  private static float opacity(JSONObject data, float fallback) {
    return (float) data.optDouble("opacity", fallback);
  }

  private static int color(JSONObject data, String key, int fallback) {
    String value = data.optString(key, null);
    if (value == null) return fallback;
    try { return Color.parseColor(value); } catch (IllegalArgumentException invalid) { return fallback; }
  }

  private static int withOpacity(int color, float opacity) {
    return (color & 0x00FFFFFF) | (Math.round(Color.alpha(color) * opacity) << 24);
  }

  private static boolean equal(Object a, Object b) { return a == null ? b == null : a.equals(b); }

  private static void put(JSONObject target, String key, Object value) {
    try { target.put(key, value); } catch (JSONException invalid) { throw new IllegalArgumentException(invalid); }
  }
}
