package com.local.camoverlay;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.Iterator;
import java.util.regex.Pattern;

/** Values shared by the wire envelope and the durable state store. */
final class SuiteProtocol {
    static final int VERSION = 2;
    static final long MAX_TTL_MS = 5 * 60 * 1000L;
    static final String[] ACTIONS = {"settings.patch", "notice.upsert", "notice.remove", "fixed.upsert",
            "fixed.remove", "preset.save", "preset.apply", "preset.remove", "preview.show", "preview.clear",
            "state.get"};
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern ACTION = Pattern.compile("[a-z][a-z0-9_.-]{0,47}");

    static final class Command {
        final String requestId, clientId, action;
        final JSONObject data;
        final long expiresAt, expectedRevision;
        final String error;

        private Command(JSONObject message, String requestId, String clientId, String action) throws JSONException {
            this.requestId = requestId;
            this.clientId = clientId;
            this.action = action;
            expiresAt = integer(message, "expires_at_ms");
            expectedRevision = integer(message, "expected_revision");
            data = message.optJSONObject("data");
            String invalid = null;
            if (integer(message, "v") != VERSION) invalid = "version";
            else if (data == null) invalid = "invalid_data";
            else if (!bounded(data, 0)) invalid = "invalid_data_depth";
            else if (message.has("expected_revision") && expectedRevision < 0) invalid = "invalid_revision";
            error = invalid;
        }

        static Command parse(String raw) {
            try {
                JSONTokener tokens = new JSONTokener(raw);
                Object value = tokens.nextValue();
                if (!(value instanceof JSONObject) || tokens.nextClean() != 0) return null;
                JSONObject message = (JSONObject) value;
                String request = identifier(message, "request_id");
                String client = identifier(message, "client_id");
                Object action = message.opt("action");
                if (request == null || client == null || !(action instanceof String)
                        || !ACTION.matcher((String) action).matches()) return null;
                return new Command(message, request, client, (String) action);
            } catch (JSONException | StackOverflowError invalid) {
                return null;
            }
        }

        String key() { return clientId + "/" + requestId; }
    }

    static final class Reply {
        final String action, status, reason;
        final long revision;

        Reply(String action, String status, long revision, String reason) {
            this.action = action;
            this.status = status;
            this.revision = revision;
            this.reason = reason;
        }

        JSONObject json(String requestId) throws JSONException {
            JSONObject value = new JSONObject().put("action", action).put("status", status).put("revision", revision);
            if (reason != null) value.put("reason", reason);
            if (requestId != null) value.put("v", VERSION).put("request_id", requestId);
            return value;
        }

        static Reply restore(JSONObject value) throws JSONException {
            return new Reply(value.getString("action"), value.getString("status"), value.getLong("revision"),
                    value.optString("reason", null));
        }
    }

    static String identifier(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String && identifier((String) value) ? (String) value : null;
    }

    static boolean identifier(String value) { return value != null && ID.matcher(value).matches(); }

    static long integer(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : -1;
    }

    static JSONObject object(JSONObject parent, String key) {
        JSONObject child = parent.optJSONObject(key);
        return child == null ? new JSONObject() : child;
    }

    static JSONObject copy(JSONObject object) throws JSONException { return new JSONObject(object.toString()); }

    /** Applies JSON Merge Patch to an object owned by the caller. */
    static void merge(JSONObject target, JSONObject patch) throws JSONException {
        Iterator<String> keys = patch.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = patch.get(key);
            if (value == JSONObject.NULL) target.remove(key);
            else if (value instanceof JSONObject) {
                JSONObject child = object(target, key);
                merge(child, (JSONObject) value);
                target.put(key, child);
            } else target.put(key, value);
        }
    }

    private static boolean bounded(Object value, int depth) throws JSONException {
        if (depth > 12) return false;
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            if (object.length() > 64) return false;
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (key.length() > 64 || !bounded(object.get(key), depth + 1)) return false;
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            if (array.length() > 64) return false;
            for (int index = 0; index < array.length(); index++) {
                if (!bounded(array.get(index), depth + 1)) return false;
            }
        }
        return true;
    }

    private SuiteProtocol() { }
}
