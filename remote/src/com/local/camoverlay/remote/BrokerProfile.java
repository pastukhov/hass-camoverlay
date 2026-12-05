package com.local.camoverlay.remote;

import org.eclipse.paho.client.mqttv3.MqttConnectOptions;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

final class BrokerProfile {
    final String host;
    final int port;
    final boolean tls;
    final String login;
    final String secret;
    final String ca;
    final boolean restricted;

    BrokerProfile(String host, int port, boolean tls, String login, String secret, String ca, boolean restricted) {
        this.host = host.trim().toLowerCase(Locale.ROOT);
        this.port = port;
        this.tls = tls;
        this.login = login.trim();
        this.secret = secret;
        this.ca = ca;
        this.restricted = restricted;
        if (port < 1 || port > 65535 || this.host.length() > 253 || this.host.isEmpty()) {
            throw new IllegalArgumentException("Укажите имя или IP брокера и порт 1–65535");
        }
        URI address = URI.create(address());
        if (address.getHost() == null || address.getRawUserInfo() != null || address.getPort() != port
                || !address.getRawPath().isEmpty() || address.getRawQuery() != null || address.getFragment() != null) {
            throw new IllegalArgumentException("Укажите только DNS-имя или IP брокера");
        }
        if (this.login.length() > 256 || secret.length() > 1024 || (!secret.isEmpty() && this.login.isEmpty())) {
            throw new IllegalArgumentException("Проверьте имя пользователя и пароль брокера");
        }
        if ((!ca.isEmpty() && !tls) || (restricted && (!tls || this.login.isEmpty() || secret.isEmpty()))) {
            throw new IllegalArgumentException("Для защищённого профиля нужны TLS, логин и пароль");
        }
    }

    String address() {
        String literal = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return (tls ? "ssl" : "tcp") + "://" + literal + ":" + port;
    }

    String scope() {
        return Wire.hash(address() + "\n" + login + "\n" + ca);
    }

    boolean sameCredentials(BrokerProfile other) {
        return other != null && scope().equals(other.scope()) && Objects.equals(secret, other.secret);
    }

    MqttConnectOptions connectOptions() throws Exception {
        MqttConnectOptions options = new MqttConnectOptions();
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setCleanSession(true);
        options.setAutomaticReconnect(false);
        options.setMaxInflight(24);
        options.setConnectionTimeout(8);
        options.setKeepAliveInterval(12);
        if (!login.isEmpty()) {
            options.setUserName(login);
            if (!secret.isEmpty()) options.setPassword(secret.toCharArray());
        }
        if (tls) {
            options.setSocketFactory(socketFactory());
            options.setHttpsHostnameVerificationEnabled(true);
        }
        return options;
    }

    private SSLSocketFactory socketFactory() throws Exception {
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        KeyStore roots = null;
        if (!ca.isEmpty()) {
            roots = KeyStore.getInstance(KeyStore.getDefaultType());
            roots.load(null, null);
            roots.setCertificateEntry("paired-broker-ca", certificate(Base64.getDecoder().decode(ca)));
        }
        trust.init(roots);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, trust.getTrustManagers(), null);
        return ssl.getSocketFactory();
    }

    static X509Certificate certificate(byte[] content) throws GeneralSecurityException {
        if (content.length == 0 || content.length > 32_768) {
            throw new GeneralSecurityException("Укажите один сертификат CA в формате PEM или DER");
        }
        ByteArrayInputStream stream = new ByteArrayInputStream(content);
        Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(stream);
        while (stream.available() > 0) {
            if (!Character.isWhitespace(stream.read())) {
                throw new GeneralSecurityException("Укажите только один сертификат CA");
            }
        }
        X509Certificate x509 = (X509Certificate) cert;
        x509.checkValidity();
        if (x509.getBasicConstraints() < 0) throw new GeneralSecurityException("Файл должен содержать сертификат CA");
        return x509;
    }

    static Pair parsePair(String value) {
        try {
            URI uri = URI.create(value.trim());
            if (!"camoverlay".equals(uri.getScheme()) || !"pair".equals(uri.getRawAuthority())
                    || !uri.getRawPath().isEmpty() || uri.getRawQuery() == null || uri.getRawFragment() != null
                    || value.length() > 1024) throw new IllegalArgumentException();
            Map<String, String> fields = new LinkedHashMap<>();
            for (String part : uri.getRawQuery().split("&", -1)) {
                String[] pair = part.split("=", 2);
                if (pair.length != 2 || fields.put(pair[0], URLDecoder.decode(pair[1], "UTF-8")) != null) {
                    throw new IllegalArgumentException();
                }
            }
            String tls = fields.get("tls");
            if (fields.size() != 4 || !(Objects.equals("true", tls) || Objects.equals("false", tls))) {
                throw new IllegalArgumentException();
            }
            BrokerProfile profile = new BrokerProfile(fields.get("host"), Integer.parseInt(fields.get("port")),
                    Boolean.parseBoolean(tls), "", "", "", false);
            return new Pair(profile, Wire.requireId(fields.get("device")));
        } catch (Exception e) {
            throw new IllegalArgumentException("QR должен содержать брокер, порт, TLS и ID телевизора");
        }
    }

    static final class Pair {
        final BrokerProfile profile;
        final String device;

        Pair(BrokerProfile profile, String device) {
            this.profile = profile;
            this.device = device;
        }
    }
}
