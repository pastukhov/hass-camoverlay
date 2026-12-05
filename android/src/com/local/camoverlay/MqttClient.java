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
import java.util.concurrent.TimeUnit;

/** MQTT 3.1.1 clean sessions, QoS 0 subscriptions and a retained availability Last Will. */
public class MqttClient {
  static final int MAX_PACKET_BYTES = 768 * 1024;
  private static final Charset UTF_8 = Charset.forName("UTF-8");
  private static final long IO_TIMEOUT_MS = 15_000L;
  private static final int KEEP_ALIVE_SECONDS = 60;

  public interface Listener {
    void onConnected();
    void onMessage(String topic, String payload, boolean retained);
    void onDisconnected(String reason);
  }

  private final String host, clientId, user, pass, subTopic, configTopic, willTopic, willPayload;
  private final int port;
  private final Listener listener;
  private final Object writes = new Object();
  private volatile boolean running, connected;
  private volatile Socket socket;
  private Thread thread;

  public MqttClient(String host, int port, String clientId, String user, String pass,
                    String subTopic, String configTopic, String willTopic, String willPayload,
                    Listener listener) {
    this.host = host;
    this.port = port;
    this.clientId = clientId;
    this.user = user;
    this.pass = pass;
    this.subTopic = subTopic;
    this.configTopic = configTopic;
    this.willTopic = willTopic;
    this.willPayload = willPayload;
    this.listener = listener;
  }

  public boolean isConnected() { return connected; }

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
        try (Socket connection = new Socket()) {
          socket = connection;
          if (!running) break;
          connection.connect(new InetSocketAddress(host, port), 10_000);
          connection.setSoTimeout(1000);
          connection.setTcpNoDelay(true);
          InputStream in = connection.getInputStream();
          handshake(connection, in);
          backoff = 1000;
          if (hasText(willTopic)) writePublish(connection, willTopic, "online", true);
          if (!running) break;
          connected = true;
          if (listener != null) listener.onConnected();
          readLoop(connection, in);
        } catch (IOException | RuntimeException error) {
          connected = false;
          if (running && listener != null) {
            String reason = error instanceof ProtocolException ? error.getMessage() : "MQTT connection lost";
            listener.onDisconnected(reason);
          }
        } finally {
          connected = false;
          socket = null;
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

  private void handshake(Socket connection, InputStream in) throws IOException {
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
    subscribe(connection, in, configTopic, 1, true);
    subscribe(connection, in, subTopic, 2, false);
  }

  private void subscribe(Socket connection, InputStream in, String topic, int packetId,
                         boolean optional) throws IOException {
    ByteArrayOutputStream subscribe = new ByteArrayOutputStream();
    subscribe.write(0);
    subscribe.write(packetId);
    writeString(subscribe, topic);
    subscribe.write(0); // QoS 0.
    send(connection, 0x82, subscribe);
    long deadline = monotonicMs() + IO_TIMEOUT_MS;
    while (true) {
      int type = readByte(in, deadline);
      int length = readRemainingLength(in, deadline);
      if ((type & 0xF0) == 0x30) {
        // MQTT permits retained PUBLISH before the matching SUBACK.
        readPublish(in, type, length, deadline);
        continue;
      }
      if (type != 0x90 || length != 3) throw new ProtocolException("invalid MQTT SUBACK");
      byte[] suback = readBody(in, 3, deadline);
      if (suback[0] != 0 || suback[1] != packetId) {
        throw new ProtocolException("invalid MQTT SUBACK packet ID");
      }
      if (suback[2] == 0 || (optional && suback[2] == (byte) 0x80)) return;
      throw new ProtocolException("MQTT subscription refused");
    }
  }

  public void publish(String topic, String payload, boolean retain) {
    Socket connection = socket;
    if (!connected || connection == null) return;
    try {
      writePublish(connection, topic, payload, retain);
    } catch (IOException error) {
      close(connection);
    }
  }

  private void writePublish(Socket connection, String topic, String payload, boolean retain)
      throws IOException {
    ByteArrayOutputStream contents = new ByteArrayOutputStream();
    writeString(contents, topic);
    contents.write(payload.getBytes(UTF_8));
    send(connection, retain ? 0x31 : 0x30, contents);
  }

  private void readLoop(Socket connection, InputStream in) throws IOException {
    long nextPing = monotonicMs() + KEEP_ALIVE_SECONDS * 500L;
    boolean awaitingPong = false;
    while (running) {
      if (monotonicMs() >= nextPing) {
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
        readPublish(in, type, length, deadline);
      } else if (type == 0xD0 && length == 0 && awaitingPong) {
        awaitingPong = false;
      } else {
        throw new ProtocolException("unexpected MQTT packet");
      }
    }
  }

  private void readPublish(InputStream in, int type, int length, long deadline) throws IOException {
    // QoS 0 has no packet ID and DUP must be unset.
    if ((type & 0x0E) != 0 || length < 3) throw new ProtocolException("invalid MQTT PUBLISH");
    int topicLength = (readByte(in, deadline) << 8) | readByte(in, deadline);
    if (topicLength == 0 || topicLength > length - 2) {
      throw new ProtocolException("invalid MQTT topic length");
    }
    String topic = new String(readBody(in, topicLength, deadline), UTF_8);
    int payloadLength = length - 2 - topicLength;
    boolean config = configTopic.equals(topic);
    boolean retained = (type & 1) != 0;
    if (config && payloadLength > HlsOrigin.MAX_BYTES) {
      // Do not allocate an oversized config. Revoke trust just as for an empty publication.
      if (running && listener != null) listener.onMessage(topic, "", retained);
      discardBody(in, payloadLength, deadline);
    } else if (config || subTopic.equals(topic)) {
      byte[] payload = readBody(in, payloadLength, deadline);
      if (running && listener != null) listener.onMessage(topic, new String(payload, UTF_8), retained);
    } else {
      discardBody(in, payloadLength, deadline);
    }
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
