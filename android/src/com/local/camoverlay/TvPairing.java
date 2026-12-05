package com.local.camoverlay;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;

/** QR contains a public device route. Credentials and CA material remain on the device. */
final class TvPairing {
  static String uri(String host, int port, boolean tls, String device) {
    if (host == null || !host.matches("[A-Za-z0-9.\\[\\]:_-]{1,253}")
        || port < 1 || port > 65535 || !OverlayStyle.validId(device)) return null;
    try {
      return "camoverlay://pair?host=" + URLEncoder.encode(host, "UTF-8") + "&port=" + port
          + "&tls=" + tls + "&device=" + URLEncoder.encode(device, "UTF-8");
    } catch (UnsupportedEncodingException impossible) {
      throw new AssertionError(impossible);
    }
  }

  static BitMatrix matrix(String payload, int size) throws WriterException {
    return new QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size);
  }

  private TvPairing() { }
}
