package com.local.camoverlay;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;

import javax.net.ssl.HttpsURLConnection;

/** Loads a single approved HTTPS image without redirects or ambient proxy credentials. */
final class SuiteImage {
  private static final int MAX_BYTES = 512 * 1024;
  private static final long MAX_READ_MS = 5_000L;

  static Bitmap fetch(URI address) {
    HttpsURLConnection connection = null;
    try {
      connection = (HttpsURLConnection) address.toURL().openConnection(java.net.Proxy.NO_PROXY);
      connection.setInstanceFollowRedirects(false);
      connection.setUseCaches(false);
      connection.setConnectTimeout(3_000);
      connection.setReadTimeout(3_000);
      connection.setRequestProperty("Accept", "image/jpeg, image/png, image/webp");
      if (connection.getResponseCode() != HttpsURLConnection.HTTP_OK
          || connection.getContentLength() > MAX_BYTES) return null;
      String type = connection.getContentType();
      if (type == null || !supported(type.split(";", 2)[0].trim())) return null;
      try (InputStream input = connection.getInputStream()) {
        byte[] image = read(input);
        return image == null ? null : decode(image);
      }
    } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
      return null;
    } finally {
      if (connection != null) connection.disconnect();
    }
  }

  private static byte[] read(InputStream input) throws IOException {
    long deadline = SystemClock.elapsedRealtime() + MAX_READ_MS;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    byte[] buffer = new byte[8_192];
    int count;
    while ((count = input.read(buffer)) != -1) {
      if (bytes.size() > MAX_BYTES - count || SystemClock.elapsedRealtime() >= deadline
          || Thread.currentThread().isInterrupted()) return null;
      bytes.write(buffer, 0, count);
    }
    return bytes.toByteArray();
  }

  private static Bitmap decode(byte[] image) {
    BitmapFactory.Options options = new BitmapFactory.Options();
    options.inJustDecodeBounds = true;
    BitmapFactory.decodeByteArray(image, 0, image.length, options);
    if (!supported(options.outMimeType) || options.outWidth <= 0 || options.outHeight <= 0
        || (long) options.outWidth * options.outHeight > 2_000_000L) return null;
    options.inJustDecodeBounds = false;
    return BitmapFactory.decodeByteArray(image, 0, image.length, options);
  }

  private static boolean supported(String mime) {
    return "image/jpeg".equals(mime) || "image/png".equals(mime) || "image/webp".equals(mime);
  }

  private SuiteImage() { }
}
