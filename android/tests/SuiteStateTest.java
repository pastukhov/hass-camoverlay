package com.local.camoverlay;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class SuiteStateTest {
  private static final long NOW = 1796460000000L;
  private static final SuiteState.Display VALIDATE = new SuiteState.Display() {
    public String validateSettings(JSONObject settings) { return OverlayStyle.validateSettings(settings); }
    public String validateFixed(JSONObject item) { return OverlayStyle.validateFixed(item); }
  };

  public static void main(String[] args) throws Exception {
    transactionAndConflicts(args[0]);
    fixedAndPresets();
    transientPrivacyAndRecovery();
    serviceLeasePreventsStaleWrites();
    discoveryRemovalSurvivesRestart();
    requestSemantics();
    System.out.println("MQTT v2 state, request replay, expiry, conflicts and transient privacy checks passed");
  }

  private static void transactionAndConflicts(String fixturePath) throws Exception {
    JSONObject fixture = new JSONObject(new String(Files.readAllBytes(Paths.get(fixturePath)), StandardCharsets.UTF_8));
    Memory persistence = new Memory();
    SuiteState suite = new SuiteState(persistence, VALIDATE);
    SuiteProtocol.Command command = SuiteProtocol.Command.parse(fixture.getJSONObject("command").toString());
    SuiteProtocol.Reply reply = suite.receive(command, false, false, fixture.getLong("clock_ms"),
        SuiteStateTest::unexpectedDispatch);
    compare(reply.json(command.requestId), fixture.getJSONObject("reply"));
    compare(suite.state(), fixture.getJSONObject("state"));
    SuiteState restarted = new SuiteState(persistence, VALIDATE);
    check(restarted.receive(command, false, false, NOW + 100, SuiteStateTest::unexpectedDispatch).revision == 1,
        "repeat is recognized before old expected revision, including after process restart");
    SuiteProtocol.Reply conflict = send(restarted, "other-1", "other", "settings.patch", 0, "{\"enabled\":false}", NOW);
    check(conflict.revision == 1 && "conflict".equals(conflict.status), "stale writer cannot change settings");
    persistence.fail = true;
    check("storage_failed".equals(send(restarted, "settings-2", "fixture-controller", "settings.patch", 1,
        "{\"enabled\":false}", NOW).reason), "failed persistence cannot acknowledge");
    check(restarted.revision() == 1 && new SuiteState(persistence, VALIDATE).revision() == 1,
        "failure preserves both memory and disk revision");
    persistence.fail = false;
    check("applied".equals(send(restarted, "settings-2", "fixture-controller", "settings.patch", 1,
        "{\"enabled\":false}", NOW).status), "same request after storage recovery can complete");
    check("applied".equals(send(restarted, "settings-3", "fixture-controller", "settings.patch", 2,
        "{\"clock\":{\"format\":null}}", NOW).status), "merge patch removes individual setting");
    JSONObject clock = restarted.state().getJSONObject("settings").getJSONObject("clock");
    check(clock.getBoolean("enabled") && !clock.has("format"), "merge patch preserves adjacent fields");
  }

  private static void fixedAndPresets() throws Exception {
    Memory persistence = new Memory();
    SuiteState suite = new SuiteState(persistence, VALIDATE);
    String data = "{\"id\":\"sensor\",\"text\":\"Open\",\"duration_ms\":2000}";
    check(send(suite, "fix-1", "phone", "fixed.upsert", 0, data, NOW).revision == 1, "relative fixed expiry");
    JSONObject entry = suite.state().getJSONObject("fixed").getJSONObject("sensor");
    check(entry.getLong("expires_at_ms") == NOW + 2000 && !entry.has("duration_ms"), "persist absolute deadline");
    check(suite.sweep(NOW + 2000) && suite.revision() == 2, "fixed expiry increments revision");
    SuiteState restarted = new SuiteState(persistence, VALIDATE);
    check(send(restarted, "fix-1", "phone", "fixed.upsert", 0, data, NOW + 2100).revision == 1
        && restarted.state().getJSONObject("fixed").length() == 0, "repeat cannot resurrect expired indicator");
    String preset = "{\"id\":\"evening\",\"name\":\"Evening\",\"settings\":{\"enabled\":false},"
        + "\"fixed\":{\"guard\":{\"text\":\"Enabled\",\"corner\":\"tr\"}}}";
    check(send(restarted, "preset-1", "phone", "preset.save", 2, preset, NOW + 2200).revision == 3, "save preset");
    check(send(restarted, "preset-2", "phone", "preset.apply", 3, "{\"id\":\"evening\"}", NOW + 2300).revision == 4,
        "apply preset");
    check(!restarted.state().getJSONObject("settings").getBoolean("enabled")
        && restarted.state().getJSONObject("fixed").getJSONObject("guard").getString("id").equals("guard"),
        "settings and fixed are committed as one revision");
    check("invalid_fixed".equals(send(restarted, "fix-2", "phone", "fixed.upsert", 4,
        "{\"id\":\"guard\",\"image_url\":\"https://example.test/x?token=secret\"}", NOW).reason),
        "transient URL cannot be stored on an indicator");
  }

  private static void transientPrivacyAndRecovery() throws Exception {
    Memory persistence = new Memory();
    SuiteState suite = new SuiteState(persistence, VALIDATE);
    SuiteProtocol.Command privateCard = command("private-1", "phone", "notice.upsert", -1,
        "{\"id\":\"mirror-1\",\"text\":\"transient confidential content\",\"private\":true}", NOW);
    check("private_topic_required".equals(suite.receive(privateCard, false, false, NOW,
        SuiteStateTest::unexpectedDispatch).reason), "public command route rejects private cards");
    check("invalid_private".equals(suite.receive(command("public", "phone", "settings.patch", 0,
        "{\"enabled\":true,\"private\":true}", NOW), false, true, NOW,
        SuiteStateTest::unexpectedDispatch).reason), "private route rejects settings");
    SuiteProtocol.Command second = command("private-2", "phone", "notice.upsert", -1,
        privateCard.data.toString(), NOW);
    check("retained_command".equals(suite.receive(second, true, true, NOW,
        SuiteStateTest::unexpectedDispatch).reason), "retained transient not shown");
    check("applied".equals(suite.receive(second, false, true, NOW, (action, data, deadline) -> {
      try {
        SuiteState restartedAfterInterruptedRender = new SuiteState(persistence, VALIDATE);
        check("interrupted".equals(restartedAfterInterruptedRender.receive(second, false, true, NOW,
            SuiteStateTest::unexpectedDispatch).reason), "durable marker exists before display");
        check(data.getString("id").equals("mirror-1") && deadline == NOW + 20_000,
            "renderer sees data and command deadline");
      } catch (Exception failure) {
        throw new AssertionError(failure);
      }
      return null;
    }).status), "private TLS transient applies");
    SuiteState restarted = new SuiteState(persistence, VALIDATE);
    check("applied".equals(restarted.receive(second, false, true, NOW + 100, SuiteStateTest::unexpectedDispatch).status),
        "successful transient repeat returns saved result without re-render");
    check("private_topic_required".equals(restarted.receive(second, false, false, NOW, SuiteStateTest::unexpectedDispatch).reason),
        "public route cannot retrieve a cached private command response");
    check(!persistence.document.contains("transient confidential content") && restarted.revision() == 0,
        "private content and transient state excluded from persistence");
  }

  private static void serviceLeasePreventsStaleWrites() throws Exception {
    Memory persistence = new Memory();
    SuiteStorageLease old = new SuiteStorageLease(persistence);
    SuiteState retired = new SuiteState(old, VALIDATE);
    SuiteProtocol.Command command = command("old", "phone", "notice.upsert", -1,
        "{\"id\":\"transient\",\"text\":\"Pending\"}", NOW);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    AtomicReference<SuiteProtocol.Reply> result = new AtomicReference<>();
    Thread worker = new Thread(() -> result.set(retired.receive(command, false, false, NOW, (action, data, expiry) -> {
      started.countDown();
      try {
        check(finish.await(4, TimeUnit.SECONDS), "old renderer released");
      } catch (InterruptedException stopped) {
        throw new AssertionError(stopped);
      }
      return null;
    })));
    worker.setDaemon(true);
    worker.start();
    check(started.await(4, TimeUnit.SECONDS), "old worker has persisted a transient marker");
    old.revoke();
    SuiteStorageLease current = new SuiteStorageLease(persistence);
    SuiteState successor = new SuiteState(current, VALIDATE);
    check(send(successor, "new", "phone", "settings.patch", 0, "{\"enabled\":false}", NOW).revision == 1,
        "new service can save its first revision");
    finish.countDown();
    worker.join(4000);
    check(!worker.isAlive() && "storage_failed".equals(result.get().reason), "retired worker cannot save stale data");
    SuiteState loaded = new SuiteState(current, VALIDATE);
    check(loaded.revision() == 1 && !loaded.state().getJSONObject("settings").getBoolean("enabled"),
        "replacement revision survives retired worker finishing");
    current.revoke();
  }

  private static void discoveryRemovalSurvivesRestart() throws Exception {
    Memory persistence = new Memory();
    SuiteState suite = new SuiteState(persistence, VALIDATE);
    check(!suite.haDiscoveryKnown(), "new installs have not published discovery");
    check("applied".equals(send(suite, "ha-1", "phone", "settings.patch", 0,
        "{\"ha_discovery\":true}", NOW).status) && suite.haDiscoveryKnown(), "enable discovery and persist its use");
    check("applied".equals(send(suite, "ha-2", "phone", "settings.patch", 1,
        "{\"ha_discovery\":false}", NOW).status), "disable discovery");
    SuiteState restarted = new SuiteState(persistence, VALIDATE);
    check(restarted.haDiscoveryKnown() && !restarted.state().getJSONObject("settings").getBoolean("ha_discovery"),
        "reconnect knows to clear former discovery even if it went offline before publishing removal");
  }

  private static void requestSemantics() throws Exception {
    Memory persistence = new Memory();
    SuiteState suite = new SuiteState(persistence, VALIDATE);
    check(SuiteProtocol.Command.parse("{\"v\":2,\"request_id\":\"a\",\"client_id\":\"+/..\",\"action\":\"state.get\"}") == null,
        "unsafe topic suffix is not routed");
    check("revision_required".equals(send(suite, "r1", "phone", "settings.patch", -1, "{}", NOW).reason),
        "durable actions require expected revision");
    check("unsupported".equals(send(suite, "r2", "phone", "broker.stage", 0, "{}", NOW).status),
        "broker changes are unsupported on generic command topic");
    SuiteProtocol.Command expired = command("r3", "phone", "state.get", -1, "{}", NOW - 20_000);
    check("expired".equals(suite.receive(expired, false, false, NOW, SuiteStateTest::unexpectedDispatch).reason),
        "deadline is exclusive");
    for (int i = 0; i < 510; i++) {
      check("unsupported".equals(send(suite, "limit-" + i, "phone", "unknown", -1, "{}", NOW).status),
          "request keys admitted within capacity");
    }
    check("request_limit".equals(send(suite, "r4", "phone", "settings.patch", 0, "{}", NOW).reason),
        "live keys are not evicted to admit more writes");
    check("applied".equals(send(suite, "r5", "phone", "settings.patch", 0, "{}", NOW + 50_001).status),
        "expired result keys are reclaimed");
  }

  private static SuiteProtocol.Reply send(SuiteState suite, String id, String client, String action,
                                           long revision, String data, long now) throws Exception {
    return suite.receive(command(id, client, action, revision, data, now), false, false, now,
        SuiteStateTest::unexpectedDispatch);
  }

  private static SuiteProtocol.Command command(String id, String client, String action, long revision,
                                                String data, long now) throws Exception {
    JSONObject request = new JSONObject().put("v", 2).put("request_id", id).put("client_id", client)
        .put("action", action).put("expires_at_ms", now + 20_000).put("data", new JSONObject(data));
    if (revision >= 0) request.put("expected_revision", revision);
    return SuiteProtocol.Command.parse(request.toString());
  }

  private static void compare(JSONObject actual, JSONObject expected) throws Exception {
    check(actual.length() == expected.length(), "fixture field count");
    Iterator<String> keys = expected.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      Object value = expected.get(key);
      if (value instanceof JSONObject) compare(actual.getJSONObject(key), (JSONObject) value);
      else check(actual.get(key).toString().equals(value.toString()), "fixture field " + key);
    }
  }

  private static String unexpectedDispatch(String action, JSONObject data, long expiresAt) {
    throw new AssertionError("Unexpected renderer call: " + action);
  }

  private static void check(boolean condition, String reason) {
    if (!condition) throw new AssertionError(reason);
  }

  private static final class Memory implements SuiteState.Persistence {
    private String document;
    private boolean fail;
    public String load() { return document; }
    public boolean save(String value) {
      if (fail) return false;
      document = value;
      return true;
    }
  }
}
