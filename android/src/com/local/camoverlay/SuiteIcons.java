package com.local.camoverlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;

/** The bundled MDI font and name table are loaded at first use. */
final class SuiteIcons {
  private static final int MAX_NAMES = 15_000;
  private static final int MAX_LINE = 70;
  private final Context context;
  private boolean loaded;
  private String[] names;
  private int[] codepoints;
  private Typeface font;

  SuiteIcons(Context context) { this.context = context; }

  View view(String name, int size, int tint) {
    if (name.isEmpty()) return null;
    if (name.startsWith("mdi:") || name.startsWith("mdi-")) name = name.substring(4);
    if (!loaded) load();
    if (font == null) return null;
    int index = Arrays.binarySearch(names, name);
    if (index < 0) return null;
    String glyph = new String(Character.toChars(codepoints[index]));
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setTypeface(font);
    paint.setTextSize(size);
    paint.setColor(tint);
    Rect bounds = new Rect();
    paint.getTextBounds(glyph, 0, glyph.length(), bounds);
    float x = (size - bounds.width()) / 2f - bounds.left;
    float baseline = (size - bounds.height()) / 2f - bounds.top;
    View icon = new View(context) {
      @Override protected void onDraw(Canvas canvas) {
        canvas.drawText(glyph, x, baseline, paint);
      }
    };
    icon.setLayoutParams(new LinearLayout.LayoutParams(size, size));
    return icon;
  }

  private void load() {
    loaded = true;
    try (BufferedReader table = new BufferedReader(
        new InputStreamReader(context.getAssets().open("mdi-icons.tsv"), "US-ASCII"))) {
      ArrayList<String> index = new ArrayList<>();
      int[] glyphs = new int[MAX_NAMES];
      String line;
      while ((line = table.readLine()) != null) {
        int split = line.indexOf('\t');
        int count = index.size();
        if (count == MAX_NAMES || line.length() > MAX_LINE || split <= 0) return;
        String name = line.substring(0, split);
        int glyph = Integer.parseInt(line.substring(split + 1), 16);
        if (!Character.isValidCodePoint(glyph)
            || (count > 0 && index.get(count - 1).compareTo(name) >= 0)) return;
        index.add(name);
        glyphs[count] = glyph;
      }
      names = index.toArray(new String[index.size()]);
      codepoints = Arrays.copyOf(glyphs, names.length);
      font = Typeface.createFromAsset(context.getAssets(), "mdi-overlay.ttf");
    } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
      names = null;
      codepoints = null;
    }
  }
}
