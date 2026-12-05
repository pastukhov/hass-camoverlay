package com.local.camoverlay.remote;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.regex.Pattern;

final class Wire {
    static final int MAX_PACKET = 700 * 1024;
    static final int MAX_REPLY = 384 * 1024;
    static final long COMMAND_TTL = 20_000;
    static final long REPLY_TIMEOUT = 12_000;
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    static String base(String device) {
        return "camoverlay/" + requireId(device) + "/";
    }

    static String command(String device) {
        return base(device) + "v2/command";
    }

    static String privateTopic(String device) {
        return base(device) + "v2/private";
    }

    static String destination(String device, String action, JSONObject data) {
        if (!data.has("private")) return command(device);
        if (!Boolean.TRUE.equals(data.opt("private")) ||
                !(action.equals("notice.upsert") || action.equals("notice.remove"))) {
            throw new IllegalArgumentException("Invalid private command");
        }
        return privateTopic(device);
    }

    static boolean revisionRequired(String action) {
        return action.equals("settings.patch") || action.startsWith("fixed.") || action.startsWith("preset.");
    }

    static String requireId(String value) {
        if (value == null || !ID.matcher(value).matches()) {
            throw new IllegalArgumentException("ID допускает до 64 латинских букв, цифр, '-' и '_'");
        }
        return value;
    }

    static String requestId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static byte[] command(String client, String request, String action, long deadline,
                          Long revision, JSONObject data) throws JSONException {
        JSONObject envelope = object("v", 2, "request_id", requireId(request),
                "client_id", requireId(client), "action", action,
                "expires_at_ms", deadline, "data", data);
        if (revisionRequired(action)) {
            if (revision == null || revision < 0) throw new IllegalArgumentException("TV revision required");
            envelope.put("expected_revision", revision);
        }
        byte[] bytes = envelope.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PACKET) throw new IllegalArgumentException("MQTT message too large");
        return bytes;
    }

    static JSONObject object(Object... fields) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Неверное значение", e);
        }
        return result;
    }

    static String privateId(String client, String app, String notificationKey) {
        return "phone-" + hash(client + "\n" + app + "\n" + notificationKey).substring(0, 40);
    }

    static String hash(String payload) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder output = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                output.append(Character.forDigit((value & 0xF0) >>> 4, 16));
                output.append(Character.forDigit(value & 0x0F, 16));
            }
            return output.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Wire() { }
}
