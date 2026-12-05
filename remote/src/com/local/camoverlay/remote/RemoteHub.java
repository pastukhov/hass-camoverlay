package com.local.camoverlay.remote;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

final class RemoteHub {
    private static final long PROBE_PERIOD = 25_000;
    private static final long PROOF_LIFETIME = 45_000;
    private static final long PRIVATE_PROOF_LIFETIME = 5 * 60_000L;
    private static final int MAX_PENDING = 64;
    private static RemoteHub instance;

    static synchronized RemoteHub get(Context context) {
        if (instance == null) instance = new RemoteHub(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final LocalStore store;
    final String client;
    private final ScheduledThreadPoolExecutor network = new ScheduledThreadPoolExecutor(1, runnable ->
            new Thread(runnable, "camoverlay-mqtt"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Tv> televisions = new LinkedHashMap<>();
    private final Map<String, Pending> pending = new HashMap<>();
    private final ArrayDeque<Long> mirrorTimes = new ArrayDeque<>();
    private final ArrayDeque<Long> removalTimes = new ArrayDeque<>();
    private final Map<String, Set<String>> mirrored = new LinkedHashMap<>();
    private final AtomicInteger mirrorWork = new AtomicInteger(0);
    private final AtomicInteger incomingWork = new AtomicInteger(0);
    private volatile BrokerProfile profile;
    private volatile List<LocalStore.Device> devices;
    private volatile LocalStore.Policy policy;
    private volatile Snapshot snapshot = new Snapshot("Брокер не подключён", Collections.emptyMap());
    private volatile boolean listening;
    private volatile boolean ui;
    private volatile Runnable observer;
    private volatile Session session;
    private String connectionStatus = "Брокер не подключён";
    private long nextConnect;
    private int retrySeconds = 2;

    private RemoteHub(Context context) {
        this.context = context;
        java.util.logging.Logger.getLogger("org.eclipse.paho.client.mqttv3").setLevel(java.util.logging.Level.OFF);
        store = new LocalStore(context);
        client = store.client();
        profile = store.profile();
        devices = freeze(store.devices(profile));
        policy = store.policy();
        network.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
    }

    Snapshot snapshot() { return snapshot; }
    BrokerProfile profile() { return profile; }
    List<LocalStore.Device> devices() { return devices; }
    LocalStore.Policy policy() { return policy; }
    boolean isListening() { return listening; }

    void show(Runnable observer) {
        this.observer = observer;
        ui = observer != null;
        network.execute(this::tick);
    }

    void listener(boolean listening) {
        this.listening = listening;
        network.execute(() -> {
            if (!listening) mirrored.clear();
            tick();
        });
    }

    void setProfile(BrokerProfile next) throws Exception {
        BrokerProfile previous = profile;
        boolean changed = !next.sameCredentials(previous);
        if (changed || !next.restricted) {
            setPolicy(policy.off());
        }
        store.saveBroker(next);
        profile = next;
        devices = freeze(store.devices(next));
        if (changed) snapshot = new Snapshot("Подключение к брокеру…", Collections.emptyMap());
        network.execute(() -> restart(changed));
    }

    void saveDevice(String id, String label) {
        BrokerProfile current = profile;
        if (current == null) throw new IllegalStateException("Сначала сохраните брокер");
        if (label.trim().length() > 64) throw new IllegalArgumentException("Имя может содержать до 64 символов");
        LocalStore.Device device = new LocalStore.Device(id, label);
        List<LocalStore.Device> list = new ArrayList<>(devices);
        boolean added = list.removeIf(item -> item.id.equals(id));
        if (list.size() >= LocalStore.MAX_TVS) throw new IllegalArgumentException("Достигнут предел списка телевизоров");
        list.add(device);
        store.saveDevices(current, list);
        devices = freeze(list);
        network.execute(() -> {
            if (!added) restart(false);
            else publishSnapshot();
        });
    }

    void removeDevice(String id) {
        List<LocalStore.Device> list = new ArrayList<>(devices);
        if (!list.removeIf(device -> device.id.equals(id))) return;
        store.saveDevices(profile, list);
        devices = freeze(list);
        LocalStore.Policy before = policy;
        Set<String> targets = new HashSet<>(before.targets);
        targets.remove(id);
        setPolicy(new LocalStore.Policy(before.enabled && !targets.isEmpty(), before.binding, targets, before.apps,
                before.excluded, before.caller, before.missed, before.text, before.images));
        network.execute(() -> restart(false));
    }

    void setPolicy(LocalStore.Policy next) {
        policy = next;
        store.savePolicy(next);
        network.execute(() -> {
            mirrored.clear();
            for (Tv tv : televisions.values()) cancelPrivateProbe(tv);
            tick();
        });
    }

    void reconnect() {
        network.execute(() -> restart(false));
    }

    void command(Set<String> ids, String action, JSONObject data, Map<String, Long> revisions) {
        final Session origin = session;
        long submitted = SystemClock.elapsedRealtime();
        network.execute(() -> {
            for (String id : ids) {
                Tv tv = televisions.get(id);
                if (tv == null) continue;
                if (action.equals("state.get")) {
                    probe(tv, true);
                    continue;
                }
                Long revision = revisions.get(id);
                if (session != origin || !ready(tv) || SystemClock.elapsedRealtime() - submitted > 2_000) {
                    tv.result = "Недоступен · отправьте повторно после подключения";
                } else if (Wire.revisionRequired(action) && (revision == null || revision != tv.revision || tv.refreshRequired)) {
                    tv.result = "Ревизия изменилась · обновите форму";
                } else {
                    send(tv, action, data, revision, true, false, Wire.COMMAND_TTL);
                }
            }
            publishSnapshot();
        });
    }

    void mirror(String key, String app, boolean remove, LocalStore.Policy selected, Supplier<JSONObject> payload) {
        Session origin = session;
        if (origin == null || !origin.ready || !canMirror(selected, app) || !unlocked()) return;
        if (mirrorWork.incrementAndGet() > 12) {
            mirrorWork.decrementAndGet();
            return;
        }
        long read = SystemClock.elapsedRealtime();
        network.execute(() -> {
            try {
                mirrorNow(origin, key, app, remove, selected, payload, read);
            } finally {
                mirrorWork.decrementAndGet();
            }
        });
    }

    private void mirrorNow(Session origin, String key, String app, boolean remove,
                           LocalStore.Policy selected, Supplier<JSONObject> payload, long started) {
        if (session != origin || !canMirror(selected, app) || !unlocked() ||
                SystemClock.elapsedRealtime() - started > 1_800) return;
        String id = Wire.privateId(client, app, key);
        Set<String> previous = mirrored.get(id);
        List<Tv> targets = new ArrayList<>();
        for (String chosen : selected.targets) {
            Tv tv = televisions.get(chosen);
            if (privateReady(tv) && (!remove || previous != null && previous.contains(chosen))) {
                targets.add(tv);
            }
        }
        if (targets.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        ArrayDeque<Long> activity = remove ? removalTimes : mirrorTimes;
        while (!activity.isEmpty() && now - activity.peekFirst() > 60_000) activity.removeFirst();
        if (activity.size() >= (remove ? 60 : 30)) return;
        if (remove) mirrored.remove(id);
        JSONObject data;
        try {
            data = remove ? Wire.object("id", id) : payload.get();
            if (data == null || !canMirror(selected, app) || !unlocked()
                    || SystemClock.elapsedRealtime() - started > 1_800) return;
            data.put("id", id);
            data.put("private", true);
        } catch (RuntimeException | JSONException badNotification) {
            return;
        }
        Set<String> sent = new HashSet<>();
        for (Tv tv : targets) {
            if (!canMirror(selected, app) || !unlocked()) break;
            if (send(tv, remove ? "notice.remove" : "notice.upsert", data, null, false, false, 8_000)) sent.add(tv.id);
        }
        if (!sent.isEmpty()) activity.addLast(now);
        if (!remove && !sent.isEmpty()) {
            if (mirrored.size() >= 64) mirrored.remove(mirrored.keySet().iterator().next());
            mirrored.put(id, sent);
        }
    }

    private boolean canMirror(LocalStore.Policy selected, String app) {
        BrokerProfile current = profile;
        return policy == selected && selected.allows(app) && listening && current != null && current.tls && current.restricted
                && current.scope().equals(selected.binding) && MirrorListener.accessGranted(context);
    }

    private boolean unlocked() {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        return power != null && power.isInteractive() && keyguard != null
                && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
    }

    private boolean shouldConnect() {
        return profile != null && !devices.isEmpty() && (ui || listening && policy.enabled && profile.restricted
                && profile.scope().equals(policy.binding));
    }

    private boolean ready(Tv tv) {
        Session current = session;
        return tv != null && tv.online && !tv.denied && tv.stateCurrent && current != null
                && current.profile == profile && current.ready && current.mqtt.isConnected()
                && tv.proofUntil > SystemClock.elapsedRealtime();
    }

    private boolean privateSupported(Tv tv) {
        Session current = session;
        return ready(tv) && current != null && current.profile.tls && current.profile.restricted
                && tv.remoteTls && tv.privateActions;
    }

    private boolean privateReady(Tv tv) {
        return privateSupported(tv) && tv.privateProofUntil > SystemClock.elapsedRealtime();
    }

    private void tick() {
        long now = SystemClock.elapsedRealtime();
        if (!shouldConnect()) {
            if (session != null) drop("Брокер отключён");
            return;
        }
        if (session == null && now >= nextConnect) connect();
        boolean changed = false;
        Iterator<Map.Entry<String, Pending>> entries = pending.entrySet().iterator();
        while (entries.hasNext()) {
            Pending request = entries.next().getValue();
            if (now < request.timeout) continue;
            entries.remove();
            if (request.manual) request.tv.result = "ТВ не подтвердил команду · проверьте состояние";
            if (request.action.equals("state.get")) request.tv.probePending = false;
            if (request.privateProof) request.tv.privateProbePending = false;
            changed = true;
        }
        if (session != null && session.ready) {
            for (Tv tv : televisions.values()) {
                if (tv.online && now >= tv.nextProbe && (ui || policy.targets.contains(tv.id))) probe(tv, false);
                if (tv.proofUntil != 0 && now >= tv.proofUntil) {
                    tv.proofUntil = 0;
                    changed = true;
                }
                if (tv.privateProofUntil != 0 && now >= tv.privateProofUntil) {
                    tv.privateProofUntil = 0;
                    changed = true;
                }
                if (listening && policy.enabled && policy.targets.contains(tv.id)) {
                    probePrivate(tv, now);
                }
            }
        }
        if (changed) publishSnapshot();
    }

    private void restart(boolean clearCache) {
        drop(profile == null ? "Брокер не настроен" : "Брокер отключён");
        if (clearCache) televisions.clear();
        Set<String> desired = new HashSet<>();
        for (LocalStore.Device device : devices) {
            desired.add(device.id);
            televisions.computeIfAbsent(device.id, Tv::new);
        }
        televisions.keySet().retainAll(desired);
        retrySeconds = 2;
        nextConnect = 0;
        publishSnapshot();
        tick();
    }

    private void connect() {
        BrokerProfile current = profile;
        connectionStatus = "Подключение к брокеру…";
        publishSnapshot();
        try {
            Session attempt = new Session(new MqttAsyncClient(current.address(), client, new MemoryPersistence()), current);
            session = attempt;
            attempt.mqtt.setCallback(new MqttCallbackExtended() {
                @Override public void connectComplete(boolean reconnect, String server) { }

                @Override public void connectionLost(Throwable error) {
                    network.execute(() -> failure(attempt, "Связь с брокером потеряна"));
                }

                @Override public void messageArrived(String topic, MqttMessage message) {
                    byte[] data = message.getPayload();
                    if (data.length > Wire.MAX_REPLY) return;
                    if (incomingWork.incrementAndGet() > 64) {
                        incomingWork.decrementAndGet();
                        return;
                    }
                    network.execute(() -> {
                        try {
                            receive(attempt, topic, data, message.isRetained());
                        } finally {
                            incomingWork.decrementAndGet();
                        }
                    });
                }

                @Override public void deliveryComplete(org.eclipse.paho.client.mqttv3.IMqttDeliveryToken token) { }
            });
            attempt.mqtt.connect(current.connectOptions(), null, result(attempt, () -> subscribe(attempt)));
        } catch (Exception failure) {
            failure(session, "Проверьте адрес, сертификат и доступ к брокеру");
        }
    }

    private void subscribe(Session attempt) {
        List<String> topics = new ArrayList<>();
        for (LocalStore.Device device : devices) {
            Tv tv = televisions.computeIfAbsent(device.id, Tv::new);
            topics.add(Wire.base(tv.id) + "availability");
            topics.add(Wire.base(tv.id) + "v2/state");
            topics.add(Wire.base(tv.id) + "v2/capabilities");
            topics.add(Wire.base(tv.id) + "v2/reply/" + client);
        }
        int[] qos = new int[topics.size()];
        java.util.Arrays.fill(qos, 1);
        try {
            attempt.mqtt.subscribe(topics.toArray(new String[0]), qos, null, new IMqttActionListener() {
                @Override public void onSuccess(IMqttToken token) {
                    network.execute(() -> subscribed(attempt, topics, token.getGrantedQos()));
                }

                @Override public void onFailure(IMqttToken token, Throwable cause) {
                    network.execute(() -> failure(attempt, "Брокер отклонил подписки"));
                }
            });
        } catch (Exception error) {
            failure(attempt, "Брокер отклонил подписки");
        }
    }

    private void subscribed(Session attempt, List<String> topics, int[] granted) {
        if (session != attempt || profile != attempt.profile || !shouldConnect()) return;
        for (int i = 0; i < topics.size(); i++) {
            if (granted != null && (granted.length <= i || granted[i] > 1)) {
                String id = topics.get(i).split("/", 4)[1];
                Tv tv = televisions.get(id);
                if (tv != null) tv.denied = true;
            }
        }
        attempt.ready = true;
        retrySeconds = 2;
        connectionStatus = attempt.profile.tls ? "Брокер подключён · TLS проверен" : "Брокер подключён · без TLS";
        publishSnapshot();
    }

    private IMqttActionListener result(Session attempt, Runnable success) {
        return new IMqttActionListener() {
            @Override public void onSuccess(IMqttToken token) {
                network.execute(() -> {
                    if (session == attempt && profile == attempt.profile && shouldConnect()) success.run();
                });
            }

            @Override public void onFailure(IMqttToken token, Throwable cause) {
                network.execute(() -> failure(attempt, "Проверьте TLS, сертификат и учётную запись брокера"));
            }
        };
    }

    private void failure(Session attempt, String message) {
        if (session != attempt) return;
        drop(message);
        nextConnect = SystemClock.elapsedRealtime() + retrySeconds * 1_000L;
        retrySeconds = Math.min(30, retrySeconds * 2);
    }

    private void drop(String reason) {
        Session previous = session;
        session = null;
        connectionStatus = reason;
        for (Pending request : pending.values()) {
            if (request.manual) request.tv.result = "Связь прервалась · проверьте состояние на ТВ";
        }
        pending.clear();
        mirrored.clear();
        for (Tv tv : televisions.values()) {
            tv.online = false;
            tv.stateCurrent = false;
            tv.requiredRevision = -1;
            tv.refreshRequired = false;
            tv.denied = false;
            tv.remoteTls = false;
            tv.privateActions = false;
            tv.proofUntil = 0;
            tv.nextProbe = 0;
            tv.probePending = false;
            tv.privateProofUntil = 0;
            tv.nextPrivateProbe = 0;
            tv.privateProbePending = false;
        }
        publishSnapshot();
        if (previous != null) {
            try {
                previous.mqtt.disconnectForcibly(0, 0, false);
            } catch (Exception ignored) {
                // A failed connection may already be closing.
            }
            try {
                previous.mqtt.close(true);
            } catch (Exception ignored) {
                // This clean-session client is never reused.
            }
        }
    }

    private void receive(Session origin, String topic, byte[] payload, boolean retained) {
        if (session != origin || profile != origin.profile) return;
        String[] parts = topic.split("/", 6);
        if (parts.length < 3 || !parts[0].equals("camoverlay")) return;
        Tv tv = televisions.get(parts[1]);
        if (tv == null) return;
        String text = new String(payload, StandardCharsets.UTF_8);
        if (parts.length == 3 && parts[2].equals("availability")) {
            boolean online = text.equals("online");
            if (online != tv.online) {
                tv.online = online;
                tv.proofUntil = 0;
                tv.nextProbe = 0;
                if (!online) {
                    cancelProbe(tv);
                    cancelPrivateProbe(tv);
                }
                publishSnapshot();
            }
            return;
        }
        if (parts.length < 4 || !parts[2].equals("v2")) return;
        try {
            JSONObject data = new JSONObject(text);
            if (data.optInt("v") != 2) return;
            if (parts.length == 4 && parts[3].equals("state")) {
                long revision = data.optLong("revision", -1);
                if (revision < 0 || data.optJSONObject("settings") == null ||
                        data.optJSONObject("fixed") == null || data.optJSONObject("presets") == null) return;
                tv.state = data;
                tv.stateCurrent = true;
                tv.revision = revision;
                if (revision >= tv.requiredRevision) tv.refreshRequired = false;
            } else if (parts.length == 4 && parts[3].equals("capabilities") && tv.id.equals(data.optString("device_id"))) {
                JSONObject features = data.optJSONObject("features");
                tv.remoteTls = data.optBoolean("mqtt_tls") && features != null && features.optBoolean("private_notices")
                        && Wire.privateTopic(tv.id).equals(data.optString("private_topic"));
                org.json.JSONArray actions = data.optJSONArray("actions");
                boolean upsert = false;
                boolean remove = false;
                if (actions != null) {
                    for (int i = 0; i < actions.length(); i++) {
                        upsert |= "notice.upsert".equals(actions.optString(i));
                        remove |= "notice.remove".equals(actions.optString(i));
                    }
                }
                tv.privateActions = upsert && remove;
                if (!tv.remoteTls || !tv.privateActions) cancelPrivateProbe(tv);
                tv.firmware = data.optString("firmware");
            } else if (parts.length == 5 && parts[3].equals("reply") && parts[4].equals(client) && !retained) {
                handleReply(tv, data);
            } else {
                return;
            }
            publishSnapshot();
        } catch (JSONException malformed) {
            // Do not surface or log broker payloads.
        }
    }

    private void cancelProbe(Tv tv) {
        pending.values().removeIf(item -> item.tv == tv && item.action.equals("state.get"));
        tv.probePending = false;
    }

    private void cancelPrivateProbe(Tv tv) {
        pending.values().removeIf(item -> item.tv == tv && item.privateProof);
        tv.privateProofUntil = 0;
        tv.nextPrivateProbe = 0;
        tv.privateProbePending = false;
    }

    private void probePrivate(Tv tv, long now) {
        if (!privateSupported(tv) || tv.privateProbePending || now < tv.nextPrivateProbe) return;
        tv.nextPrivateProbe = now + PROBE_PERIOD;
        JSONObject marker = Wire.object("id", "probe-" + Wire.requestId(), "private", true);
        tv.privateProbePending = send(tv, "notice.remove", marker, null, false, true, 8_000);
    }

    private void probe(Tv tv, boolean manual) {
        if (tv.probePending) return;
        tv.nextProbe = SystemClock.elapsedRealtime() + PROBE_PERIOD;
        if (session == null || !session.ready || tv.denied || (!tv.online && !manual)) {
            if (manual) tv.result = "Подписки недоступны · проверьте связь и ACL";
            return;
        }
        tv.probePending = send(tv, "state.get", new JSONObject(), null, manual, false, Wire.COMMAND_TTL);
    }

    private boolean send(Tv tv, String action, JSONObject data, Long revision, boolean manual, boolean privateProbe, long ttl) {
        Session current = session;
        if (current == null || profile != current.profile || !current.ready || !current.mqtt.isConnected()) return false;
        if (data.has("private") && !(privateProbe ? privateSupported(tv) : privateReady(tv))) return false;
        boolean tracked = manual || privateProbe || action.equals("state.get");
        if (tracked && pending.size() >= MAX_PENDING) {
            if (manual) tv.result = "Ожидаются подтверждения · попробуйте чуть позже";
            return false;
        }
        String id = Wire.requestId();
        try {
            MqttMessage envelope = new MqttMessage(Wire.command(client, id, action, System.currentTimeMillis() + ttl, revision, data));
            envelope.setQos(1);
            envelope.setRetained(false);
            if (tracked) pending.put(id, new Pending(tv, action, manual, privateProbe));
            current.mqtt.publish(Wire.destination(tv.id, action, data), envelope, null, new IMqttActionListener() {
                @Override public void onSuccess(IMqttToken token) {
                    if (manual) network.execute(() -> {
                        if (session == current && pending.containsKey(id)) {
                            tv.result = "Брокер принял · ждём подтверждения ТВ";
                            publishSnapshot();
                        }
                    });
                }

                @Override public void onFailure(IMqttToken token, Throwable cause) {
                    if (tracked) network.execute(() -> {
                        if (pending.remove(id) != null) {
                            if (action.equals("state.get")) tv.probePending = false;
                            if (privateProbe) tv.privateProbePending = false;
                            if (manual) tv.result = "Брокер не подтвердил отправку";
                            publishSnapshot();
                        }
                    });
                }
            });
            if (manual) tv.result = "Отправлено · ждём брокер";
            return true;
        } catch (Exception failure) {
            pending.remove(id);
            if (manual) tv.result = "Не удалось отправить команду";
            return false;
        }
    }

    private void handleReply(Tv tv, JSONObject reply) {
        String id = reply.optString("request_id");
        Pending request = pending.get(id);
        String action = reply.optString("action");
        long revision = reply.optLong("revision", -1);
        if (request == null || request.tv != tv || !request.action.equals(action) || revision < 0 ||
                request.timeout < SystemClock.elapsedRealtime()) return;
        String status = reply.optString("status");
        if (!status.equals("applied") && !status.equals("conflict") &&
                !status.equals("rejected") && !status.equals("unsupported")) return;
        pending.remove(id);
        if (action.equals("state.get")) {
            tv.probePending = false;
            if (status.equals("applied") && tv.online) {
                tv.proofUntil = SystemClock.elapsedRealtime() + PROOF_LIFETIME;
                tv.requiredRevision = revision;
                if (!tv.stateCurrent || tv.revision < revision) tv.refreshRequired = true;
            }
        }
        if (request.privateProof) {
            tv.privateProbePending = false;
            if (status.equals("applied") && privateSupported(tv)) {
                tv.privateProofUntil = SystemClock.elapsedRealtime() + PRIVATE_PROOF_LIFETIME;
                tv.nextPrivateProbe = tv.privateProofUntil - PROBE_PERIOD;
            } else {
                tv.privateProofUntil = 0;
            }
        }
        if (status.equals("conflict") || status.equals("applied") && Wire.revisionRequired(action)) {
            tv.requiredRevision = revision;
            tv.refreshRequired = tv.revision < revision || status.equals("conflict");
            if (tv.refreshRequired) probe(tv, false);
        }
        if (request.manual) {
            switch (status) {
                case "applied": tv.result = "ТВ подтвердил · ревизия " + revision; break;
                case "conflict": tv.result = "Конфликт · перечитайте настройки перед повтором"; break;
                case "unsupported": tv.result = "Команда отсутствует в прошивке ТВ"; break;
                default: tv.result = rejectReason(reply.optString("reason"));
            }
        }
    }

    private static String rejectReason(String reason) {
        switch (reason) {
            case "screen_off": return "Экран телевизора выключен";
            case "overlay_disabled": return "Оверлей выключен настройками ТВ";
            case "notices_disabled": return "Карточки выключены настройками ТВ";
            case "queue_full": return "Очередь ТВ заполнена";
            case "unknown_preset": return "Пресет с таким ID отсутствует";
            case "expired": return "Истёк срок команды";
            case "tls_required": return "Телевизору требуется защищённое подключение";
            case "storage_failed": return "ТВ не сохранил состояние";
            case "unsupported_media": return "Формат медиа недоступен на ТВ";
            default: return "ТВ отклонил команду";
        }
    }

    private void publishSnapshot() {
        Map<String, ViewTv> copies = new LinkedHashMap<>();
        for (Tv tv : televisions.values()) copies.put(tv.id, new ViewTv(tv, ready(tv), privateSupported(tv), privateReady(tv)));
        snapshot = new Snapshot(connectionStatus, Collections.unmodifiableMap(copies));
        Runnable observer = this.observer;
        if (observer != null) main.post(() -> {
            if (this.observer == observer) observer.run();
        });
    }

    private static List<LocalStore.Device> freeze(List<LocalStore.Device> devices) {
        return Collections.unmodifiableList(new ArrayList<>(devices));
    }

    static final class Snapshot {
        final String broker;
        final Map<String, ViewTv> televisions;

        Snapshot(String broker, Map<String, ViewTv> televisions) {
            this.broker = broker;
            this.televisions = televisions;
        }
    }

    static final class ViewTv {
        final long revision;
        final JSONObject state;
        final boolean refreshRequired;
        final boolean online;
        final boolean live;
        final boolean privateSupported;
        final boolean privateReady;
        final boolean denied;
        final String firmware;
        final String result;

        ViewTv(Tv tv, boolean live, boolean privateSupported, boolean privateReady) {
            revision = tv.revision;
            state = tv.state;
            refreshRequired = tv.refreshRequired;
            online = tv.online;
            this.live = live;
            this.privateSupported = privateSupported;
            this.privateReady = privateReady;
            denied = tv.denied;
            firmware = tv.firmware;
            result = tv.result;
        }
    }

    private static final class Tv {
        final String id;
        long revision = -1;
        long requiredRevision = -1;
        JSONObject state;
        boolean refreshRequired;
        boolean stateCurrent;
        boolean online;
        boolean denied;
        boolean remoteTls;
        boolean privateActions;
        boolean probePending;
        boolean privateProbePending;
        long nextProbe;
        long nextPrivateProbe;
        long privateProofUntil;
        long proofUntil;
        String firmware = "";
        String result = "";

        Tv(String id) { this.id = id; }
    }

    private static final class Pending {
        final Tv tv;
        final String action;
        final boolean manual;
        final boolean privateProof;
        final long timeout;

        Pending(Tv tv, String action, boolean manual, boolean privateProof) {
            this.tv = tv;
            this.action = action;
            this.manual = manual;
            this.privateProof = privateProof;
            timeout = SystemClock.elapsedRealtime() + (privateProof ? 8_000 : Wire.REPLY_TIMEOUT);
        }
    }

    private static final class Session {
        final MqttAsyncClient mqtt;
        final BrokerProfile profile;
        volatile boolean ready;

        Session(MqttAsyncClient mqtt, BrokerProfile profile) {
            this.mqtt = mqtt;
            this.profile = profile;
        }
    }
}
