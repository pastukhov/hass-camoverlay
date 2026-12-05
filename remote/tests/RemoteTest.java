package com.local.camoverlay.remote;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.Base64;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

public final class RemoteTest {
    public static void main(String[] args) throws Exception {
        wire();
        pairing();
        tls(Paths.get(args[0]));
        System.out.println("CamOverlay Remote wire, QR and MQTT/TLS smoke passed");
    }

    private static void wire() throws Exception {
        byte[] settings = Wire.command("phone1", "request1", "settings.patch", 123456, 8L,
                Wire.object("clock", Wire.object("enabled", true)));
        JSONObject patch = new JSONObject(new String(settings, StandardCharsets.UTF_8));
        check(patch.getInt("v") == 2 && patch.getLong("expected_revision") == 8
                && patch.getLong("expires_at_ms") == 123456 && patch.getString("client_id").equals("phone1")
                && patch.getJSONObject("data").getJSONObject("clock").getBoolean("enabled"), "revision envelope");
        try {
            Wire.command("phone1", "request2", "preset.apply", 123456, null, Wire.object("id", "quiet"));
            throw new AssertionError("revisionless mutation accepted");
        } catch (IllegalArgumentException expected) { }
        String id = Wire.privateId("phone1", "com.example", "android-key");
        check(Wire.ID.matcher(id).matches() && !id.equals(Wire.privateId("phone2", "com.example", "android-key"))
                && !id.equals(Wire.privateId("phone1", "com.other", "android-key")), "stable metadata scopes");
        JSONObject remove = new JSONObject(new String(Wire.command("phone1", "request2", "notice.remove",
                123456, 8L, Wire.object("id", id, "private", true)), StandardCharsets.UTF_8));
        check(!remove.has("expected_revision") && remove.getJSONObject("data").getBoolean("private"), "private transient");
        check(Wire.destination("tv-1", "state.get", new JSONObject()).equals("camoverlay/tv-1/v2/command"), "command topic");
        check(Wire.destination("tv-1", "notice.remove", remove.getJSONObject("data"))
                .equals("camoverlay/tv-1/v2/private"), "private topic");
        try {
            Wire.destination("tv-1", "state.get", Wire.object("private", true));
            throw new AssertionError("private command given a public path");
        } catch (IllegalArgumentException expected) { }
        try {
            Wire.command("+");
            throw new AssertionError("wildcard accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void pairing() throws Exception {
        String uri = "camoverlay://pair?host=2001%3Adb8%3A%3A3&port=8883&tls=true&device=guest-tv";
        BitMatrix qr = new QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, 240, 240);
        int[] pixels = new int[240 * 240];
        for (int y = 0; y < 240; y++) {
            for (int x = 0; x < 240; x++) pixels[y * 240 + x] = qr.get(x, y) ? 0xFF000000 : 0xFFFFFFFF;
        }
        String wire = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RGBLuminanceSource(240, 240, pixels)))).getText();
        BrokerProfile.Pair pair = BrokerProfile.parsePair(wire);
        check(pair.profile.address().equals("ssl://[2001:db8::3]:8883") && pair.device.equals("guest-tv")
                && pair.profile.login.isEmpty() && pair.profile.secret.isEmpty() && pair.profile.ca.isEmpty(), "pairing");
        for (String invalid : new String[]{uri + "&password=never", uri + "&device=other", uri.replace("guest-tv", "%2B")}) {
            try {
                BrokerProfile.parsePair(invalid);
                throw new AssertionError("malformed QR accepted");
            } catch (IllegalArgumentException expected) { }
        }
        try {
            new BrokerProfile("127.0.0.1", 1883, false, "test", "test", "", true);
            throw new AssertionError("plaintext private profile accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void tls(Path dir) throws Exception {
        String ca = Base64.getEncoder().encodeToString(BrokerProfile.certificate(Files.readAllBytes(dir.resolve("ca.pem")))
                .getEncoded());
        try {
            BrokerProfile.certificate(Files.readAllBytes(dir.resolve("leaf.pem")));
            throw new AssertionError("leaf accepted as CA");
        } catch (java.security.GeneralSecurityException expected) { }
        char[] password = "temporary-smoke-password".toCharArray();
        KeyStore serverKeys = KeyStore.getInstance("PKCS12");
        try (InputStream pkcs12 = Files.newInputStream(dir.resolve("broker.p12"))) {
            serverKeys.load(pkcs12, password);
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(serverKeys, password);
        SSLContext server = SSLContext.getInstance("TLS");
        server.init(managers.getKeyManagers(), null, null);
        mqtt(server, "127.0.0.1", ca, true);
        mqtt(server, "localhost", ca, false);
        mqtt(server, "127.0.0.1", "", false);
    }

    private static void mqtt(SSLContext context, String host, String ca, boolean expect) throws Exception {
        try (SSLServerSocket listener = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(12_000);
            java.util.concurrent.atomic.AtomicReference<Exception> serverIssue = new java.util.concurrent.atomic.AtomicReference<>();
            Thread broker = new Thread(() -> {
                try (SSLSocket connection = (SSLSocket) listener.accept()) {
                    connection.setSoTimeout(12_000);
                    DataInputStream input = new DataInputStream(connection.getInputStream());
                    if (input.readUnsignedByte() != 0x10) throw new IllegalStateException("Expected CONNECT");
                    byte[] connect = new byte[input.readUnsignedByte()];
                    input.readFully(connect);
                    check(connect.length >= 10 && connect[6] == 4 && (connect[7] & 2) != 0, "MQTT 3.1.1 clean session");
                    connection.getOutputStream().write(new byte[]{0x20, 2, 0, 0});
                    connection.getOutputStream().flush();
                    if (input.readUnsignedByte() != 0xE0) throw new IllegalStateException("Expected DISCONNECT");
                } catch (Exception problem) {
                    serverIssue.set(problem);
                }
            });
            broker.start();
            BrokerProfile profile = new BrokerProfile(host, listener.getLocalPort(), true, "user", "password", ca, true);
            MqttClient mqtt = new MqttClient(profile.address(), "remote-smoke", new MemoryPersistence());
            mqtt.setTimeToWait(12_000);
            boolean connected = false;
            try {
                mqtt.connect(profile.connectOptions());
                connected = true;
                mqtt.disconnect();
            } catch (MqttException denied) {
                if (expect) throw denied;
            } finally {
                mqtt.close(true);
            }
            broker.join(13_000);
            check(!broker.isAlive() && connected == expect, "unexpected TLS outcome for " + host);
            if (expect && serverIssue.get() != null) throw serverIssue.get();
        }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
