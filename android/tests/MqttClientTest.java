package com.local.camoverlay;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class MqttClientTest {
  private static final String TOPIC = "camoverlay/synthetic/cmd";
  private static final String ORIGIN = "camoverlay/synthetic/hls_origin";
  private static final String FIRST_HLS = "http://127.0.0.1:19846";
  private static final String SECOND_HLS = "http://127.0.0.1:8080";
  private static final String STATUS = "camoverlay/synthetic/notice_status";

  public static void main(String[] args) throws Exception {
    try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      server.setSoTimeout(7000);
      AtomicReference<Throwable> brokerFailure = new AtomicReference<>();
      Thread broker = new Thread(() -> {
        try {
          rejectBeforeBody(server, packet(0x30, MqttClient.MAX_PACKET_BYTES, new byte[0]));
          rejectBeforeBody(server, new byte[]{0x30, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80});
          rejectBeforeBody(server, new byte[]{0x30, 2});
          rejectBeforeBody(server, new byte[]{0x30, 4, 0, 20});
          rejectBeforeBody(server, new byte[]{0x32, 3});
          try (Socket connection = acceptSubscribed(server, FIRST_HLS, false)) {
            OutputStream out = connection.getOutputStream();
            out.write(publishPacket(0x31, TOPIC, "retained"));
            out.write(publishPacket(0x30, TOPIC, "live"));
            out.write(publishPacket(0x30, ORIGIN, SECOND_HLS));
            out.write(publishPacket(0x30, "camoverlay/other/hls_origin", FIRST_HLS));
            out.write(publishPacket(0x30, TOPIC, "changed"));
            out.write(publishPacket(0x30, ORIGIN, "http://other.example:19846"));
            out.write(publishPacket(0x30, TOPIC, "invalidated"));
            out.write(publishPacket(0x30, ORIGIN, SECOND_HLS));
            out.write(publishPacket(0x30, ORIGIN, SECOND_HLS + new String(new char[HlsOrigin.MAX_BYTES])));
            out.write(publishPacket(0x30, TOPIC, "oversize"));
            out.write(publishPacket(0x30, ORIGIN, SECOND_HLS));
            out.write(publishPacket(0x30, ORIGIN, ""));
            out.write(publishPacket(0x30, TOPIC, "cleared"));
            out.write(publishPacket(0x30, ORIGIN, SECOND_HLS));
            out.flush();
            DataInputStream in = new DataInputStream(connection.getInputStream());
            check(in.readUnsignedByte() == 0x30, "status is QoS 0 and not retained");
            byte[] body = readBody(in);
            check(Arrays.equals(body, publishBody(STATUS, "closed")), "status payload topic and contents");
          }
          try (Socket connection = acceptSubscribed(server, null, true)) {
            connection.getOutputStream().write(publishPacket(0x30, TOPIC, "reconnected"));
            connection.getOutputStream().flush();
          }
        } catch (Exception | AssertionError failure) {
          brokerFailure.set(failure);
        }
      }, "fake-mqtt-broker");
      broker.setDaemon(true);
      broker.start();
      List<String> messages = new ArrayList<>();
      HlsOrigin trust = new HlsOrigin("127.0.0.1");
      CountDownLatch delivered = new CountDownLatch(6);
      CountDownLatch reconnected = new CountDownLatch(1);
      MqttClient client = new MqttClient("127.0.0.1", server.getLocalPort(), "synthetic", "", "",
          TOPIC, ORIGIN, "camoverlay/synthetic/availability", "offline", new MqttClient.Listener() {
            public void onConnected() { }
            public void onMessage(String topic, String payload, boolean retained) {
              if (ORIGIN.equals(topic)) {
                messages.add("origin " + payload + " " + retained);
                trust.update(payload);
              } else {
                messages.add(topic + " " + payload + " " + retained + " " + trust.current());
                if ("reconnected".equals(payload)) reconnected.countDown();
                else delivered.countDown();
              }
            }
            public void onDisconnected(String reason) { trust.reset(); }
          });
      try {
        client.start();
        check(delivered.await(15, TimeUnit.SECONDS), "client reconnects after malformed/oversize packets");
        client.publish(STATUS, "closed", false);
        check(reconnected.await(5, TimeUnit.SECONDS), "command subscription survives denied origin ACL");
        check(messages.equals(Arrays.asList(
            "origin " + FIRST_HLS + " true",
            TOPIC + " retained true " + FIRST_HLS,
            TOPIC + " live false " + FIRST_HLS,
            "origin " + SECOND_HLS + " false",
            TOPIC + " changed false " + SECOND_HLS,
            "origin http://other.example:19846 false",
            TOPIC + " invalidated false null",
            "origin " + SECOND_HLS + " false",
            "origin  false",
            TOPIC + " oversize false null",
            "origin " + SECOND_HLS + " false",
            "origin  false",
            TOPIC + " cleared false null",
            "origin " + SECOND_HLS + " false",
            TOPIC + " reconnected false null")),
            "retained origin precedes commands, updates use exact topics and reconnect forgets old origin");
        broker.join(3000);
        check(!broker.isAlive(), "fake broker received non-retained status");
        if (brokerFailure.get() != null) throw new AssertionError(brokerFailure.get());
      } finally {
        client.stop();
      }
    }
    System.out.println("MQTT framing, reconnect and retained HLS configuration checks passed");
  }

  private static void rejectBeforeBody(ServerSocket server, byte[] malformed) throws IOException {
    try (Socket connection = acceptSubscribed(server, null, false)) {
      OutputStream out = connection.getOutputStream();
      out.write(malformed);
      out.flush();
      check(connection.getInputStream().read() == -1, "malformed frame rejected without waiting for body");
    }
  }

  private static Socket acceptSubscribed(ServerSocket server, String retainedOrigin, boolean denyOrigin)
      throws IOException {
    Socket connection = server.accept();
    try {
      connection.setSoTimeout(3000);
      DataInputStream in = new DataInputStream(connection.getInputStream());
      OutputStream out = connection.getOutputStream();
      check(in.readUnsignedByte() == 0x10, "expected CONNECT");
      byte[] connect = readBody(in);
      check(connect[7] == 0x26, "clean session, retained QoS 0 Last Will");
      out.write(new byte[]{0x20, 2, 0, 0});
      out.flush();
      acknowledgeSubscription(in, out, ORIGIN, 1, denyOrigin);
      if (retainedOrigin != null) {
        out.write(publishPacket(0x31, ORIGIN, retainedOrigin));
        out.flush();
      }
      acknowledgeSubscription(in, out, TOPIC, 2, false);
      check(in.readUnsignedByte() == 0x31, "retained online availability");
      readBody(in);
      return connection;
    } catch (IOException | AssertionError failure) {
      connection.close();
      throw failure;
    }
  }

  private static void acknowledgeSubscription(DataInputStream in, OutputStream out, String topic,
      int packetId, boolean deny) throws IOException {
    check(in.readUnsignedByte() == 0x82, "expected SUBSCRIBE");
    byte[] subscribe = readBody(in);
    byte[] expected = publishBody(topic, "\u0000");
    check(subscribe[0] == 0 && subscribe[1] == packetId
        && Arrays.equals(Arrays.copyOfRange(subscribe, 2, subscribe.length), expected),
        "subscriber requests one exact topic at QoS 0");
    out.write(new byte[]{(byte) 0x90, 3, 0, (byte) packetId, (byte) (deny ? 0x80 : 0)});
    out.flush();
  }

  private static byte[] readBody(DataInputStream in) throws IOException {
    int length = 0;
    for (int i = 0; i < 4; i++) {
      int digit = in.readUnsignedByte();
      length |= (digit & 0x7f) << (7 * i);
      if ((digit & 0x80) == 0) {
        byte[] body = new byte[length];
        in.readFully(body);
        return body;
      }
    }
    throw new EOFException();
  }

  private static byte[] publishBody(String topic, String payload) throws IOException {
    ByteArrayOutputStream contents = new ByteArrayOutputStream();
    byte[] name = topic.getBytes(StandardCharsets.UTF_8);
    contents.write(name.length >>> 8);
    contents.write(name.length & 0xff);
    contents.write(name);
    contents.write(payload.getBytes(StandardCharsets.UTF_8));
    return contents.toByteArray();
  }

  private static byte[] publishPacket(int header, String topic, String payload) throws IOException {
    byte[] body = publishBody(topic, payload);
    return packet(header, body.length, body);
  }

  private static byte[] packet(int header, int length, byte[] body) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    bytes.write(header);
    do {
      int digit = length & 0x7f;
      length >>>= 7;
      bytes.write(length == 0 ? digit : digit | 0x80);
    } while (length > 0);
    bytes.write(body);
    return bytes.toByteArray();
  }

  private static void check(boolean condition, String reason) {
    if (!condition) throw new AssertionError(reason);
  }
}
