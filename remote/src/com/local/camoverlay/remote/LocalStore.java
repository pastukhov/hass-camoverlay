package com.local.camoverlay.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class LocalStore {
    private static final String KEY = "camoverlay.remote.broker.v1";
    static final int MAX_TVS = 16;
    private final SharedPreferences preferences;

    LocalStore(Context context) {
        preferences = context.getSharedPreferences("remote", Context.MODE_PRIVATE);
    }

    String client() {
        String id = preferences.getString("client", "");
        if (!id.isEmpty()) return id;
        id = "pr-" + Wire.requestId().substring(0, 20);
        preferences.edit().putString("client", id).apply();
        return id;
    }

    BrokerProfile profile() {
        try {
            JSONObject data = new JSONObject(preferences.getString("broker", "{}"));
            BrokerProfile profile = new BrokerProfile(data.getString("host"), data.getInt("port"), data.getBoolean("tls"),
                    data.optString("login"), "", data.optString("ca"), false);
            return new BrokerProfile(profile.host, profile.port, profile.tls, profile.login,
                    decrypt(data.optString("secret"), profile.scope()), profile.ca, data.optBoolean("restricted"));
        } catch (Exception unreadable) {
            return null;
        }
    }

    void saveBroker(BrokerProfile profile) throws Exception {
        JSONObject data = Wire.object("host", profile.host, "port", profile.port, "tls", profile.tls,
                "login", profile.login, "secret", encrypt(profile.secret, profile.scope()), "ca", profile.ca,
                "restricted", profile.restricted);
        if (!preferences.edit().putString("broker", data.toString()).commit()) {
            throw new IllegalStateException("Не удалось сохранить брокер");
        }
    }

    List<Device> devices(BrokerProfile profile) {
        if (profile == null) return Collections.emptyList();
        List<Device> devices = new ArrayList<>();
        JSONArray data = array(preferences.getString("devices-" + Wire.hash(profile.address()), "[]"));
        for (int i = 0; i < Math.min(data.length(), MAX_TVS); i++) {
            JSONObject item = data.optJSONObject(i);
            if (item != null && Wire.ID.matcher(item.optString("id")).matches()) {
                devices.add(new Device(item.optString("id"), item.optString("name")));
            }
        }
        return devices;
    }

    void saveDevices(BrokerProfile profile, List<Device> devices) {
        JSONArray data = new JSONArray();
        for (Device device : devices) data.put(Wire.object("id", device.id, "name", device.name));
        preferences.edit().putString("devices-" + Wire.hash(profile.address()), data.toString()).apply();
    }

    Policy policy() {
        try {
            JSONObject data = new JSONObject(preferences.getString("mirror", "{}"));
            return new Policy(data.optBoolean("enabled"), data.optString("binding"), strings(data.optJSONArray("targets")),
                    strings(data.optJSONArray("apps")), strings(data.optJSONArray("excluded")), data.optBoolean("caller"),
                    data.optBoolean("missed"), data.optBoolean("text"), data.optBoolean("images"));
        } catch (JSONException malformed) {
            return Policy.disabled();
        }
    }

    void savePolicy(Policy policy) {
        preferences.edit().putString("mirror", Wire.object("enabled", policy.enabled, "binding", policy.binding,
                "targets", new JSONArray(policy.targets), "apps", new JSONArray(policy.apps),
                "excluded", new JSONArray(policy.excluded), "caller", policy.caller, "missed", policy.missed,
                "text", policy.text, "images", policy.images).toString()).commit();
    }

    private static SecretKey secretKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }

    private static String encrypt(String value, String scope) throws Exception {
        if (value.isEmpty()) return "";
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, secretKey());
        cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(cipher.getIV()) + "." +
                Base64.getEncoder().encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String decrypt(String value, String scope) throws Exception {
        if (value.isEmpty()) return "";
        String[] parts = value.split("\\.", 2);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])));
        cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
        return new String(cipher.doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8);
    }

    private static JSONArray array(String json) {
        try {
            return new JSONArray(json);
        } catch (JSONException malformed) {
            return new JSONArray();
        }
    }

    private static Set<String> strings(JSONArray data) {
        Set<String> values = new LinkedHashSet<>();
        if (data != null) {
            for (int i = 0; i < Math.min(data.length(), 256); i++) {
                String value = data.optString(i);
                if (!value.isEmpty()) values.add(value);
            }
        }
        return values;
    }

    static final class Policy {
        final boolean enabled;
        final String binding;
        final Set<String> targets;
        final Set<String> apps;
        final Set<String> excluded;
        final boolean caller;
        final boolean missed;
        final boolean text;
        final boolean images;

        Policy(boolean enabled, String binding, Set<String> targets, Set<String> apps, Set<String> excluded,
               boolean caller, boolean missed, boolean text, boolean images) {
            this.enabled = enabled;
            this.binding = binding;
            this.targets = copies(targets);
            this.apps = copies(apps);
            this.excluded = copies(excluded);
            this.caller = caller;
            this.missed = missed;
            this.text = text;
            this.images = images;
        }

        static Policy disabled() {
            return new Policy(false, "", Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                    false, false, false, false);
        }

        Policy off() {
            return new Policy(false, binding, targets, apps, excluded, caller, missed, text, images);
        }

        boolean allows(String packageName) {
            return enabled && apps.contains(packageName) && !excluded.contains(packageName);
        }

        private static Set<String> copies(Set<String> values) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(values));
        }
    }

    static final class Device {
        final String id;
        final String name;

        Device(String id, String name) {
            this.id = Wire.requireId(id);
            this.name = name.trim().isEmpty() ? id : name.trim();
        }
    }
}
