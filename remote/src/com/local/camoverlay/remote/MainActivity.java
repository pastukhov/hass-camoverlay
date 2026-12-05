package com.local.camoverlay.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = Color.rgb(13, 21, 37);
    private static final int PANEL = Color.rgb(23, 35, 54);
    private static final int INK = Color.rgb(239, 247, 248);
    private static final int SOFT = Color.rgb(174, 193, 212);
    private static final int ACCENT = Color.rgb(128, 225, 207);
    private static final int REQUEST_CA = 300;
    private static final int REQUEST_QR_CAMERA = 301;
    private static final int REQUEST_QR_IMAGE = 302;
    private final Set<String> selected = new LinkedHashSet<>();
    private RemoteHub hub;
    private LinearLayout container;
    private TextView brokerState;
    private LinearLayout tvStates;
    private TextView permissionState;
    private int page;
    private String fixedRecord = "";
    private String presetRecord = "";
    private BrokerForm brokerForm;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        hub = RemoteHub.get(this);
        if (state != null) {
            page = state.getInt("page");
            ArrayList<String> targets = state.getStringArrayList("targets");
            if (targets != null) selected.addAll(targets);
        } else if (hub.devices().size() == 1) {
            selected.add(hub.devices().get(0).id);
        }
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        hub.show(this::refreshStatus);
        refreshStatus();
    }

    @Override protected void onPause() {
        hub.show(null);
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("page", page);
        state.putStringArrayList("targets", new ArrayList<>(selected));
        super.onSaveInstanceState(state);
    }

    private void render() {
        LinearLayout root = column();
        root.setBackgroundColor(BACKGROUND);
        root.setPadding(dp(16), dp(12), dp(16), dp(10));
        TextView title = label(root, "CamOverlay Remote", 27, INK);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        brokerState = label(root, "", 13, ACCENT);
        LinearLayout nav = row(root);
        tab(nav, "Телевизоры", 0);
        tab(nav, "Управление", 1);
        tab(nav, "Уведомления", 2);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        container = column();
        scroll.addView(container);
        tvStates = null;
        permissionState = null;
        if (page == 1) controls();
        else if (page == 2) privacy();
        else catalog();
        setContentView(root);
        refreshStatus();
    }

    private void tab(LinearLayout nav, String text, int target) {
        Button button = action(null, text, target == page, () -> {
            page = target;
            render();
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMarginEnd(dp(3));
        nav.addView(button, params);
    }

    private void catalog() {
        LinearLayout broker = section(container, "Подключение");
        BrokerProfile profile = hub.profile();
        if (profile == null) label(broker, "Добавьте адрес MQTT-брокера для подключения к телевизорам.", 15, SOFT);
        else label(broker, profile.host + ":" + profile.port + (profile.tls ? " · TLS" : " · без TLS"), 16, INK);
        action(broker, "Настроить брокер", true, () -> showBroker(null));
        if (profile != null) action(broker, "Переподключиться", false, hub::reconnect);
        disclosure(broker, "ID пульта для ACL и ответов").addView(selectableText(hub.client));

        LinearLayout targets = section(container, "Каталог телевизоров");
        for (LocalStore.Device device : hub.devices()) {
            CheckBox item = check(targets, displayName(device), selected.contains(device.id));
            item.setOnCheckedChangeListener((view, checked) -> {
                if (checked) selected.add(device.id); else selected.remove(device.id);
            });
            LinearLayout actions = row(targets);
            action(actions, "Изменить", false, () -> deviceDialog(device));
            action(actions, "Удалить", false, () -> new AlertDialog.Builder(this)
                    .setTitle("Удалить из каталога «" + displayName(device) + "»?")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить", (dialog, id) -> {
                        hub.removeDevice(device.id);
                        selected.remove(device.id);
                        render();
                    }).show());
        }
        action(targets, "Добавить вручную", false, () -> {
            if (hub.profile() == null) showBroker(null); else deviceDialog(null);
        });
        LinearLayout pairing = disclosure(targets, "Добавить по QR");
        action(pairing, "Камера", false, () -> startActivityForResult(new Intent(this, QrActivity.class), REQUEST_QR_CAMERA));
        action(pairing, "Открыть изображение", false, () -> openDocument("image/*", REQUEST_QR_IMAGE));
        EditText code = edit(pairing, "Ссылка сопряжения", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        action(pairing, "Прочитать ссылку", false, () -> confirmPair(value(code)));

        tvStates = section(container, "Статус");
    }

    private void deviceDialog(LocalStore.Device existing) {
        LinearLayout fields = dialogFields();
        EditText id = edit(fields, "ID в MQTT", existing == null ? "" : existing.id, InputType.TYPE_CLASS_TEXT);
        id.setEnabled(existing == null);
        EditText name = edit(fields, "Имя в каталоге", existing == null ? "" : existing.name, InputType.TYPE_CLASS_TEXT);
        AlertDialog dialog = editDialog(existing == null ? "Добавить телевизор" : "Имя в каталоге", fields);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> safe(() -> {
            String device = Wire.requireId(value(id));
            hub.saveDevice(device, value(name));
            selected.add(device);
            dialog.dismiss();
            render();
        }));
    }

    private void showBroker(BrokerProfile.Pair pair) {
        BrokerForm editor = new BrokerForm(pair);
        brokerForm = editor;
        editor.show();
    }

    private final class BrokerForm {
        private final LinearLayout fields = dialogFields();
        private final BrokerProfile previous = hub.profile();
        private final BrokerProfile.Pair pair;
        private final EditText host;
        private final EditText port;
        private final EditText login;
        private final EditText password;
        private final CheckBox tls;
        private final CheckBox restricted;
        private final TextView caStatus;
        private String certificate = "";
        private String certEndpoint = "";
        private String certificateRequestEndpoint = "";
        private AlertDialog dialog;

        BrokerForm(BrokerProfile.Pair pair) {
            this.pair = pair;
            BrokerProfile seed = pair == null ? previous : pair.profile;
            boolean familiar = previous != null && seed != null && seed.address().equals(previous.address());
            host = edit(fields, "DNS-имя или IP", seed == null ? "" : seed.host,
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            port = edit(fields, "Порт", seed == null ? "8883" : Integer.toString(seed.port), InputType.TYPE_CLASS_NUMBER);
            tls = check(fields, "TLS с проверкой имени брокера", seed == null || seed.tls);
            login = edit(fields, "Пользователь MQTT", familiar ? previous.login : "", InputType.TYPE_CLASS_TEXT);
            password = edit(fields, "Пароль MQTT", familiar ? previous.secret : "",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            password.setSaveEnabled(false);
            if (familiar) {
                certificate = previous.ca;
                certEndpoint = previous.address();
            }
            caStatus = label(fields, "", 14, SOFT);
            refreshCa();
            action(fields, "Импортировать сертификат CA", false, () -> safe(() -> {
                if (!tls.isChecked()) throw new IllegalArgumentException("Для сертификата включите TLS");
                certificateRequestEndpoint = endpoint().address();
                openDocument("*/*", REQUEST_CA);
            }));
            action(fields, "Использовать системные CA", false, () -> {
                certificate = "";
                certEndpoint = "";
                refreshCa();
            });
            restricted = check(fields, "Приватные топики разрешены только учётным записям TLS для выбранных ТВ",
                    familiar && previous.restricted);
            if (pair != null) label(fields, "Телевизор из QR · " + pair.device, 14, ACCENT);
        }

        void show() {
            dialog = editDialog(pair == null ? "Брокер MQTT" : "Подтвердить параметры из QR", fields);
            if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.setOnDismissListener(ignored -> {
                if (brokerForm == this) brokerForm = null;
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> safe(this::save));
        }

        private BrokerProfile endpoint() {
            return new BrokerProfile(value(host), Integer.parseInt(value(port)), tls.isChecked(), "", "", "", false);
        }

        void refreshCa() {
            caStatus.setText(certificate.isEmpty() ? "Сертификаты Android" : "Импортированный CA · " + certEndpoint);
        }

        void importCa(Uri uri) {
            final String address = certificateRequestEndpoint;
            new Thread(() -> {
                try (InputStream stream = getContentResolver().openInputStream(uri)) {
                    X509Certificate cert = BrokerProfile.certificate(readBounded(stream, 32_768));
                    String encoded = Base64.getEncoder().encodeToString(cert.getEncoded());
                    runOnUiThread(() -> {
                        if (brokerForm == this && !isDestroyed() && address.equals(certificateRequestEndpoint)) {
                            certEndpoint = address;
                            certificate = encoded;
                            refreshCa();
                        }
                    });
                } catch (Exception invalid) {
                    runOnUiThread(() -> error("Откройте один действующий сертификат CA в формате PEM или DER"));
                }
            }, "camoverlay-read-ca").start();
        }

        private void save() throws Exception {
            BrokerProfile address = endpoint();
            if (!certificate.isEmpty() && !address.address().equals(certEndpoint)) {
                throw new IllegalArgumentException("Импортируйте CA для текущего адреса или выберите системные CA");
            }
            BrokerProfile configured = new BrokerProfile(address.host, address.port, address.tls, value(login),
                    password.getText().toString(), certificate, restricted.isChecked());
            hub.setProfile(configured);
            selected.retainAll(devicesById().keySet());
            if (pair != null) {
                LocalStore.Device existing = devicesById().get(pair.device);
                if (existing == null) hub.saveDevice(pair.device, "");
                selected.add(pair.device);
            }
            dialog.dismiss();
            render();
        }
    }

    private void confirmPair(String content) {
        safe(() -> showBroker(BrokerProfile.parsePair(content)));
    }

    private void controls() {
        LinearLayout targetSection = section(container, "Куда отправить");
        Map<String, LocalStore.Device> catalog = devicesById();
        selected.retainAll(catalog.keySet());
        if (catalog.isEmpty()) label(targetSection, "Сохраните телевизор в каталоге.", 15, SOFT);
        for (LocalStore.Device device : catalog.values()) {
            CheckBox item = check(targetSection, displayName(device), selected.contains(device.id));
            item.setOnCheckedChangeListener((view, checked) -> {
                if (checked) selected.add(device.id); else selected.remove(device.id);
                fixedRecord = "";
                presetRecord = "";
                render();
            });
        }
        if (catalog.size() > 1) action(targetSection, "Выбрать все", false, () -> {
            selected.addAll(catalog.keySet());
            render();
        });
        tvStates = section(container, "Статус команд");
        if (selected.isEmpty()) return;
        action(targetSection, "Запросить состояние", false, () -> send("state.get", new JSONObject(), Collections.emptyMap()));
        action(targetSection, "Перечитать форму и ревизии", false, this::render);
        RemoteHub.Snapshot snapshot = hub.snapshot();
        Map<String, Long> revisions = new LinkedHashMap<>();
        Map<String, JSONObject> settings = new LinkedHashMap<>();
        for (String id : selected) {
            RemoteHub.ViewTv tv = snapshot.televisions.get(id);
            if (tv != null && tv.state != null) {
                revisions.put(id, tv.revision);
                settings.put(id, tv.state.optJSONObject("settings"));
            }
        }
        LinearLayout test = section(container, "Проверка");
        action(test, "Показать тестовое сообщение", true, () -> {
            send("notice.upsert", Wire.object("id", "remote-test-" + hub.client,
                    "title", "Проверка CamOverlay", "text", "Пульт отправил карточку по MQTT",
                    "source", "CamOverlay Remote", "duration_ms", 6_000), Collections.emptyMap());
        });
        action(test, "Убрать тестовое сообщение", false, () ->
                send("notice.remove", Wire.object("id", "remote-test-" + hub.client), Collections.emptyMap()));

        LinearLayout cards = disclosure(container, "Временная карточка");
        EditText cardId = edit(cards, "ID карточки", "remote-card-" + hub.client, InputType.TYPE_CLASS_TEXT);
        Editors.Form card = Editors.card(this, cards, Collections.emptyList(), false);
        action(cards, "Показать карточку", false, () -> safe(() -> {
            JSONObject data = card.data(false);
            data.put("id", Wire.requireId(value(cardId)));
            send("notice.upsert", data, Collections.emptyMap());
        }));
        action(cards, "Убрать карточку", false, () -> safe(() ->
                send("notice.remove", Wire.object("id", Wire.requireId(value(cardId))), Collections.emptyMap())));

        LinearLayout appearance = disclosure(container, "Оформление");
        if (revisions.isEmpty()) {
            label(appearance, "После ответа ТВ перечитайте форму, чтобы загрузить настройки и ревизии.", 15, SOFT);
        } else {
            label(appearance, "Изменения применяются к сохранённым ревизиям каждого выбранного ТВ.", 14, SOFT);
            Editors.Form editor = Editors.settings(this, appearance, new ArrayList<>(settings.values()));
            action(appearance, "Применить изменения", true, () -> safe(() -> {
                JSONObject patch = editor.data(true);
                if (patch.length() == 0) throw new IllegalArgumentException("Измените хотя бы одно поле");
                send("settings.patch", patch, revisions);
            }));
            action(appearance, "Предпросмотр на ТВ", false, () -> safe(() -> {
                JSONObject patch = editor.data(true);
                JSONObject sample = Wire.object("id", "remote-preview-" + hub.client,
                        "title", "Предпросмотр", "text", "Настройки CamOverlay Remote", "source", "CamOverlay");
                send("preview.show", Wire.object("settings", patch, "notice", sample, "duration_ms", 15_000),
                        Collections.emptyMap());
            }));
            action(appearance, "Закрыть предпросмотр", false, () ->
                    send("preview.clear", new JSONObject(), Collections.emptyMap()));
            fixed(revisions, snapshot);
            presets(revisions, settings, editor, snapshot);
        }
    }

    private void fixed(Map<String, Long> revisions, RemoteHub.Snapshot snapshot) {
        LinearLayout body = disclosure(container, "Закреплённые индикаторы", !fixedRecord.isEmpty());
        recordList(body, "fixed", snapshot, fixedRecord, id -> {
            fixedRecord = id;
            render();
        });
        EditText idField = edit(body, "ID индикатора", fixedRecord, InputType.TYPE_CLASS_TEXT);
        Editors.Form form = Editors.card(this, body, records("fixed", fixedRecord, snapshot), true);
        CheckBox indefinite = check(body, "Убрать срок действия", false);
        action(body, "Создать или обновить", false, () -> safe(() -> {
            JSONObject fields = form.data(true);
            fields.put("id", Wire.requireId(value(idField)));
            if (indefinite.isChecked()) {
                fields.remove("duration_ms");
                fields.put("expires_at_ms", JSONObject.NULL);
            } else if (fields.has("duration_ms") && fields.has("expires_at_ms")) {
                throw new IllegalArgumentException("Укажите длительность или абсолютный срок");
            }
            send("fixed.upsert", fields, revisions);
        }));
        action(body, "Удалить индикатор", false, () -> safe(() ->
                send("fixed.remove", Wire.object("id", Wire.requireId(value(idField))), revisions)));
    }

    private void presets(Map<String, Long> revisions, Map<String, JSONObject> settings, Editors.Form editor,
                         RemoteHub.Snapshot snapshot) {
        LinearLayout body = disclosure(container, "Пресеты", !presetRecord.isEmpty());
        recordList(body, "presets", snapshot, presetRecord, id -> {
            presetRecord = id;
            render();
        });
        EditText id = edit(body, "ID пресета", presetRecord, InputType.TYPE_CLASS_TEXT);
        List<JSONObject> selectedPresets = records("presets", presetRecord, snapshot);
        String savedName = selectedPresets.size() == 1 ? selectedPresets.get(0).optString("name") : "";
        EditText name = edit(body, "Имя пресета", savedName, InputType.TYPE_CLASS_TEXT);
        CheckBox includeDraft = check(body, "Включить изменения из редактора", false);
        CheckBox includeFixed = check(body, "Включить постоянные индикаторы", false);
        action(body, "Сохранить пресет", false, () -> safe(() -> {
            String preset = Wire.requireId(value(id));
            if (value(name).length() > 64) throw new IllegalArgumentException("Имя может содержать до 64 символов");
            JSONObject data = Wire.object("id", preset, "name", value(name).isEmpty() ? null : value(name));
            if (!includeDraft.isChecked() && !includeFixed.isChecked()) {
                send("preset.save", data, revisions);
                return;
            }
            JSONObject patch = includeDraft.isChecked() ? editor.data(true) : new JSONObject();
            for (String target : selected) {
                JSONObject original = settings.get(target);
                JSONObject copy = new JSONObject(data.toString());
                if (includeDraft.isChecked() && original != null) copy.put("settings", Editors.merge(original, patch));
                if (includeFixed.isChecked()) copy.put("fixed", fixedTemplates(snapshot.televisions.get(target)));
                hub.command(Collections.singleton(target), "preset.save", copy, revisions);
            }
        }));
        action(body, "Применить пресет", false, () -> safe(() ->
                send("preset.apply", Wire.object("id", Wire.requireId(value(id))), revisions)));
        action(body, "Удалить пресет", false, () -> safe(() ->
                send("preset.remove", Wire.object("id", Wire.requireId(value(id))), revisions)));
    }

    private interface Select { void id(String id); }

    private void recordList(LinearLayout body, String kind, RemoteHub.Snapshot snapshot, String current, Select select) {
        Set<String> ids = new LinkedHashSet<>();
        for (String device : selected) {
            RemoteHub.ViewTv tv = snapshot.televisions.get(device);
            JSONObject items = tv == null || tv.state == null ? null : tv.state.optJSONObject(kind);
            if (items == null) continue;
            items.keys().forEachRemaining(ids::add);
        }
        if (ids.isEmpty()) label(body, "Список пуст", 14, SOFT);
        for (String id : ids) action(body, id, id.equals(current), () -> select.id(id));
    }

    private List<JSONObject> records(String kind, String id, RemoteHub.Snapshot snapshot) {
        List<JSONObject> records = new ArrayList<>();
        for (String device : selected) records.add(record(kind, id, snapshot.televisions.get(device)));
        return records;
    }

    private JSONObject record(String kind, String id, RemoteHub.ViewTv tv) {
        JSONObject items = tv == null || tv.state == null ? null : tv.state.optJSONObject(kind);
        JSONObject item = items == null ? null : items.optJSONObject(id);
        return item == null ? new JSONObject() : item;
    }

    private static JSONObject fixedTemplates(RemoteHub.ViewTv tv) throws Exception {
        JSONObject stable = new JSONObject();
        JSONObject entries = tv == null || tv.state == null ? null : tv.state.optJSONObject("fixed");
        if (entries == null) return stable;
        java.util.Iterator<String> ids = entries.keys();
        while (ids.hasNext()) {
            String id = ids.next();
            JSONObject entry = entries.optJSONObject(id);
            if (entry != null && !entry.has("expires_at_ms")) stable.put(id, entry);
        }
        return stable;
    }

    private void send(String action, JSONObject data, Map<String, Long> revision) {
        hub.command(new LinkedHashSet<>(selected), action, data, revision);
    }

    private void privacy() {
        LocalStore.Policy policy = hub.policy();
        LinearLayout access = section(container, "Уведомления с телефона");
        permissionState = label(access, "", 15, ACCENT);
        label(access, "При пересылке выбранный телевизор получает уведомления поверх текущего приложения. При блокировке телефона пересылка приостанавливается.", 14, SOFT);
        action(access, "Разрешение Android", false, () -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        action(access, "Выключить пересылку", true, () -> {
            hub.setPolicy(policy.off());
            render();
        });

        LinearLayout destinations = section(container, "Назначение");
        BrokerProfile profile = hub.profile();
        if (profile == null || !profile.restricted) {
            label(destinations, "В настройках брокера нужен TLS и отдельная учётная запись MQTT с ACL.", 14, SOFT);
        }
        Map<String, CheckBox> targetChecks = new LinkedHashMap<>();
        for (LocalStore.Device device : hub.devices()) {
            targetChecks.put(device.id, check(destinations, displayName(device), policy.targets.contains(device.id)));
        }

        LinearLayout sources = section(container, "Приложения");
        Map<String, CheckBox> appChecks = new LinkedHashMap<>();
        LinearLayout list = disclosure(sources, "Приложения телефона");
        findApps(policy).forEach((id, name) ->
                appChecks.put(id, check(list, name, policy.apps.contains(id))));
        EditText extra = edit(sources, "Дополнительные ID приложений, через пробел", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText excluded = edit(sources, "Исключить ID приложений, через пробел",
                String.join(" ", policy.excluded), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

        LinearLayout filters = section(container, "Содержимое");
        CheckBox text = check(filters, "Передавать заголовок и текст", policy.text);
        CheckBox images = check(filters, "Передавать изображение из уведомления", policy.images);
        images.setEnabled(policy.text);
        text.setOnCheckedChangeListener((view, checked) -> {
            images.setEnabled(checked);
            if (!checked) images.setChecked(false);
        });
        CheckBox calls = check(filters, "Входящие звонки", policy.caller);
        CheckBox missed = check(filters, "Пропущенные звонки", policy.missed);
        label(filters, "По умолчанию ТВ видит только название приложения. Доступность текста и звонков зависит от Android и приложения-источника.", 14, SOFT);
        CheckBox enabled = check(filters, "Пересылать по выбранным правилам", policy.enabled);
        action(filters, "Сохранить правила", true, () -> safe(() -> {
            Set<String> allowed = checked(appChecks);
            allowed.addAll(packages(value(extra)));
            allowed.remove(getPackageName());
            Set<String> denied = packages(value(excluded));
            Set<String> targets = checked(targetChecks);
            Set<String> effective = new LinkedHashSet<>(allowed);
            effective.removeAll(denied);
            if (enabled.isChecked()) {
                if (profile == null || !profile.restricted || !profile.tls) {
                    throw new IllegalArgumentException("Сначала настройте TLS и отдельную учётную запись с ACL");
                }
                if (!MirrorListener.accessGranted(this)) throw new IllegalArgumentException("Откройте доступ в настройках Android");
                if (targets.isEmpty() || effective.isEmpty()) throw new IllegalArgumentException("Выберите хотя бы одно приложение и телевизор");
            }
            hub.setPolicy(new LocalStore.Policy(enabled.isChecked(), profile == null ? "" : profile.scope(),
                    targets, allowed, denied, calls.isChecked(), missed.isChecked(), text.isChecked(), images.isChecked()));
            render();
        }));
        action(filters, "Очистить выбор", false, () -> {
            hub.setPolicy(LocalStore.Policy.disabled());
            render();
        });
        tvStates = section(container, "Доступность телевизоров");
    }

    private Map<String, String> findApps(LocalStore.Policy policy) {
        Map<String, String> sorted = new TreeMap<>();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        PackageManager manager = getPackageManager();
        for (ResolveInfo app : manager.queryIntentActivities(launcher, 0)) {
            String id = app.activityInfo.packageName;
            if (!id.equals(getPackageName())) sorted.put(id, app.loadLabel(manager) + " · " + id);
        }
        for (String id : policy.apps) sorted.putIfAbsent(id, id);
        return sorted;
    }

    private static Set<String> checked(Map<String, CheckBox> boxes) {
        Set<String> checked = new LinkedHashSet<>();
        boxes.forEach((value, box) -> {
            if (box.isChecked()) checked.add(value);
        });
        return checked;
    }

    private static Set<String> packages(String names) {
        Set<String> result = new LinkedHashSet<>();
        for (String name : names.split("\\s+")) {
            if (!name.isEmpty()) {
                if (!name.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+") || name.length() > 180 || result.size() >= 256) {
                    throw new IllegalArgumentException("Введите корректные ID приложений через пробел");
                }
                result.add(name);
            }
        }
        return result;
    }

    private void refreshStatus() {
        if (isDestroyed() || brokerState == null) return;
        RemoteHub.Snapshot snapshot = hub.snapshot();
        brokerState.setText(snapshot.broker);
        if (permissionState != null) {
            if (!MirrorListener.accessGranted(this)) permissionState.setText("Разрешение Android не выдано");
            else if (!hub.isListening()) permissionState.setText("Ожидается подключение Android");
            else permissionState.setText(hub.policy().enabled ? "Пересылка включена" : "Пересылка выключена");
        }
        if (tvStates == null) return;
        while (tvStates.getChildCount() > 1) tvStates.removeViewAt(tvStates.getChildCount() - 1);
        for (LocalStore.Device device : hub.devices()) {
            if (page == 1 && !selected.contains(device.id)) continue;
            RemoteHub.ViewTv tv = snapshot.televisions.get(device.id);
            String status = "Нет связи";
            if (tv != null) {
                if (tv.denied) status = "Доступ отклонён брокером";
                else if (tv.live) status = "В сети";
                else if (tv.online) status = "Проверяется по ответу ТВ";
                else if (tv.state != null) status = "Состояние из кэша";
                if (tv.revision >= 0) status += " · ревизия " + tv.revision;
                if (!tv.firmware.isEmpty()) status += " · " + tv.firmware;
                if (page == 2) {
                    if (tv.privateReady) status += " · пересылка доступна";
                    else if (tv.privateSupported) status += " · требуется проверка приватного топика";
                    else status += " · пересылка недоступна";
                }
                if (!tv.result.isEmpty() && page == 1) status += "\n" + tv.result;
            }
            TextView label = label(tvStates, displayName(device), 15, INK);
            label.setPadding(0, dp(7), 0, 0);
            label(tvStates, status, 13, tv != null && tv.live ? ACCENT : SOFT);
        }
    }

    private String displayName(LocalStore.Device device) {
        RemoteHub.ViewTv tv = hub.snapshot().televisions.get(device.id);
        JSONObject state = tv == null || tv.state == null ? null : tv.state.optJSONObject("settings");
        String remote = state == null ? "" : state.optString("device_name");
        return device.name.equals(device.id) && !remote.isEmpty() ? remote : device.name;
    }

    private Map<String, LocalStore.Device> devicesById() {
        Map<String, LocalStore.Device> result = new LinkedHashMap<>();
        for (LocalStore.Device device : hub.devices()) result.put(device.id, device);
        return result;
    }

    private void openDocument(String mime, int request) {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType(mime).addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(picker, request);
    }

    @Override protected void onActivityResult(int request, int result, Intent intent) {
        super.onActivityResult(request, result, intent);
        if (result != RESULT_OK || intent == null) return;
        if (request == REQUEST_QR_CAMERA) {
            confirmPair(intent.getStringExtra(QrActivity.RESULT));
        } else if (request == REQUEST_CA && brokerForm != null && intent.getData() != null) {
            brokerForm.importCa(intent.getData());
        } else if (request == REQUEST_QR_IMAGE && intent.getData() != null) {
            Uri uri = intent.getData();
            new Thread(() -> {
                try (InputStream sizes = getContentResolver().openInputStream(uri);
                     InputStream image = getContentResolver().openInputStream(uri)) {
                    String content = QrActivity.decodeImage(sizes, image);
                    runOnUiThread(() -> { if (!isDestroyed()) confirmPair(content); });
                } catch (Exception unreadable) {
                    runOnUiThread(() -> error("QR-код не распознан"));
                }
            }, "camoverlay-read-qr").start();
        }
    }

    private static byte[] readBounded(InputStream stream, int max) throws Exception {
        if (stream == null) throw new IllegalArgumentException("Файл недоступен");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int length;
        while ((length = stream.read(chunk)) != -1) {
            if (bytes.size() + length > max) throw new IllegalArgumentException("Файл слишком большой");
            bytes.write(chunk, 0, length);
        }
        return bytes.toByteArray();
    }

    private AlertDialog editDialog(String title, LinearLayout fields) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(fields);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(scroll)
                .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null).create();
        dialog.show();
        return dialog;
    }

    private LinearLayout dialogFields() {
        LinearLayout fields = column();
        fields.setPadding(dp(20), dp(4), dp(20), dp(10));
        return fields;
    }

    LinearLayout disclosure(LinearLayout container, String title) {
        return disclosure(container, title, false);
    }

    private LinearLayout disclosure(LinearLayout container, String title, boolean initiallyOpen) {
        LinearLayout wrap = section(container, null);
        LinearLayout content = column();
        content.setVisibility(initiallyOpen ? View.VISIBLE : View.GONE);
        Button expand = action(wrap, title + (initiallyOpen ? "   −" : "   +"), false, () -> { });
        expand.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        expand.setOnClickListener(view -> {
            boolean open = content.getVisibility() == View.VISIBLE;
            content.setVisibility(open ? View.GONE : View.VISIBLE);
            expand.setText(open ? title + "   +" : title + "   −");
        });
        wrap.addView(content);
        return content;
    }

    private LinearLayout section(LinearLayout parent, String title) {
        LinearLayout box = column();
        box.setBackground(outline(PANEL, dp(12)));
        box.setPadding(dp(13), dp(8), dp(13), dp(11));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(9), 0, 0);
        parent.addView(box, params);
        if (title != null) {
            TextView line = label(box, title, 18, INK);
            line.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        }
        return box;
    }

    private LinearLayout column() {
        LinearLayout vertical = new LinearLayout(this);
        vertical.setOrientation(LinearLayout.VERTICAL);
        return vertical;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout horizontal = new LinearLayout(this);
        horizontal.setOrientation(LinearLayout.HORIZONTAL);
        parent.addView(horizontal, new LinearLayout.LayoutParams(-1, -2));
        return horizontal;
    }

    private TextView label(LinearLayout parent, String text, int font, int color) {
        TextView view = new TextView(this);
        view.setTextColor(color);
        view.setTextSize(font);
        view.setText(text);
        if (parent != null) parent.addView(view);
        return view;
    }

    private TextView selectableText(String text) {
        TextView view = label(null, text, 14, SOFT);
        view.setTextIsSelectable(true);
        return view;
    }

    private Button action(LinearLayout parent, String title, boolean primary, Runnable callback) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextColor(primary ? BACKGROUND : INK);
        button.setTextSize(13);
        button.setBackgroundTintList(ColorStateList.valueOf(primary ? ACCENT : Color.rgb(43, 62, 83)));
        button.setOnClickListener(view -> callback.run());
        if (parent != null) parent.addView(button);
        return button;
    }

    private CheckBox check(LinearLayout parent, String label, boolean checked) {
        CheckBox box = new CheckBox(this);
        box.setTextColor(INK);
        box.setButtonTintList(ColorStateList.valueOf(ACCENT));
        box.setText(label);
        box.setChecked(checked);
        parent.addView(box);
        return box;
    }

    EditText edit(LinearLayout parent, String caption, String value, int type) {
        TextView name = label(parent, caption, 13, SOFT);
        name.setPadding(0, dp(6), 0, 0);
        EditText field = new EditText(this);
        field.setTextColor(INK);
        field.setHintTextColor(SOFT);
        field.setTextSize(15);
        field.setInputType(type);
        field.setText(value);
        name.setLabelFor(field.getId() == View.NO_ID ? nextId(field) : field.getId());
        parent.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return field;
    }

    Spinner spinner(LinearLayout parent, String title, String[] choices, int current) {
        TextView name = label(parent, title, 13, SOFT);
        Spinner input = new Spinner(this);
        ArrayAdapter<String> values = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, choices);
        values.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        input.setAdapter(values);
        input.setSelection(current);
        input.setMinimumHeight(dp(40));
        name.setLabelFor(nextId(input));
        parent.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return input;
    }

    private static int nextId(View view) {
        int id = View.generateViewId();
        view.setId(id);
        return id;
    }

    private int dp(float pixels) {
        return Math.round(pixels * getResources().getDisplayMetrics().density);
    }

    private static GradientDrawable outline(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    private static String value(EditText input) {
        return input.getText().toString().trim();
    }

    private interface Task { void run() throws Exception; }

    private void safe(Task task) {
        try {
            task.run();
        } catch (IllegalArgumentException | IllegalStateException issue) {
            error(issue instanceof NumberFormatException ? "Проверьте значение порта" : issue.getMessage());
        } catch (Exception issue) {
            error("Не удалось выполнить действие");
        }
    }

    private void error(String message) {
        if (!isDestroyed()) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
