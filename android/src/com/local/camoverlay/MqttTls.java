package com.local.camoverlay;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.IDN;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/** A verified TLS 1.2 or newer MQTT socket. A provisioned CA is private to this connection. */
final class MqttTls {
    static Socket connect(Socket socket, String host, int port, String caPem) throws IOException {
        final SSLContext context;
        try {
            context = SSLContext.getInstance("TLS");
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            if (caPem == null || caPem.isEmpty()) {
                trust.init((KeyStore) null);
            } else {
                if (caPem.length() > 32_768) throw new GeneralSecurityException();
                KeyStore roots = KeyStore.getInstance(KeyStore.getDefaultType());
                roots.load(null, null);
                CertificateFactory factory = CertificateFactory.getInstance("X.509");
                Collection<? extends Certificate> certificates = factory.generateCertificates(
                        new ByteArrayInputStream(caPem.getBytes(Charset.forName("US-ASCII"))));
                if (certificates.isEmpty() || certificates.size() > 8) throw new GeneralSecurityException();
                int index = 0;
                for (Certificate certificate : certificates) {
                    if (!(certificate instanceof X509Certificate)
                            || ((X509Certificate) certificate).getBasicConstraints() < 0) {
                        throw new GeneralSecurityException();
                    }
                    roots.setCertificateEntry("mqtt-ca-" + index++, certificate);
                }
                trust.init(roots);
            }
            context.init(null, trust.getTrustManagers(), null);
        } catch (GeneralSecurityException | IOException error) {
            throw new SSLHandshakeException("invalid MQTT TLS trust configuration");
        }
        SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(socket, host, port, true);
        try {
            List<String> protocols = new ArrayList<>();
            for (String protocol : tls.getSupportedProtocols()) {
                if ("TLSv1.2".equals(protocol) || "TLSv1.3".equals(protocol)) protocols.add(protocol);
            }
            if (protocols.isEmpty()) throw new SSLHandshakeException("MQTT requires TLS 1.2 or newer");
            tls.setEnabledProtocols(protocols.toArray(new String[0]));
            tls.setSoTimeout(10_000);
            tls.startHandshake();
            Certificate leaf = tls.getSession().getPeerCertificates()[0];
            if (!(leaf instanceof X509Certificate) || !matchesHost((X509Certificate) leaf, host)) {
                throw new SSLHandshakeException("MQTT certificate does not match the broker hostname");
            }
            return tls;
        } catch (IOException | RuntimeException error) {
            try { tls.close(); } catch (IOException ignored) { }
            throw error;
        }
    }

    private static boolean matchesHost(X509Certificate leaf, String host) {
        try {
            Collection<List<?>> names = leaf.getSubjectAlternativeNames();
            if (names == null) return false;
            boolean address = host.indexOf(':') >= 0 || host.matches("[0-9.]+");
            for (List<?> name : names) {
                if (name.size() < 2 || !(name.get(1) instanceof String)) continue;
                String value = (String) name.get(1);
                if (address && Integer.valueOf(7).equals(name.get(0))
                        && InetAddress.getByName(host).equals(InetAddress.getByName(value))) return true;
                if (!address && Integer.valueOf(2).equals(name.get(0)) && matchesDns(host, value)) return true;
            }
        } catch (IOException | GeneralSecurityException | IllegalArgumentException error) {
            return false;
        }
        return false;
    }

    static boolean matchesDns(String host, String certificateName) {
        String ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.US);
        String pattern = certificateName.toLowerCase(Locale.US);
        if (pattern.indexOf('*') < 0) return ascii.equals(pattern);
        return pattern.startsWith("*.") && pattern.indexOf('*', 1) < 0
                && pattern.indexOf('.', 2) > 2 && ascii.indexOf('.') > 0
                && ascii.substring(ascii.indexOf('.')).equals(pattern.substring(1));
    }

    private MqttTls() { }
}
