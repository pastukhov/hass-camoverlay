package com.local.camoverlay;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.net.URI;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Always-on foreground service. Connects to MQTT, listens for commands on
 * camoverlay/<device>/cmd and launches the fullscreen / PiP / stop actions.
 * Publishes a retained availability topic (online/offline via Last-Will).
 */
public class ControlService extends Service {

    // diagnostics read by MainActivity
    public static volatile boolean RUNNING = false;
    public static volatile boolean MQTT_CONNECTED = false;
    public static volatile String LAST_CMD = "-";
    public static volatile long LAST_CMD_TIME = 0;
    public static volatile String LAST_NOTICE = "-";
    public static volatile String LAST_ERROR = "-";
    public static volatile String BROKER = "-";

    private volatile MqttClient mqtt;
    private Prefs prefs;
    private View keepAlive;   // 1x1 invisible overlay that pins process priority
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CommandQueue commands = new CommandQueue(8, main::post);
    private final ThreadPoolExecutor outgoing = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.DiscardPolicy());
    private final ThreadPoolExecutor suiteWorker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8), new ThreadPoolExecutor.AbortPolicy());
    private SuiteStorage suiteStorage;
    private SuiteStorageLease suiteLease;
    private SuiteState suiteState;
    private volatile JSONObject suiteSnapshot;
    private volatile long suiteRevision;
    private volatile long mqttGeneration, suiteConnectionEpoch;
    private long suiteAnnouncedEpoch;
    private boolean brokerTls;
    private String suiteDevice, suiteBaseTopic, suiteAvailabilityTopic;
    private boolean publishSuiteState, publishSuiteCapabilities;
    private String publishedHaConfig;
    private NoticeController notices;
    private HlsOrigin hlsOrigin;
    private OverlayService renderer;
    private DisplayManager displays;
    private boolean bound, suiteInitialized;
    private volatile boolean destroyed;
    private volatile long screenGeneration;
    private final Runnable revalidateVideo = () -> {
        if (!destroyed) notices.closeUntrustedVideo(hlsOrigin.current());
    };

    private final ServiceConnection overlayConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (destroyed) return;
            renderer = ((OverlayService.LocalBinder) binder).service();
            notices.setOverlay(renderer.notices());
            applySuite(suiteSnapshot);
            renderer.suite().mqttChanged(MQTT_CONNECTED);
            connectMqtt();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            notices.setOverlay(null);
            renderer = null;
        }
    };

    private final BroadcastReceiver screenChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) screenOff();
            else if (OverlayService.screenOn(ControlService.this)) screenOn();
        }
    };

    private final DisplayManager.DisplayListener displayChanges = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { }
        @Override public void onDisplayRemoved(int id) { }
        @Override public void onDisplayChanged(int id) {
            if (id != Display.DEFAULT_DISPLAY) return;
            if (OverlayService.screenOn(ControlService.this)) screenOn();
            else screenOff();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        notices = new NoticeController(main, this::publishNoticeStatus);
        suiteDevice = prefs.device();
        suiteBaseTopic = prefs.v2Topic();
        suiteAvailabilityTopic = prefs.availTopic();
        brokerTls = prefs.tls();
        if (SuiteProtocol.identifier(suiteDevice)) {
            suiteStorage = new SuiteStorage(this, suiteDevice);
            suiteLease = new SuiteStorageLease(suiteStorage);
            submitSuite(this::initializeSuite);
        }
        startForegroundNotice();
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenChanges, filter);
        displays = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        if (displays != null) displays.registerDisplayListener(displayChanges, main);
        addKeepAliveWindow();
        scheduleWatchdog();
        RUNNING = true;
        bound = bindService(new Intent(this, OverlayService.class), overlayConnection, BIND_AUTO_CREATE);
        if (!bound) connectMqtt();
    }

    /**
     * Universal safety net for any TV ROM that eventually evicts a background
     * service. A periodic alarm re-issues startService so the MQTT listener
     * comes back on its own. It is gated on the autostart pref (see
     * {@link BootReceiver}), so an explicit Stop from the UI stays stopped.
     * This covers plain kills; the few OEMs that additionally force-stop the
     * whole package (which also cancels alarms) are handled separately by
     * rendering the camera as an overlay instead of an activity.
     */
    private void scheduleWatchdog() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            Intent i = new Intent(this, BootReceiver.class).setAction(BootReceiver.ACTION_WATCHDOG);
            int piFlags = (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0)
                    | PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent pi = PendingIntent.getBroadcast(this, 1, i, piFlags);
            long interval = 15 * 60 * 1000L;   // ~15 min, inexact (battery-friendly)
            am.setInexactRepeating(AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + interval, interval, pi);
        } catch (Throwable t) {
            LAST_ERROR = "watchdog: " + t.getMessage();
        }
    }

    /**
     * Some TV ROMs (e.g. MiTV) deny foreground-service promotion for non-OEM apps,
     * so {@code startForeground} alone does not stop the system from evicting us when
     * the app is backgrounded. Owning a window in the WindowManager keeps the process
     * at "visible" priority, which survives Home/background without the OEM whitelist.
     * The window is a single transparent pixel in the top-left corner — invisible to
     * the user but a real, drawn window as far as the system is concerned.
     */
    private void addKeepAliveWindow() {
        if (keepAlive != null || !OverlayService.canShow(this)) return;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            keepAlive = new View(this);
            keepAlive.setBackgroundColor(Color.TRANSPARENT);
            int type = OverlayService.windowType();
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    1, 1, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = 0;
            lp.y = 0;
            wm.addView(keepAlive, lp);
        } catch (Throwable t) {
            keepAlive = null;
            LAST_ERROR = "keepalive: " + t.getMessage();
        }
    }

    private void removeKeepAliveWindow() {
        if (keepAlive == null) return;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.removeView(keepAlive);
        } catch (Throwable ignored) {}
        keepAlive = null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    private void screenOn() {
        addKeepAliveWindow();
        if (renderer != null) renderer.suite().screenChanged(true);
    }

    private void screenOff() {
        screenGeneration++;
        if (renderer != null) renderer.suite().screenChanged(false);
        notices.close();
        removeKeepAliveWindow();
        if (renderer != null && renderer.stopCamera()) publishState("idle");
    }

    private void connectMqtt() {
        if (destroyed || mqtt != null || (bound && renderer == null)
                || (suiteStorage != null && !suiteInitialized)) return;
        BROKER = prefs.host() + ":" + prefs.port();
        if (prefs.host().isEmpty()) {
            LAST_ERROR = "MQTT broker is not configured";
            return;
        }
        final String topic = prefs.cmdTopic();
        final String originTopic = prefs.hlsOriginTopic();
        final String suiteTopic = suiteStorage == null ? null : suiteBaseTopic + "command";
        final String user = prefs.user();
        final String password = prefs.pass();
        final boolean authenticatedTls = brokerTls && !user.isEmpty() && !password.isEmpty();
        final String privateTopic = suiteTopic != null && authenticatedTls ? suiteBaseTopic + "private" : null;
        hlsOrigin = new HlsOrigin(prefs.host());
        String clientId = "camoverlay-" + prefs.device() + "-" + (System.currentTimeMillis() % 100000);
        mqtt = new MqttClient(
                prefs.host(), prefs.port(), clientId, user, password,
                topic, originTopic, suiteAvailabilityTopic, "offline", suiteTopic, privateTopic, brokerTls, prefs.caPem(),
                new MqttClient.Listener() {
                    public void onConnected() {
                        if (destroyed) return;
                        MQTT_CONNECTED = true;
                        LAST_ERROR = "-";
                        main.post(() -> updateSuiteConnectivity(true));
                        if (suiteTopic != null) {
                            suiteConnectionEpoch++;
                            if (!submitSuite(() -> refreshSuite(System.currentTimeMillis()))) scheduleSuite(1000L);
                        }
                    }
                    public void onMessage(String receivedTopic, String payload, boolean retained) {
                        if (destroyed) return;
                        if (originTopic.equals(receivedTopic)) {
                            // Brokers clear the RETAIN flag for normal live delivery of retained updates.
                            if (hlsOrigin.update(payload)) revalidateVideo();
                        } else if (topic.equals(receivedTopic)) {
                            handleCommand(payload, retained, hlsOrigin.current());
                        } else if (receivedTopic.equals(suiteTopic)) {
                            handleSuiteCommand(payload, retained, false);
                        } else if (receivedTopic.equals(privateTopic)) {
                            handleSuiteCommand(payload, retained, true);
                        }
                    }
                    public void onDisconnected(String reason) {
                        if (destroyed) return;
                        MQTT_CONNECTED = false;
                        mqttGeneration++;
                        main.post(() -> updateSuiteConnectivity(false));
                        if (hlsOrigin.reset()) revalidateVideo();
                        LAST_ERROR = reason;
                    }
                });
        mqtt.start();
    }

    private final Runnable sweepSuite = () -> {
        if (!destroyed && !submitSuite(() -> refreshSuite(System.currentTimeMillis()))) {
            scheduleSuite(1000L);
        }
    };

    private void initializeSuite() {
        suiteState = new SuiteState(suiteLease, new SuiteState.Display() {
            @Override public String validateSettings(JSONObject settings) { return OverlayStyle.validateSettings(settings); }
            @Override public String validateFixed(JSONObject item) { return OverlayStyle.validateFixed(item); }
        });
        if (suiteState.readable()) {
            suiteState.sweep(System.currentTimeMillis());
            updateSuiteSnapshot();
        }
        refreshSuite(System.currentTimeMillis());
        main.post(() -> {
            if (destroyed) return;
            // The layer policy was posted first. An overlay binding that arrives later applies it before connecting.
            suiteInitialized = true;
            connectMqtt();
        });
    }

    private void handleSuiteCommand(String payload, boolean retained, boolean privateRoute) {
        SuiteProtocol.Command command = SuiteProtocol.Command.parse(payload);
        if (command == null || destroyed) return;
        long connection = mqttGeneration;
        long screen = screenGeneration;
        if (!submitSuite(() -> {
            if (suiteState == null || destroyed || mqttGeneration != connection) return;
            long now = System.currentTimeMillis();
            if (suiteState.sweep(now)) updateSuiteSnapshot();
            long previous = suiteState.revision();
            SuiteProtocol.Reply reply = suiteState.receive(command, retained, privateRoute, now,
                    (action, data, expiresAt) -> dispatchSuite(action, data, expiresAt, screen, connection));
            if (previous != suiteState.revision()) updateSuiteSnapshot();
            if ("state.get".equals(command.action) && "applied".equals(reply.status)) publishSuiteState = true;
            refreshSuite(System.currentTimeMillis());
            publishSuiteReply(command, reply, connection);
        })) {
            MqttClient client = mqtt;
            if (client != null) outgoing.execute(() -> publishSuiteReply(command,
                    new SuiteProtocol.Reply(command.action, "rejected", suiteRevision, "queue_full"), connection));
        }
    }

    private String dispatchSuite(String action, JSONObject data, long expiresAt, long screen, long connection) {
        // This transport-only flag must not enter the display schema or persisted state.
        data.remove("private");
        AtomicBoolean claimed = new AtomicBoolean();
        FutureTask<String> render = new FutureTask<>(() -> {
            if (!claimed.compareAndSet(false, true)) return "renderer_busy";
            if (destroyed || renderer == null) return "renderer_unavailable";
            if (!MQTT_CONNECTED || connection != mqttGeneration) return "disconnected";
            if (System.currentTimeMillis() >= expiresAt) return "expired";
            if (screen != screenGeneration && ("notice.upsert".equals(action) || "preview.show".equals(action))) {
                return "screen_off";
            }
            return renderer.suite().dispatch(action, data, expiresAt);
        });
        if (!main.post(render)) return "renderer_unavailable";
        try {
            try {
                return render.get(2500L, TimeUnit.MILLISECONDS);
            } catch (TimeoutException blocked) {
                if (claimed.compareAndSet(false, true)) {
                    render.cancel(false);
                    return "renderer_busy";
                }
                return render.get();
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } catch (ExecutionException unavailable) {
            return "renderer_unavailable";
        } finally {
            if (claimed.compareAndSet(false, true)) render.cancel(false);
            main.removeCallbacks(render);
        }
    }

    private boolean submitSuite(Runnable task) {
        try {
            suiteWorker.execute(task);
            return true;
        } catch (RejectedExecutionException full) {
            return false;
        }
    }

    private void updateSuiteSnapshot() {
        JSONObject snapshot = suiteState.state();
        suiteSnapshot = snapshot;
        suiteRevision = suiteState.revision();
        publishSuiteState = true;
        main.post(() -> applySuite(snapshot));
    }

    private void applySuite(JSONObject snapshot) {
        if (destroyed || renderer == null || snapshot == null || snapshot != suiteSnapshot) return;
        SuiteRenderer suite = renderer.suite();
        suite.apply(SuiteProtocol.object(snapshot, "settings"), SuiteProtocol.object(snapshot, "fixed"));
        if (!suite.notificationsEnabled()) notices.close();
        if (!suite.overlayEnabled() && renderer.stopCamera()) publishState("idle");
    }

    private void updateSuiteConnectivity(boolean connected) {
        if (!destroyed && renderer != null) renderer.suite().mqttChanged(connected);
    }

    private void refreshSuite(long now) {
        if (suiteState == null || destroyed) return;
        if (suiteState.sweep(now)) updateSuiteSnapshot();
        long connection = suiteConnectionEpoch;
        if (suiteAnnouncedEpoch != connection) {
            suiteAnnouncedEpoch = connection;
            publishSuiteState = suiteState.readable();
            publishSuiteCapabilities = true;
            publishedHaConfig = null;
        }
        MqttClient client = mqtt;
        boolean discoveryPending = false;
        if (client != null && client.hasV2Subscription()) {
            if (publishSuiteState && suiteState.readable()) {
                publishSuiteState = !client.publishQos1(suiteBaseTopic + "state", suiteState.state().toString(), true);
            }
            if (publishSuiteCapabilities) {
                String values = capabilities();
                if (values != null) publishSuiteCapabilities = !client.publishQos1(suiteBaseTopic + "capabilities", values, true);
            }
            discoveryPending = !publishHaConfig(client);
        }
        long expiry = suiteState.nextExpiry();
        // Recheck wall-clock corrections and retry a publication deferred by transport backpressure.
        long delay = Math.min(60_000L, Math.max(1000L, expiry - now));
        scheduleSuite(publishSuiteState || publishSuiteCapabilities || discoveryPending ? Math.min(3000L, delay) : delay);
    }

    private boolean publishHaConfig(MqttClient client) {
        if (!suiteState.haDiscoveryKnown()) return true;
        JSONObject settings = SuiteProtocol.object(suiteState.state(), "settings");
        try {
            String payload = settings.optBoolean(HaDiscovery.SETTING)
                    ? HaDiscovery.payload(suiteDevice, settings.optString("device_name", "CamOverlay " + suiteDevice),
                            firmwareVersion(), suiteBaseTopic, suiteAvailabilityTopic)
                    : "";
            if (payload.equals(publishedHaConfig)) return true;
            if (!client.publishQos1(HaDiscovery.topic(suiteDevice), payload, true)) return false;
            publishedHaConfig = payload;
            return true;
        } catch (JSONException unavailable) {
            return false;
        }
    }

    private void scheduleSuite(long delay) {
        main.removeCallbacks(sweepSuite);
        if (!destroyed) main.postDelayed(sweepSuite, delay);
    }

    private void publishSuiteReply(SuiteProtocol.Command command, SuiteProtocol.Reply reply, long connection) {
        MqttClient client = mqtt;
        if (destroyed || client == null || connection != mqttGeneration || !client.hasV2Subscription()) return;
        try {
            client.publishQos1(suiteBaseTopic + "reply/" + command.clientId,
                    reply.json(command.requestId).toString(), false);
        } catch (JSONException ignored) { }
    }

    private String firmwareVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException unavailable) {
            return "unknown";
        }
    }

    private String capabilities() {
        try {
            Point dimensions = new Point();
            WindowManager manager = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (manager != null) manager.getDefaultDisplay().getRealSize(dimensions);
            JSONArray actions = new JSONArray();
            for (String action : SuiteProtocol.ACTIONS) actions.put(action);
            MqttClient client = mqtt;
            boolean privateNotices = brokerTls && client != null && client.hasPrivateSubscription();
            JSONObject caps = new JSONObject().put("v", SuiteProtocol.VERSION).put("device_id", suiteDevice)
                    .put("firmware", firmwareVersion()).put("android_sdk", Build.VERSION.SDK_INT)
                    .put("schemas", new JSONArray().put(1).put(2)).put("actions", actions)
                    .put("availability_topic", suiteAvailabilityTopic).put("mqtt_tls", brokerTls)
                    .put("media_formats", new JSONArray().put("image/jpeg").put("image/png").put("image/webp")
                            .put("image/mdi").put("hls_intercom_v1"))
                    .put("features", new JSONObject().put("private_notices", privateNotices).put("pairing_qr", true)
                            .put("broker_migration", false).put("general_video", false).put("ha_discovery", true))
                    .put("display", new JSONObject().put("width", dimensions.x).put("height", dimensions.y));
            if (privateNotices) caps.put("private_topic", suiteBaseTopic + "private");
            return caps.toString();
        } catch (Exception unavailable) {
            return null;
        }
    }

    private void revalidateVideo() {
        main.removeCallbacks(revalidateVideo);
        main.post(revalidateVideo);
    }

    /** Runs on the MQTT reader thread. Only validated notice metadata and bounded images reach main. */
    private void handleCommand(String payload, boolean retained, URI originSnapshot) {
        long now = System.currentTimeMillis();
        long elapsed = SystemClock.elapsedRealtime();
        long generation = screenGeneration;
        LAST_CMD_TIME = now;
        String action;
        String size = "quarter", corner = "br", url = null;
        String[] cameras = null;
        try {
            String trimmed = payload.trim();
            if (trimmed.startsWith("{")) {
                JSONTokener tokens = new JSONTokener(trimmed);
                Object value = tokens.nextValue();
                if (!(value instanceof JSONObject) || tokens.nextClean() != 0) {
                    throw new JSONException("invalid command");
                }
                JSONObject json = (JSONObject) value;
                action = json.optString("action", "");
                if ("notify".equals(action)) {
                    LAST_CMD = "notify";
                    NoticeCommand.Parsed parsed = NoticeCommand.parse(json, retained, now, originSnapshot);
                    LAST_CMD = "notify " + parsed.command.kind;
                    long absoluteDeadline = elapsed + (parsed.command.expiresAt - now);
                    long displayDeadline = Math.min(absoluteDeadline, elapsed + parsed.command.duration);
                    boolean screenAtReceipt = OverlayService.screenOn(this);
                    boolean admitted = commands.submit(() -> {
                        if (destroyed) return;
                        if (parsed.command.isVideo() && originSnapshot != hlsOrigin.current()) {
                            publishNoticeStatus(parsed.command, "skipped", "hls_origin_changed");
                            return;
                        }
                        boolean screenOn = screenAtReceipt && generation == screenGeneration
                                && OverlayService.screenOn(this);
                        notices.receive(parsed, absoluteDeadline, displayDeadline, screenOn,
                                OverlayService.hasPermission(this), originSnapshot);
                    });
                    if (!admitted) publishNoticeStatus(parsed.command, "skipped", "queue_full");
                    return;
                }
                if ("pip".equals(action) || "full".equals(action)) {
                    size = json.optString("size", size);
                    corner = json.optString("corner", corner);
                    if (json.has("url")) url = json.optString("url");
                    JSONArray arr = json.optJSONArray("cameras");
                    if (arr != null && arr.length() > 0) {
                        cameras = new String[Math.min(arr.length(), 4)];
                        for (int k = 0; k < cameras.length; k++) cameras[k] = arr.optString(k);
                    }
                }
            } else {
                String[] parts = trimmed.split("\\s+", 4);
                action = parts[0];
                if (parts.length > 1) size = parts[1];
                if (parts.length > 2) corner = parts[2];
            }
        } catch (JSONException | StackOverflowError invalid) {
            LAST_ERROR = "invalid MQTT command";
            return;
        }

        if (!"pip".equals(action) && !"full".equals(action) && !"stop".equals(action)) {
            LAST_CMD = "unknown";
            LAST_ERROR = "unknown MQTT action";
            return;
        }
        LAST_CMD = action;
        if ("stop".equals(action)) {
            commands.stop(this::stopWindows);
            return;
        }
        final String cameraSize = "small".equals(size) ? "small" : "quarter";
        final String cameraCorner = "tl".equals(corner) || "tr".equals(corner) || "bl".equals(corner)
                ? corner : "br";
        final String[] urls = cameras != null ? cameras : new String[]{ url };
        commands.submit(() -> {
            if (generation == screenGeneration) dispatchCamera(action, cameraSize, cameraCorner, urls);
        });
    }

    private void stopWindows() {
        if (destroyed) return;
        notices.close();
        if (renderer != null) renderer.stopCamera();
        publishState("idle");
    }

    private void dispatchCamera(String action, String size, String corner, String[] urls) {
        if (destroyed) return;
        if ("full".equals(action)) {
            // Full-screen as an overlay window (NOT an Activity): on MiTV, pausing
            // an activity force-stops the whole package, which would kill this
            // service too. A service-owned overlay survives backgrounding.
            int[] cr = gridDims(urls.length);
            Intent i = new Intent(this, OverlayService.class);
            i.putExtra("action", "show");
            i.putExtra("mode", "full");
            i.putExtra("cols", cr[0]);
            i.putExtra("rows", cr[1]);
            i.putExtra("urls", urls);
            publishState(renderer != null && renderer.showCamera(i) ? "full" : "idle");
        } else if ("pip".equals(action)) {
            int[] cr = gridDims(urls.length);
            int cols = cr[0], rows = cr[1];
            int totalW = pipWidth(size);
            int cellW = totalW / cols;
            int cellH = Math.round(cellW * 9f / 16f);
            Intent i = new Intent(this, OverlayService.class);
            i.putExtra("action", "show");
            i.putExtra("mode", "pip");
            i.putExtra("cols", cols);
            i.putExtra("rows", rows);
            i.putExtra("cellW", cellW);
            i.putExtra("cellH", cellH);
            i.putExtra("corner", corner);
            i.putExtra("margin", 24);
            i.putExtra("urls", urls);
            publishState(renderer != null && renderer.showCamera(i) ? "pip:" + size + ":" + corner : "idle");
        }
    }

    /** Total PiP block width: 1/2 (quarter) or 1/4 (small) of the current screen width. */
    private int pipWidth(String size) {
        Point p = new Point();
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            Display d = wm.getDefaultDisplay();
            d.getRealSize(p);
        } catch (Throwable t) { p.x = 1280; p.y = 720; }
        int screenW = p.x;                                            // current-orientation width
        return "small".equals(size) ? screenW / 4 : screenW / 2;      // 1/4 or 1/2 of screen width
    }

    /** Grid columns/rows for a given camera count (1..4). Shared with OverlayService. */
    static int[] gridDims(int n) {
        if (n <= 1) return new int[]{1, 1};
        if (n == 2) return new int[]{2, 1};
        return new int[]{2, 2};                                       // 3 or 4 cameras
    }

    private void publishState(String state) {
        MqttClient client = mqtt;
        if (client != null) outgoing.execute(() -> client.publish(prefs.stateTopic(), state, true));
    }

    private void publishNoticeStatus(NoticeCommand command, String status, String reason) {
        LAST_NOTICE = command.kind + " " + status + (reason == null ? "" : " " + reason);
        MqttClient client = mqtt;
        if (client == null) return;
        outgoing.execute(() -> {
            try {
                JSONObject data = new JSONObject();
                data.put("event_id", command.eventId);
                data.put("kind", command.kind);
                data.put("status", status);
                if (reason != null) data.put("reason", reason);
                client.publish(prefs.noticeStatusTopic(), data.toString(), false);
            } catch (JSONException ignored) { }
        });
    }

    private void startForegroundNotice() {
        String chan = "camoverlay";
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel c = new NotificationChannel(chan, "CamOverlay", NotificationManager.IMPORTANCE_MIN);
            c.setShowBadge(false);
            nm.createNotificationChannel(c);
        }
        Intent open = new Intent(this, MainActivity.class);
        int piFlags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, chan)
                : new Notification.Builder(this);
        b.setContentTitle("CamOverlay")
                .setContentText("Слушает команды MQTT")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true)
                .setContentIntent(pi);
        if (Build.VERSION.SDK_INT >= 16) b.setPriority(Notification.PRIORITY_MIN);
        startForeground(1, b.build());
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (suiteLease != null) suiteLease.revoke();
        RUNNING = false;
        MQTT_CONNECTED = false;
        unregisterReceiver(screenChanges);
        if (displays != null) displays.unregisterDisplayListener(displayChanges);
        notices.destroy();
        removeKeepAliveWindow();
        if (renderer != null) renderer.stopCamera();
        if (bound) unbindService(overlayConnection);
        main.removeCallbacksAndMessages(null);
        MqttClient client = mqtt;
        mqtt = null;
        if (client != null) client.stop(); // Loss of the socket publishes the broker's Last-Will.
        outgoing.shutdownNow();
        suiteWorker.getQueue().clear();
        if (suiteStorage != null) submitSuite(suiteStorage::close);
        suiteWorker.shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
