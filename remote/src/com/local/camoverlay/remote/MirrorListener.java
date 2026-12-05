package com.local.camoverlay.remote;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Base64;

public final class MirrorListener extends NotificationListenerService {
    private static final int CALL_TYPE_INCOMING = 1;

    @Override public void onListenerConnected() {
        RemoteHub.get(this).listener(true);
    }

    @Override public void onListenerDisconnected() {
        RemoteHub.get(this).listener(false);
    }

    @Override public void onDestroy() {
        RemoteHub.get(this).listener(false);
        super.onDestroy();
    }

    @Override public void onNotificationPosted(StatusBarNotification event) {
        RemoteHub hub = RemoteHub.get(this);
        LocalStore.Policy policy = hub.policy();
        String app = event.getPackageName();
        if (!eligibleProfile(event) || !policy.allows(app)
                || event.getPostTime() < System.currentTimeMillis() - 8_000L) return;
        Notification notice = event.getNotification();
        if (notice == null || notice.visibility == Notification.VISIBILITY_SECRET ||
                (notice.flags & Notification.FLAG_GROUP_SUMMARY) != 0 || !matchesCalls(notice, policy)) {
            hub.mirror(event.getKey(), app, true, policy, null);
            return;
        }
        hub.mirror(event.getKey(), app, false, policy, () -> noticeData(notice, app, policy));
    }

    @Override public void onNotificationRemoved(StatusBarNotification event) {
        if (!eligibleProfile(event)) return;
        RemoteHub hub = RemoteHub.get(this);
        hub.mirror(event.getKey(), event.getPackageName(), true, hub.policy(), null);
    }

    private boolean eligibleProfile(StatusBarNotification event) {
        return event != null && !getPackageName().equals(event.getPackageName())
                && android.os.Process.myUserHandle().equals(event.getUser());
    }

    private static boolean matchesCalls(Notification notice, LocalStore.Policy policy) {
        if (Notification.CATEGORY_MISSED_CALL.equals(notice.category)) return policy.missed;
        if (!Notification.CATEGORY_CALL.equals(notice.category)) return true;
        if (!policy.caller) return false;
        int type = notice.extras == null ? 0 : notice.extras.getInt(Notification.EXTRA_CALL_TYPE, 0);
        if (type != 0) return type == CALL_TYPE_INCOMING;
        return notice.fullScreenIntent != null && (notice.flags & Notification.FLAG_ONGOING_EVENT) == 0;
    }

    private JSONObject noticeData(Notification notice, String app, LocalStore.Policy policy) {
        String source = app;
        try {
            PackageManager packages = getPackageManager();
            source = bounded(packages.getApplicationLabel(packages.getApplicationInfo(app, 0)), 64);
        } catch (PackageManager.NameNotFoundException unknown) {
            source = bounded(app, 64);
        }
        String title = source;
        String text = "";
        String image = null;
        Bundle fields = notice.extras;
        if (fields != null && policy.text) {
            String availableTitle = bounded(fields.getCharSequence(Notification.EXTRA_TITLE), 128);
            if (!availableTitle.isEmpty()) title = availableTitle;
            text = bounded(fields.getCharSequence(Notification.EXTRA_TEXT), 500);
            if (text.isEmpty()) text = bounded(fields.getCharSequence(Notification.EXTRA_BIG_TEXT), 500);
            if (policy.images) image = picture(fields);
        }
        return Wire.object("title", title, "text", text, "source", source,
                "duration_ms", 7_000, "image_jpeg_base64", image);
    }

    @SuppressWarnings("deprecation")
    private static String picture(Bundle fields) {
        Object value = fields.getParcelable(Notification.EXTRA_PICTURE);
        if (!(value instanceof Bitmap)) return null;
        Bitmap original = (Bitmap) value;
        int side = Math.max(original.getWidth(), original.getHeight());
        if (side == 0 || side > 8192 || original.isRecycled()) return null;
        float scale = Math.min(1f, 512f / side);
        Bitmap scaled = Bitmap.createScaledBitmap(original, Math.max(1, Math.round(original.getWidth() * scale)),
                Math.max(1, Math.round(original.getHeight() * scale)), true);
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 70, bytes) || bytes.size() > 96 * 1024) return null;
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } finally {
            if (scaled != original) scaled.recycle();
        }
    }

    static String bounded(CharSequence value, int max) {
        if (value == null) return "";
        int end = Math.min(value.length(), max);
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.subSequence(0, end).toString().trim();
    }

    static boolean accessGranted(Context context) {
        ComponentName component = new ComponentName(context, MirrorListener.class);
        if (Build.VERSION.SDK_INT >= 27) {
            NotificationManager notifications = context.getSystemService(NotificationManager.class);
            return notifications != null && notifications.isNotificationListenerAccessGranted(component);
        }
        String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        if (enabled == null) return false;
        for (String value : enabled.split(":")) {
            if (component.equals(ComponentName.unflattenFromString(value))) return true;
        }
        return false;
    }
}
