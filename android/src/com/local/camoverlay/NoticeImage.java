package com.local.camoverlay;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

/** Checks compressed and uncompressed JPEG limits before creating a Bitmap. */
final class NoticeImage {
  static Bitmap decode(String encoded) {
    if (!validBase64(encoded)) return null;
    try {
      byte[] jpeg = Base64.decode(encoded, Base64.NO_WRAP);
      if (jpeg.length < 4 || jpeg.length > NoticeCommand.MAX_JPEG_BYTES
          || jpeg[0] != (byte) 0xFF || jpeg[1] != (byte) 0xD8
          || jpeg[jpeg.length - 2] != (byte) 0xFF || jpeg[jpeg.length - 1] != (byte) 0xD9) return null;
      BitmapFactory.Options options = new BitmapFactory.Options();
      options.inJustDecodeBounds = true;
      BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
      if (!"image/jpeg".equals(options.outMimeType) || options.outWidth <= 0 || options.outHeight <= 0
          || (long) options.outWidth * options.outHeight > 2_000_000L) return null;
      options.inJustDecodeBounds = false;
      return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
    } catch (IllegalArgumentException | OutOfMemoryError invalid) {
      return null;
    }
  }

  private static boolean validBase64(String encoded) {
    if (encoded == null) return false;
    int length = encoded.length();
    if (length == 0 || length > NoticeCommand.MAX_BASE64_CHARS || length % 4 != 0) return false;
    int end = length;
    if (encoded.charAt(end - 1) == '=') end--;
    if (encoded.charAt(end - 1) == '=') end--;
    if (length / 4 * 3 - (length - end) > NoticeCommand.MAX_JPEG_BYTES) return false;
    for (int i = 0; i < end; i++) {
      char c = encoded.charAt(i);
      if (!(c >= 'A' && c <= 'Z') && !(c >= 'a' && c <= 'z')
          && !(c >= '0' && c <= '9') && c != '+' && c != '/') return false;
    }
    return true;
  }

  private NoticeImage() {}
}
