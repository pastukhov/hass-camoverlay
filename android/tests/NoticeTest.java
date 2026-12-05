package com.local.camoverlay;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

public final class NoticeTest {
  private static final long NOW = 1_800_000_000_000L;
  private static final long ELAPSED = 10_000L;
  private static final URI ORIGIN = NoticeCommand.origin("http://hls.example:19846");
  private static final String STREAM = ORIGIN + "/0123456789abcdef0123456789abcdef/live.m3u8";

  public static void main(String[] args) throws Exception {
    rejectExpiredRetainedAndWrongTypes();
    badJpegShowsText();
    rejectUntrustedVideoOrigin();
    hlsOriginIsSameHostAndSessionScoped();
    duplicateDoesNotExtendWindow();
    oldTimerDoesNotCloseNewCall();
    mergeOnlySameEventAndAllowLostRing();
    skipOffScreenWithoutReplayingOnWake();
    skipLateResultForSupersededCall();
    skipLateResultAfterSupersededCallDeadline();
    coalesceStopsWithoutReorderingNotices();
    System.out.println("11 notice contract checks passed");
  }

  private static void rejectExpiredRetainedAndWrongTypes() throws Exception {
    JSONObject ring = json("ring", "one", NOW - 10L, NOW + 30_000L, 8000L);
    reject(ring, true);
    reject(json("ring", "one", NOW - 1L, NOW, 8000L), false);
    reject(json("ring", "one", NOW, NOW + 120_001L, 8000L), false);
    reject(json("ring", "one", NOW, NOW + 100L, Long.MAX_VALUE), false);
    reject(ring.put("v", "1"), false);
    reject(ring.put("v", 1).put("message", false), false);
    reject(ring.put("message", "text").put("event_id", 42), false);
    reject(ring.put("event_id", "bad\u0000id"), false);
  }

  private static void badJpegShowsText() throws Exception {
    JSONObject result = json("result", "one", NOW, NOW + 6000L, 8000L);
    result.put("image_b64", new String(new char[NoticeCommand.MAX_BASE64_CHARS + 4]));
    NoticeCommand.Parsed parsed = parse(result);
    check(parsed.image == null && parsed.command.title.equals("A notice"), "oversized image keeps text");
    parsed = parse(result.put("image_b64", "$$!!"));
    check(NoticeImage.decode(parsed.image) == null, "invalid base64 leaves no bitmap");
    NoticeTimeline.Window window = show(new NoticeTimeline(), parsed, NOW, ELAPSED, true);
    check(window != null && window.primary.title.equals("A notice"), "text window survives bad image");
  }

  private static void rejectUntrustedVideoOrigin() throws Exception {
    JSONObject video = json("video", "one", NOW, NOW + 30_000L, 30_000L);
    check(STREAM.equals(parse(video).command.videoUrl), "valid HLS path");
    for (String invalid : Arrays.asList(STREAM + "?a=1", STREAM + "#x", STREAM.replace("19846", "80"),
        STREAM.replace("hls.example", "evil.example"), STREAM.replace("http://", "https://"),
        STREAM.replace("hls.example", "name@hls.example"), STREAM.replace("live", "./live"),
        STREAM.replace("live", "%6cive"), STREAM.replace("live.m3u8", "preview.html"))) {
      reject(video.put("video_url", invalid), false);
    }
    check(NoticeCommand.origin("http://hls.example/path") == null, "origin has no server path");
    check(NoticeCommand.origin("ftp://hls.example") == null, "origin uses HTTP(S)");
  }

  private static void hlsOriginIsSameHostAndSessionScoped() throws Exception {
    HlsOrigin trust = new HlsOrigin("HLS.EXAMPLE");
    JSONObject video = json("video", "one", NOW, NOW + 30_000L, 30_000L);
    check(trust.current() == null, "new session has no locally configured origin");
    try {
      NoticeCommand.parse(video, false, NOW, trust.current());
      throw new AssertionError("video accepted without a retained origin");
    } catch (JSONException expected) { }
    check(trust.update(ORIGIN.toString()), "same broker host matches case insensitively");
    URI first = trust.current();
    check(STREAM.equals(NoticeCommand.parse(video, false, NOW, first).command.videoUrl),
        "valid MQTT config enables trusted HLS video");
    for (String invalid : Arrays.asList("http://other.example", "http://hls.example.evil.test:19846",
        "http://hls.example:19846/cam", "http://hls.example:19846?x=1",
        "http://user@hls.example:19846", "http://hls.example:19846#x", " " + ORIGIN)) {
      check(trust.update(invalid) && trust.current() == null, "invalid origin revokes prior trust");
      check(trust.update(ORIGIN.toString()), "a later valid update provisions again");
    }
    first = trust.current();
    check(!trust.update("http://HLS.EXAMPLE:19846/") && trust.current() == first,
        "equivalent origin does not invalidate active video");
    check(trust.update("") && trust.current() == null, "empty MQTT payload clears trust");
    check(trust.update(ORIGIN.toString()) && trust.current() != first, "replay creates a new trust snapshot");
    check(trust.reset() && trust.current() == null, "disconnect clears prior broker session");
    check(new HlsOrigin("::1").update("http://[::1]:19846"), "IPv6 literal matches its URI form");
  }

  private static void duplicateDoesNotExtendWindow() throws Exception {
    NoticeTimeline timeline = new NoticeTimeline();
    NoticeCommand.Parsed ring = parse(json("ring", "one", NOW, NOW + 30_000L, 8000L));
    NoticeTimeline.Window window = show(timeline, ring, NOW, ELAPSED, true);
    check(window.deadline == ELAPSED + 8000L, "ring closes in eight seconds");
    check(show(timeline, ring, NOW + 7000L, ELAPSED + 7000L, true) == null, "duplicate rejected");
    check(timeline.isDue(window, ELAPSED + 8000L), "duplicate leaves deadline intact");
    timeline.close();
    check(show(timeline, ring, NOW + 9000L, ELAPSED + 9000L, true) == null, "dedup survives ring timer");
  }

  private static void oldTimerDoesNotCloseNewCall() throws Exception {
    NoticeTimeline timeline = new NoticeTimeline();
    NoticeTimeline.Window first = show(timeline, parse(json("ring", "one", NOW, NOW + 30_000L, 8000L)),
        NOW, ELAPSED, true);
    NoticeCommand.Parsed secondVideo = parse(json("video", "two", NOW + 1L, NOW + 30_001L, 30_000L));
    NoticeTimeline.Window second = show(timeline, secondVideo, NOW + 1L, ELAPSED + 1L, true);
    check(first != second && !timeline.isDue(first, ELAPSED + 8000L), "first timer cannot close second");
    check(timeline.isDue(second, ELAPSED + 30_001L), "second timer uses its own deadline");
    NoticeCommand.Parsed lateFirst = parse(json("video", "one", NOW, NOW + 30_000L, 30_000L));
    check(show(timeline, lateFirst, NOW + 2L, ELAPSED + 2L, true) == null, "old video ignored");
  }

  private static void mergeOnlySameEventAndAllowLostRing() throws Exception {
    NoticeTimeline timeline = new NoticeTimeline();
    NoticeCommand.Parsed result = parse(json("result", "one", NOW, NOW + 12_000L, 8000L));
    NoticeTimeline.Window window = show(timeline, result, NOW, ELAPSED, true);
    NoticeCommand.Parsed video = parse(json("video", "one", NOW, NOW + 30_000L, 30_000L));
    check(show(timeline, video, NOW + 1000L, ELAPSED + 1000L, true) == window,
        "video can open after result without ring");
    check(window.result == result.command && window.primary == video.command, "same-event result preserved");
    NoticeCommand.Parsed lateRing = parse(json("ring", "one", NOW, NOW + 30_000L, 8000L));
    check(show(timeline, lateRing, NOW + 2000L, ELAPSED + 2000L, true) == null, "late ring cannot replace video");
    NoticeCommand.Parsed unrelated = parse(json("result", "two", NOW + 3000L, NOW + 15_000L, 8000L));
    check(show(timeline, unrelated, NOW + 3000L, ELAPSED + 3000L, true) == null, "other result cannot replace call");
    check(window.deadline == ELAPSED + 30_000L, "same-event update uses absolute timeout");
  }

  private static void skipOffScreenWithoutReplayingOnWake() throws Exception {
    NoticeTimeline timeline = new NoticeTimeline();
    NoticeCommand.Parsed result = parse(json("result", "one", NOW, NOW + 12_000L, 8000L));
    check(show(timeline, result, NOW, ELAPSED, false) == null, "screen off means skip");
    check(show(timeline, result, NOW + 1L, ELAPSED + 1L, true) == null, "no replay after screen on");
    check(timeline.current() == null, "no attached timeline window");
  }

  private static void skipLateResultForSupersededCall() throws Exception {
    NoticeTimeline timeline = new NoticeTimeline();
    show(timeline, parse(json("ring", "one", NOW, NOW + 30_000L, 8000L)), NOW, ELAPSED, true);
    show(timeline, parse(json("ring", "two", NOW + 1L, NOW + 30_001L, 8000L)),
        NOW + 1L, ELAPSED + 1L, true);
    timeline.close();
    NoticeCommand.Parsed late = parse(json("result", "one", NOW, NOW + 20_000L, 8000L));
    check(show(timeline, late, NOW + 9000L, ELAPSED + 9000L, true) == null,
        "late result for known superseded call must not reopen a card");
    NoticeCommand.Parsed other = parse(json("result", "camera", NOW, NOW + 20_000L, 8000L));
    check(show(timeline, other, NOW + 9000L, ELAPSED + 9000L, true) != null,
        "unrelated camera result is still shown");
  }

  private static void skipLateResultAfterSupersededCallDeadline() throws Exception {
    NoticeTimeline timeline = new NoticeTimeline();
    show(timeline, parse(json("ring", "one", NOW, NOW + 30_000L, 8000L)), NOW, ELAPSED, true);
    show(timeline, parse(json("ring", "two", NOW + 1L, NOW + 30_001L, 8000L)),
        NOW + 1L, ELAPSED + 1L, true);
    timeline.close();
    NoticeCommand.Parsed late = parse(json("result", "one", NOW, NOW + 90_000L, 8000L));
    check(show(timeline, late, NOW + 40_000L, ELAPSED + 40_000L, true) == null,
        "recognition can finish after the superseded call dedup entry has expired");
    NoticeCommand.Parsed other = parse(json("result", "unrelated", NOW, NOW + 90_000L, 8000L));
    check(show(timeline, other, NOW + 40_000L, ELAPSED + 40_000L, true) != null,
        "old event timestamp is accepted for an independent result with a fresh expiry");
  }

  private static void coalesceStopsWithoutReorderingNotices() {
    ArrayDeque<Runnable> main = new ArrayDeque<>();
    CommandQueue queue = new CommandQueue(1, main::add);
    List<String> operations = new ArrayList<>();
    Runnable stop = () -> operations.add("stop");
    for (int i = 0; i < 10_000; i++) queue.stop(stop);
    check(queue.submit(() -> operations.add("notify")), "first notice is admitted");
    check(!queue.submit(() -> operations.add("overflow")), "queue is bounded");
    for (int i = 0; i < 10_000; i++) queue.stop(stop);
    check(main.size() == 3, "consecutive stop storms occupy one slot each");
    while (!main.isEmpty()) main.remove().run();
    check(operations.equals(Arrays.asList("stop", "notify", "stop")), "stop/notice order preserved");
    check(queue.submit(() -> operations.add("next")), "slot released after dispatch");
  }

  private static NoticeTimeline.Window show(NoticeTimeline timeline, NoticeCommand.Parsed parsed,
      long wall, long elapsed, boolean screen) {
    long absolute = elapsed + parsed.command.expiresAt - wall;
    return timeline.accept(parsed.command, wall, elapsed, absolute,
        Math.min(absolute, elapsed + parsed.command.duration), screen);
  }

  private static JSONObject json(String kind, String id, long at, long expiry, long duration)
      throws JSONException {
    JSONObject data = new JSONObject().put("action", "notify").put("v", 1).put("kind", kind)
        .put("source", "fixture").put("event_id", id).put("event_at_ms", at).put("expires_at_ms", expiry)
        .put("duration_ms", duration).put("title", "A notice");
    if ("video".equals(kind)) data.put("video_url", STREAM);
    return data;
  }

  private static NoticeCommand.Parsed parse(JSONObject json) throws JSONException {
    return NoticeCommand.parse(json, false, NOW, ORIGIN);
  }

  private static void reject(JSONObject json, boolean retained) throws Exception {
    try {
      NoticeCommand.parse(json, retained, NOW, ORIGIN);
      throw new AssertionError("invalid command accepted");
    } catch (JSONException expected) { }
  }

  private static void check(boolean condition, String reason) {
    if (!condition) throw new AssertionError(reason);
  }
}
