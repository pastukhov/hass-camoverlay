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
          try (Socket connection = acceptSubscribed(server)) {
            OutputStream out = connection.getOutputStream();
            out.write(publishPacket(0x31, TOPIC, "retained"));
            out.write(publishPacket(0x30, TOPIC, "live"));
            out.flush();
            DataInputStream in = new DataInputStream(connection.getInputStream());
            check(in.readUnsignedByte() == 0x30, "status is QoS 0 and not retained");
            byte[] body = readBody(in);
            check(Arrays.equals(body, publishBody(STATUS, "closed")), "status payload topic and contents");
          }
        } catch (Exception | AssertionError failure) {
          brokerFailure.set(failure);
        }
      }, "fake-mqtt-broker");
      broker.setDaemon(true);
      broker.start();
      List<String> messages = new ArrayList<>();
      CountDownLatch delivered = new CountDownLatch(2);
      MqttClient client = new MqttClient("127.0.0.1", server.getLocalPort(), "synthetic", "", "",
          TOPIC, "camoverlay/synthetic/availability", "offline", new MqttClient.Listener() {
            public void onConnected() { }
            public void onMessage(String topic, String payload, boolean retained) {
              messages.add(topic + " " + payload + " " + retained);
              delivered.countDown();
            }
            public void onDisconnected(String reason) { }
          });
      try {
        client.start();
        check(delivered.await(15, TimeUnit.SECONDS), "client reconnects after malformed/oversize packets");
        check(messages.equals(Arrays.asList(TOPIC + " retained true", TOPIC + " live false")),
            "only well-formed subscribed messages are delivered, with their retain flag");
        client.publish(STATUS, "closed", false);
        broker.join(3000);
        check(!broker.isAlive(), "fake broker received non-retained status");
        if (brokerFailure.get() != null) throw new AssertionError(brokerFailure.get());
      } finally {
        client.stop();
      }
    }
    System.out.println("MQTT malformed-packet, bounded allocation and reconnect checks passed");
  }

  private static void rejectBeforeBody(ServerSocket server, byte[] malformed) throws IOException {
    try (Socket connection = acceptSubscribed(server)) {
      OutputStream out = connection.getOutputStream();
      out.write(malformed);
      out.flush();
      check(connection.getInputStream().read() == -1, "malformed frame rejected without waiting for body");
    }
  }

  private static Socket acceptSubscribed(ServerSocket server) throws IOException {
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
      check(in.readUnsignedByte() == 0x82, "expected SUBSCRIBE");
      byte[] subscribe = readBody(in);
      check(subscribe[0] == 0 && subscribe[1] == 1 && subscribe[subscribe.length - 1] == 0,
          "subscriber requests QoS 0");
      out.write(new byte[]{(byte) 0x90, 3, 0, 1, 0});
      out.flush();
      check(in.readUnsignedByte() == 0x31, "retained online availability");
      readBody(in);
      return connection;
    } catch (IOException | AssertionError failure) {
      connection.close();
      throw failure;
    }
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
