package com.local.camoverlay;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.Charset;
import java.util.Iterator;

/** One owner for TV state, with state and request results committed in a single document. */
final class SuiteState {
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final int MAX_FIXED = 32;
    private static final int MAX_PRESETS = 24;
    private static final int MAX_RESULTS = 512;
    private static final int MAX_STATE_BYTES = 192 * 1024;
    private static final long RESULT_GRACE_MS = 30_000L;
    private static final long MAX_FIXED_DURATION_MS = 30 * 24 * 60 * 60 * 1000L;

    interface Persistence {
        String load();
        boolean save(String document);
    }

    interface Display {
        String validateSettings(JSONObject settings);
        String validateFixed(JSONObject item);
    }

    interface Dispatch {
        String send(String action, JSONObject data, long expiresAt);
    }

    private final Persistence persistence;
    private final Display display;
    private JSONObject state, results;
    private boolean readable = true;
    private boolean haDiscoveryKnown;

    SuiteState(Persistence persistence, Display display) {
        this.persistence = persistence;
        this.display = display;
        try {
            String saved = persistence.load();
            JSONObject document = saved == null ? new JSONObject() : new JSONObject(saved);
            if (saved != null && (document.optJSONObject("state") == null || document.optJSONObject("results") == null
                    || document.getJSONObject("state").getInt("v") != SuiteProtocol.VERSION)) {
                throw new JSONException("invalid saved document");
            }
            state = saved == null ? new JSONObject().put("v", SuiteProtocol.VERSION).put("revision", 0)
                    .put("settings", new JSONObject()).put("fixed", new JSONObject()).put("presets", new JSONObject())
                    : document.getJSONObject("state");
            results = SuiteProtocol.object(document, "results");
            haDiscoveryKnown = document.optBoolean("ha_discovery_known") || discoveryEnabled(state);
        } catch (JSONException | IllegalStateException | StackOverflowError invalid) {
            readable = false;
            state = new JSONObject();
            results = new JSONObject();
        }
    }

    JSONObject state() { return state; }
    boolean readable() { return readable; }
    boolean haDiscoveryKnown() { return haDiscoveryKnown; }
    long revision() { return state.optLong("revision", 0); }

    SuiteProtocol.Reply receive(SuiteProtocol.Command command, boolean retained, boolean tls, long now,
                                Dispatch dispatch) {
        if (retained) return reject(command, "retained_command");
        if (!readable) return reject(command, "state_unavailable");
        try {
            JSONObject existing = results.optJSONObject(command.key());
            if (existing != null && existing.optLong("until") > now) {
                return SuiteProtocol.Reply.restore(existing.getJSONObject("reply"));
            }
            if (command.error != null) return reject(command, command.error);
            if (command.expiresAt <= now) return reject(command, "expired");
            if (command.expiresAt - now > SuiteProtocol.MAX_TTL_MS) return reject(command, "ttl_too_long");
            if ("state.get".equals(command.action)) return reply(command, "applied", null);
            JSONObject ledger = cleanedResults(now);
            if (ledger.length() >= MAX_RESULTS) return reject(command, "request_limit");
            if (command.data.has("private")) {
                if (!(command.data.opt("private") instanceof Boolean)) {
                    return remember(command, reject(command, "invalid_private"), state, ledger);
                }
                if (!("notice.upsert".equals(command.action) || "notice.remove".equals(command.action))) {
                    return remember(command, reject(command, "invalid_private"), state, ledger);
                }
                if (command.data.optBoolean("private") && !tls) {
                    return remember(command, reject(command, "tls_required"), state, ledger);
                }
            }
            switch (command.action) {
                case "notice.upsert":
                case "notice.remove":
                case "preview.show":
                case "preview.clear":
                    return transientAction(command, ledger, dispatch);
                case "settings.patch":
                case "fixed.upsert":
                case "fixed.remove":
                case "preset.save":
                case "preset.apply":
                case "preset.remove":
                    return durableAction(command, now, ledger);
                default:
                    return remember(command, reply(command, "unsupported", "unknown_action"), state, ledger);
            }
        } catch (JSONException | StackOverflowError invalid) {
            return reject(command, "invalid_data");
        }
    }

    /** Removes expired entries in one change so stale revisions cannot resurrect them. */
    boolean sweep(long now) {
        if (!readable) return false;
        try {
            JSONObject fixed = state.getJSONObject("fixed");
            JSONObject active = new JSONObject();
            Iterator<String> keys = fixed.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                JSONObject item = fixed.getJSONObject(id);
                if (item.optLong("expires_at_ms", Long.MAX_VALUE) > now) active.put(id, item);
            }
            if (active.length() == fixed.length()) return false;
            JSONObject candidate = SuiteProtocol.copy(state).put("fixed", active).put("revision", revision() + 1);
            return commit(candidate, cleanedResults(now));
        } catch (JSONException invalid) {
            return false;
        }
    }

    long nextExpiry() {
        JSONObject fixed = SuiteProtocol.object(state, "fixed");
        long next = Long.MAX_VALUE;
        Iterator<String> keys = fixed.keys();
        while (keys.hasNext()) {
            JSONObject item = fixed.optJSONObject(keys.next());
            if (item != null) next = Math.min(next, item.optLong("expires_at_ms", Long.MAX_VALUE));
        }
        return next;
    }

    private SuiteProtocol.Reply transientAction(SuiteProtocol.Command command, JSONObject ledger,
                                                 Dispatch dispatch) throws JSONException {
        if (("notice.upsert".equals(command.action) || "notice.remove".equals(command.action))
                && SuiteProtocol.identifier(command.data, "id") == null) return reject(command, "invalid_id");
        // A crash after the renderer receives the payload must not replay transient content.
        putResult(ledger, command, reject(command, "interrupted"));
        if (!commit(state, ledger)) return reject(command, "storage_failed");
        String error = dispatch.send(command.action, command.data, command.expiresAt);
        SuiteProtocol.Reply result = error == null ? reply(command, "applied", null) : reject(command, error);
        return remember(command, result, state, SuiteProtocol.copy(ledger));
    }

    private SuiteProtocol.Reply durableAction(SuiteProtocol.Command command, long now, JSONObject ledger)
            throws JSONException {
        if (command.expectedRevision < 0) {
            return remember(command, reject(command, "revision_required"), state, ledger);
        }
        if (command.expectedRevision != revision()) {
            return remember(command, reply(command, "conflict", "revision_mismatch"), state, ledger);
        }
        JSONObject candidate = SuiteProtocol.copy(state);
        JSONObject data = command.data;
        JSONObject fixed = candidate.getJSONObject("fixed");
        JSONObject presets = candidate.getJSONObject("presets");
        String id = SuiteProtocol.identifier(data, "id");
        String error = null;
        if ("settings.patch".equals(command.action)) {
            if (data.toString().length() > 12_288) error = "settings_limit";
            else {
                JSONObject settings = candidate.getJSONObject("settings");
                SuiteProtocol.merge(settings, data);
                error = display.validateSettings(settings);
            }
        } else if (id == null) {
            error = "invalid_id";
        } else {
            switch (command.action) {
                case "fixed.upsert":
                    error = upsertFixed(fixed, id, data, now, false);
                    break;
                case "fixed.remove":
                    fixed.remove(id);
                    break;
                case "preset.save":
                    error = savePreset(candidate, presets, id, data);
                    break;
                case "preset.apply":
                    JSONObject preset = presets.optJSONObject(id);
                    if (preset == null) error = "unknown_preset";
                    else {
                        candidate.put("settings", SuiteProtocol.copy(preset.getJSONObject("settings")));
                        if (preset.has("fixed")) candidate.put("fixed", SuiteProtocol.copy(preset.getJSONObject("fixed")));
                    }
                    break;
                case "preset.remove":
                    presets.remove(id);
                    break;
            }
        }
        if (error == null && candidate.toString().getBytes(UTF_8).length > MAX_STATE_BYTES) error = "state_limit";
        if (error != null) return remember(command, reject(command, error), state, ledger);
        long next = revision() + 1;
        candidate.put("revision", next);
        return remember(command, new SuiteProtocol.Reply(command.action, "applied", next, null), candidate, ledger);
    }

    private String upsertFixed(JSONObject fixed, String id, JSONObject data, long now, boolean template)
            throws JSONException {
        if (!fixed.has(id) && fixed.length() >= MAX_FIXED) return "fixed_limit";
        if (data.toString().length() > 4096) return "fixed_limit";
        if (template && (data.has("duration_ms") || data.has("expires_at_ms"))) return "preset_fixed_expiry";
        JSONObject item = SuiteProtocol.object(fixed, id);
        SuiteProtocol.merge(item, data);
        item.put("id", id);
        if (data.has("duration_ms") && !data.isNull("duration_ms")) {
            long duration = SuiteProtocol.integer(data, "duration_ms");
            if (duration <= 0 || duration > MAX_FIXED_DURATION_MS || data.has("expires_at_ms")) return "fixed_expiry";
            item.put("expires_at_ms", now + duration);
        } else if (item.has("expires_at_ms") && SuiteProtocol.integer(item, "expires_at_ms") <= now) {
            return "fixed_expiry";
        }
        item.remove("duration_ms");
        String error = display.validateFixed(item);
        if (error == null) fixed.put(id, item);
        return error;
    }

    private String savePreset(JSONObject state, JSONObject presets, String id, JSONObject data) throws JSONException {
        if (!presets.has(id) && presets.length() >= MAX_PRESETS) return "preset_limit";
        Object name = data.has("name") ? data.get("name") : id;
        if (!(name instanceof String) || ((String) name).trim().isEmpty() || ((String) name).length() > 64) {
            return "invalid_name";
        }
        JSONObject settings = data.has("settings") ? data.optJSONObject("settings") : state.getJSONObject("settings");
        if (settings == null || settings.toString().length() > 12_288) return "invalid_settings";
        String error = display.validateSettings(settings);
        if (error != null) return error;
        JSONObject preset = new JSONObject().put("id", id).put("name", name).put("settings", SuiteProtocol.copy(settings));
        if (data.has("fixed")) {
            JSONObject entries = data.optJSONObject("fixed");
            if (entries == null || entries.length() > MAX_FIXED) return "fixed_limit";
            JSONObject templates = new JSONObject();
            Iterator<String> keys = entries.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject item = entries.optJSONObject(key);
                if (!SuiteProtocol.identifier(key) || item == null) return "invalid_fixed";
                error = upsertFixed(templates, key, item, 0, true);
                if (error != null) return error;
            }
            preset.put("fixed", templates);
        }
        presets.put(id, preset);
        return null;
    }

    private SuiteProtocol.Reply remember(SuiteProtocol.Command command, SuiteProtocol.Reply reply,
                                          JSONObject candidate, JSONObject ledger) throws JSONException {
        putResult(ledger, command, reply);
        return commit(candidate, ledger) ? reply : reject(command, "storage_failed");
    }

    private void putResult(JSONObject ledger, SuiteProtocol.Command command, SuiteProtocol.Reply reply)
            throws JSONException {
        ledger.put(command.key(), new JSONObject().put("until", command.expiresAt + RESULT_GRACE_MS)
                .put("reply", reply.json(null)));
    }

    private JSONObject cleanedResults(long now) throws JSONException {
        JSONObject active = new JSONObject();
        Iterator<String> keys = results.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject record = results.getJSONObject(key);
            if (record.optLong("until") > now) active.put(key, record);
        }
        return active;
    }

    private boolean commit(JSONObject candidate, JSONObject ledger) throws JSONException {
        boolean discoveryKnown = haDiscoveryKnown || discoveryEnabled(candidate);
        JSONObject document = new JSONObject().put("state", candidate).put("results", ledger)
                .put("ha_discovery_known", discoveryKnown);
        if (!persistence.save(document.toString())) return false;
        state = candidate;
        results = ledger;
        haDiscoveryKnown = discoveryKnown;
        return true;
    }

    private static boolean discoveryEnabled(JSONObject candidate) {
        return SuiteProtocol.object(candidate, "settings").optBoolean(HaDiscovery.SETTING);
    }

    private SuiteProtocol.Reply reject(SuiteProtocol.Command command, String reason) {
        return reply(command, "rejected", reason);
    }

    private SuiteProtocol.Reply reply(SuiteProtocol.Command command, String status, String reason) {
        return new SuiteProtocol.Reply(command.action, status, revision(), reason);
    }
}
