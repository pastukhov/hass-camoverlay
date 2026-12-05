package com.local.camoverlay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.view.View;
import android.widget.LinearLayout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Map;

/** Rasterized MDI symbols shared across all layouts and supported Android versions. */
final class SuiteIcons {
  private static final int COLUMNS = 12;
  private static final int CELL = 80;
  private final Context context;
  private Bitmap atlas;
  private Map<String, Integer> indices;

  SuiteIcons(Context context) { this.context = context; }

  View view(String name, int size, int tint) {
    if (name.isEmpty()) return null;
    if (name.startsWith("mdi:") || name.startsWith("mdi-")) name = name.substring(4);
    if (indices == null) load();
    Integer index = indices.get(name);
    if (atlas == null || index == null) return null;
    int x = index % COLUMNS * CELL;
    int y = index / COLUMNS * CELL;
    Rect source = new Rect(x, y, x + CELL, y + CELL);
    Rect destination = new Rect(0, 0, size, size);
    Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    paint.setColorFilter(new PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN));
    View icon = new View(context) {
      @Override protected void onDraw(Canvas canvas) {
        canvas.drawBitmap(atlas, source, destination, paint);
      }
    };
    icon.setLayoutParams(new LinearLayout.LayoutParams(size, size));
    return icon;
  }

  private void load() {
    indices = new HashMap<>();
    try (BufferedReader names = new BufferedReader(
        new InputStreamReader(context.getAssets().open("mdi-icons.txt"), "US-ASCII"))) {
      String name;
      while ((name = names.readLine()) != null) indices.put(name, indices.size());
      int id = context.getResources().getIdentifier("mdi_overlay_icons", "drawable", context.getPackageName());
      if (id != 0) atlas = BitmapFactory.decodeResource(context.getResources(), id);
    } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
      indices.clear();
    }
  }
}
