package com.local.camoverlay;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;

/** MQTT 3.1.1 clean sessions with bounded QoS 1 publications and retained availability. */
public class MqttClient {
  static final int MAX_PACKET_BYTES = 768 * 1024;
  private static final Charset UTF_8 = Charset.forName("UTF-8");
  private static final long IO_TIMEOUT_MS = 15_000L;
  private static final int KEEP_ALIVE_SECONDS = 60;
  private static final int MAX_PENDING_PUBLISHES = 32;
  private static final int MAX_STARTUP_COMMANDS = 4;

  public interface Listener {
    void onConnected();
    void onMessage(String topic, String payload, boolean retained);
    void onDisconnected(String reason);
  }

  private final String host, clientId, user, pass, subTopic, configTopic, willTopic, willPayload;
  private final String v2Topic, privateTopic, caPem;
  private final boolean tls;
  private final int port;
  private final Listener listener;
  private final Object writes = new Object();
  private final Map<Integer, Long> pending = new HashMap<>();
  private int nextPublishId = 16;
  private volatile boolean running, connected, v2Subscribed, privateSubscribed;
  private volatile Socket socket;
  private Thread thread;

  public MqttClient(String host, int port, String clientId, String user, String pass,
                    String subTopic, String configTopic, String willTopic, String willPayload,
                    Listener listener) {
    this(host, port, clientId, user, pass, subTopic, configTopic, willTopic, willPayload,
        null, false, null, listener);
  }

  public MqttClient(String host, int port, String clientId, String user, String pass,
                    String subTopic, String configTopic, String willTopic, String willPayload,
                    String v2Topic, boolean tls, String caPem, Listener listener) {
    this(host, port, clientId, user, pass, subTopic, configTopic, willTopic, willPayload,
        v2Topic, null, tls, caPem, listener);
  }

  public MqttClient(String host, int port, String clientId, String user, String pass,
                    String subTopic, String configTopic, String willTopic, String willPayload,
                    String v2Topic, String privateTopic, boolean tls, String caPem, Listener listener) {
    this.host = host;
    this.port = port;
    this.clientId = clientId;
    this.user = user;
    this.pass = pass;
    this.subTopic = subTopic;
    this.configTopic = configTopic;
    this.willTopic = willTopic;
    this.willPayload = willPayload;
    this.v2Topic = v2Topic;
    this.privateTopic = tls ? privateTopic : null;
    this.tls = tls;
    this.caPem = caPem;
    this.listener = listener;
  }

  public boolean isConnected() { return connected; }
  public boolean hasV2Subscription() { return connected && v2Subscribed; }
  public boolean hasPrivateSubscription() { return connected && privateSubscribed; }

  public synchronized void start() {
    if (thread != null) return;
    running = true;
    thread = new Thread(this::loop, "mqtt");
    thread.setDaemon(true);
    thread.start();
  }

  public synchronized void stop() {
    running = false;
    connected = false;
    close(socket);
    if (thread != null) thread.interrupt();
  }

  private void loop() {
    int backoff = 1000;
    try {
      while (running) {
        try (Socket transport = new Socket()) {
          socket = transport;
          if (!running) break;
          transport.connect(new InetSocketAddress(host, port), 10_000);
          transport.setTcpNoDelay(true);
          try (Socket connection = tls ? MqttTls.connect(transport, host, port, caPem) : transport) {
            socket = connection;
            if (!running) break;
            connection.setSoTimeout(1000);
            InputStream in = connection.getInputStream();
            List<StartupCommand> startup = handshake(connection, in);
            backoff = 1000;
            if (hasText(willTopic)) writePublish(connection, willTopic, "online", true, 0);
            if (!running) break;
            connected = true;
            if (listener != null) listener.onConnected();
            for (StartupCommand command : startup) {
              if (subscribed(command.topic)) {
                deliver(command.topic, command.payload, command.retained);
                acknowledge(connection, command.packetId);
              }
            }
            readLoop(connection, in);
          }
        } catch (IOException | RuntimeException error) {
          connected = false;
          if (running && listener != null) {
            String reason = error instanceof ProtocolException ? error.getMessage()
                : error instanceof SSLException ? "MQTT TLS verification failed" : "MQTT connection lost";
            listener.onDisconnected(reason);
          }
        } finally {
          connected = false;
          v2Subscribed = false;
          privateSubscribed = false;
          socket = null;
          synchronized (pending) { pending.clear(); }
        }
        if (!running) break;
        try { Thread.sleep(backoff); } catch (InterruptedException stopped) { break; }
        backoff = Math.min(backoff * 2, 30_000);
      }
    } finally {
      synchronized (this) {
        thread = null;
      }
    }
  }

  private List<StartupCommand> handshake(Socket connection, InputStream in) throws IOException {
    ByteArrayOutputStream connect = new ByteArrayOutputStream();
    writeString(connect, "MQTT");
    connect.write(4); // MQTT 3.1.1
    int flags = 0x02; // Clean session, including on reconnect.
    boolean hasPass = hasText(pass);
    boolean hasUser = hasText(user) || hasPass;
    boolean hasWill = hasText(willTopic);
    if (hasUser) flags |= 0x80;
    if (hasPass) flags |= 0x40;
    if (hasWill) flags |= 0x24; // Will Flag + Will Retain, Will QoS 0.
    connect.write(flags);
    connect.write(0);
    connect.write(KEEP_ALIVE_SECONDS);
    writeString(connect, clientId);
    if (hasWill) {
      writeString(connect, willTopic);
      writeString(connect, willPayload);
    }
    if (hasUser) writeString(connect, user != null ? user : "");
    if (hasPass) writeString(connect, pass);
    send(connection, 0x10, connect);

    long deadline = monotonicMs() + IO_TIMEOUT_MS;
    if (readByte(in, deadline) != 0x20 || readRemainingLength(in, deadline) != 2) {
      throw new ProtocolException("invalid MQTT CONNACK");
    }
    byte[] connack = readBody(in, 2, deadline);
    if (connack[0] != 0 || connack[1] != 0) throw new ProtocolException("MQTT CONNECT refused");

    // Give the broker the opportunity to replay HLS configuration before accepting commands.
    // Missing retained data is allowed: text and photos work while video awaits a valid origin.
    if (hasText(configTopic)) subscribe(connection, in, configTopic, 1, 0, true, null);
    if (hasText(subTopic)) subscribe(connection, in, subTopic, 2, 0, false, null);
    List<StartupCommand> startup = new ArrayList<>();
    if (hasText(v2Topic)) v2Subscribed = subscribe(connection, in, v2Topic, 3, 1, true, startup);
    if (v2Subscribed && hasText(privateTopic)) {
      privateSubscribed = subscribe(connection, in, privateTopic, 4, 1, true, startup);
    }
    return startup;
  }

  private boolean subscribe(Socket connection, InputStream in, String topic, int packetId, int qos,
                            boolean optional, List<StartupCommand> startup) throws IOException {
    ByteArrayOutputStream subscribe = new ByteArrayOutputStream();
    subscribe.write(0);
    subscribe.write(packetId);
    writeString(subscribe, topic);
    subscribe.write(qos);
    send(connection, 0x82, subscribe);
    long deadline = monotonicMs() + IO_TIMEOUT_MS;
    while (true) {
      int type = readByte(in, deadline);
      int length = readRemainingLength(in, deadline);
      if ((type & 0xF0) == 0x30) {
        // MQTT permits PUBLISH before the matching SUBACK. Defer v2 delivery until granted QoS 1.
        readPublish(connection, in, type, length, deadline, startup);
        continue;
      }
      if (type != 0x90 || length != 3) throw new ProtocolException("invalid MQTT SUBACK");
      byte[] suback = readBody(in, 3, deadline);
      if (suback[0] != 0 || suback[1] != packetId) {
        throw new ProtocolException("invalid MQTT SUBACK packet ID");
      }
      if (suback[2] == qos) return true;
      if (optional && (suback[2] == (byte) 0x80 || suback[2] == 0)) return false;
      throw new ProtocolException("MQTT subscription refused");
    }
  }

  public void publish(String topic, String payload, boolean retain) {
    Socket connection = socket;
    if (!connected || connection == null) return;
    try {
      writePublish(connection, topic, payload, retain, 0);
    } catch (IOException error) {
      close(connection);
    }
  }

  /** Queues one wire-level QoS 1 publication. A PUBACK confirms receipt by the broker only. */
  public boolean publishQos1(String topic, String payload, boolean retain) {
    Socket connection = socket;
    final int packetId;
    synchronized (pending) {
      if (!connected || connection == null || connection != socket
          || pending.size() >= MAX_PENDING_PUBLISHES) return false;
      do {
        nextPublishId = nextPublishId >= 65_535 ? 16 : nextPublishId + 1;
      } while (pending.containsKey(nextPublishId));
      packetId = nextPublishId;
      pending.put(packetId, monotonicMs() + IO_TIMEOUT_MS);
    }
    try {
      writePublish(connection, topic, payload, retain, packetId);
      return true;
    } catch (IOException error) {
      close(connection);
      return false;
    }
  }

  private void writePublish(Socket connection, String topic, String payload, boolean retain,
                            int packetId) throws IOException {
    ByteArrayOutputStream contents = new ByteArrayOutputStream();
    writeString(contents, topic);
    if (packetId != 0) writePacketId(contents, packetId);
    contents.write(payload.getBytes(UTF_8));
    if (contents.size() > MAX_PACKET_BYTES - 4) throw new ProtocolException("MQTT packet too large");
    send(connection, 0x30 | (retain ? 1 : 0) | (packetId != 0 ? 2 : 0), contents);
  }

  private void readLoop(Socket connection, InputStream in) throws IOException {
    long nextPing = monotonicMs() + KEEP_ALIVE_SECONDS * 500L;
    boolean awaitingPong = false;
    while (running) {
      long now = monotonicMs();
      synchronized (pending) {
        for (Long due : pending.values()) {
          if (now >= due) throw new ProtocolException("MQTT PUBACK timeout");
        }
      }
      if (now >= nextPing) {
        if (awaitingPong) throw new ProtocolException("MQTT ping timeout");
        send(connection, 0xC0, new ByteArrayOutputStream());
        awaitingPong = true;
        nextPing = monotonicMs() + KEEP_ALIVE_SECONDS * 500L;
      }
      int type;
      try {
        type = in.read();
      } catch (SocketTimeoutException idle) {
        continue;
      }
      if (type < 0) throw new EOFException();
      long deadline = monotonicMs() + IO_TIMEOUT_MS;
      int length = readRemainingLength(in, deadline);
      if ((type & 0xF0) == 0x30) {
        readPublish(connection, in, type, length, deadline, null);
      } else if (type == 0x40 && length == 2) {
        int packetId = readPacketId(in, deadline);
        synchronized (pending) { pending.remove(packetId); }
      } else if (type == 0xD0 && length == 0 && awaitingPong) {
        awaitingPong = false;
      } else {
        throw new ProtocolException("unexpected MQTT packet");
      }
    }
  }

  private void readPublish(Socket connection, InputStream in, int type, int length,
                           long deadline, List<StartupCommand> startup) throws IOException {
    int qos = (type >>> 1) & 3;
    if (qos > 1 || (qos == 0 && (type & 8) != 0) || length < (qos == 1 ? 5 : 3)) {
      throw new ProtocolException("invalid MQTT PUBLISH");
    }
    int topicLength = (readByte(in, deadline) << 8) | readByte(in, deadline);
    int packetIdLength = qos == 1 ? 2 : 0;
    if (topicLength == 0 || topicLength > length - 2 - packetIdLength) {
      throw new ProtocolException("invalid MQTT topic length");
    }
    String topic = new String(readBody(in, topicLength, deadline), UTF_8);
    int packetId = qos == 1 ? readPacketId(in, deadline) : 0;
    int payloadLength = length - 2 - topicLength - packetIdLength;
    boolean config = topic.equals(configTopic);
    boolean retained = (type & 1) != 0;
    boolean commandTopic = topic.equals(v2Topic) || topic.equals(privateTopic);
    if (commandTopic && qos == 1 && startup != null) {
      int buffered = payloadLength;
      for (StartupCommand command : startup) buffered += command.payload.length;
      if (startup.size() >= MAX_STARTUP_COMMANDS || buffered > MAX_PACKET_BYTES) {
        throw new ProtocolException("too many MQTT messages before SUBACK");
      }
      startup.add(new StartupCommand(topic, packetId, readBody(in, payloadLength, deadline), retained));
      return;
    }
    if (config && payloadLength > HlsOrigin.MAX_BYTES) {
      // Do not allocate an oversized config. Revoke trust just as for an empty publication.
      if (running && listener != null) listener.onMessage(topic, "", retained);
      discardBody(in, payloadLength, deadline);
    } else if (config || topic.equals(subTopic) || (qos == 1 && subscribed(topic))) {
      deliver(topic, readBody(in, payloadLength, deadline), retained);
    } else {
      discardBody(in, payloadLength, deadline);
    }
    if (qos == 1 && (!commandTopic || subscribed(topic))) acknowledge(connection, packetId);
  }

  private boolean subscribed(String topic) {
    return (v2Subscribed && topic.equals(v2Topic)) || (privateSubscribed && topic.equals(privateTopic));
  }

  private void deliver(String topic, byte[] payload, boolean retained) {
    if (running && listener != null) listener.onMessage(topic, new String(payload, UTF_8), retained);
  }

  private void acknowledge(Socket connection, int packetId) throws IOException {
    ByteArrayOutputStream ack = new ByteArrayOutputStream(2);
    writePacketId(ack, packetId);
    send(connection, 0x40, ack);
  }

  private static final class StartupCommand {
    final String topic;
    final int packetId;
    final byte[] payload;
    final boolean retained;

    StartupCommand(String topic, int packetId, byte[] payload, boolean retained) {
      this.topic = topic;
      this.packetId = packetId;
      this.payload = payload;
      this.retained = retained;
    }
  }

  private int readPacketId(InputStream in, long deadline) throws IOException {
    int packetId = (readByte(in, deadline) << 8) | readByte(in, deadline);
    if (packetId == 0) throw new ProtocolException("invalid MQTT packet ID");
    return packetId;
  }

  private static void writePacketId(ByteArrayOutputStream out, int packetId) {
    out.write(packetId >>> 8);
    out.write(packetId & 0xFF);
  }

  private int readRemainingLength(InputStream in, long deadline) throws IOException {
    int value = 0;
    for (int i = 0; i < 4; i++) {
      int digit = readByte(in, deadline);
      value |= (digit & 0x7F) << (7 * i);
      if (value > MAX_PACKET_BYTES - (2 + i)) throw new ProtocolException("MQTT packet too large");
      if ((digit & 0x80) == 0) {
        if (i > 0 && digit == 0) throw new ProtocolException("invalid MQTT remaining length");
        return value;
      }
    }
    throw new ProtocolException("invalid MQTT remaining length");
  }

  private int readByte(InputStream in, long deadline) throws IOException {
    while (running && monotonicMs() < deadline) {
      try {
        int value = in.read();
        if (value < 0) throw new EOFException();
        return value;
      } catch (SocketTimeoutException partial) { }
    }
    throw new SocketTimeoutException();
  }

  private byte[] readBody(InputStream in, int size, long deadline) throws IOException {
    byte[] data = new byte[size];
    readFully(in, data, size, deadline);
    return data;
  }

  private void discardBody(InputStream in, int size, long deadline) throws IOException {
    byte[] chunk = new byte[Math.min(size, 1024)];
    while (size > 0) {
      int count = Math.min(size, chunk.length);
      readFully(in, chunk, count, deadline);
      size -= count;
    }
  }

  private void readFully(InputStream in, byte[] data, int size, long deadline) throws IOException {
    int offset = 0;
    while (offset < size) {
      if (!running || monotonicMs() >= deadline) throw new SocketTimeoutException();
      try {
        int bytes = in.read(data, offset, size - offset);
        if (bytes < 0) throw new EOFException();
        offset += bytes;
      } catch (SocketTimeoutException partial) { }
    }
  }

  private void send(Socket connection, int header, ByteArrayOutputStream contents) throws IOException {
    ByteArrayOutputStream packet = new ByteArrayOutputStream();
    packet.write(header);
    int remaining = contents.size();
    do {
      int digit = remaining & 0x7F;
      remaining >>>= 7;
      packet.write(remaining == 0 ? digit : digit | 0x80);
    } while (remaining > 0);
    contents.writeTo(packet);
    synchronized (writes) {
      OutputStream out = connection.getOutputStream();
      packet.writeTo(out);
      out.flush();
    }
  }

  private static void writeString(ByteArrayOutputStream out, String text) throws IOException {
    byte[] utf8 = text.getBytes(UTF_8);
    if (utf8.length > 65_535) throw new ProtocolException("MQTT field too long");
    out.write(utf8.length >>> 8);
    out.write(utf8.length & 0xFF);
    out.write(utf8);
  }

  private static boolean hasText(String value) { return value != null && !value.isEmpty(); }

  private static long monotonicMs() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

  private static void close(Socket connection) {
    if (connection != null) try { connection.close(); } catch (IOException ignored) { }
  }

  private static final class ProtocolException extends IOException {
    ProtocolException(String message) { super(message); }
  }
}
