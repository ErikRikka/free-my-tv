package io.freemytv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Material Symbols Rounded icons (Apache 2.0), rendered by tools/make_symbols.py as white PNGs in assets/symbols. Drawn
 * like text: `pointSize` is the size of the font next to the icon, and the icon is centered on that font's cap height.
 */
final class Symbols {
    private Symbols() {}

    /**
     * PNG pixels per em of `pointSize` (a 96 pt × 1.5 px/pt reference scale). tools/make_symbols.py renders a 172 px
     * em, so an icon's em is drawn at ~1.2 × `pointSize`.
     */
    private static final float PX_PER_POINT = 96 * 1.5f;
    private static final Map<String, Bitmap> CACHE = new HashMap<>();
    private static final Paint PAINT = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private static final RectF RECT = new RectF();

    static Bitmap get(Context c, String name) {
        synchronized (CACHE) {
            if (CACHE.containsKey(name)) return CACHE.get(name);
            Bitmap b = null;
            try (InputStream in = c.getAssets().open("symbols/" + name + ".png")) {
                Bitmap raw = BitmapFactory.decodeStream(in);
                if (raw != null) {
                    b = raw.extractAlpha();
                    raw.recycle();
                    b.setHasMipMap(true);
                }
            } catch (IOException ignored) {
            }
            CACHE.put(name, b);
            return b;
        }
    }

    static float width(Context c, String name, float pointSize) {
        Bitmap b = get(c, name);
        return b == null ? 0 : b.getWidth() * pointSize / PX_PER_POINT;
    }

    /** Draws centered at (cx, cy) in the given color (lighter, translucent parts of the symbol stay lighter). */
    static void draw(Context c, Canvas canvas, String name, float cx, float cy, float pointSize, int color) {
        Bitmap b = get(c, name);
        if (b == null) return;
        synchronized (PAINT) {   // card loading (another thread) also draws symbols
            drawLocked(canvas, b, cx, cy, pointSize, color);
        }
    }

    private static void drawLocked(Canvas canvas, Bitmap b, float cx, float cy, float pointSize, int color) {
        float w = b.getWidth() * pointSize / PX_PER_POINT, h = b.getHeight() * pointSize / PX_PER_POINT;
        PAINT.setColor(color);
        RECT.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2);
        canvas.drawBitmap(b, null, RECT, PAINT);
    }

    private static final Map<String, android.graphics.drawable.Drawable> ICONS = new HashMap<>();
    private static final Map<android.graphics.drawable.Drawable, Integer> TINTS = new HashMap<>();

    /**
     * The line icons (Lucide, ISC license) as vectors in res/drawable/ic_<name>.xml (tools/svg_to_vector.py): drawn by
     * the TV at the exact size, so they stay sharp; a bitmap scaled down showed jagged edges. False when there's none.
     */
    static boolean icon(Context c, Canvas canvas, String name, float cx, float cy, float size, int color) {
        android.graphics.drawable.Drawable d;
        synchronized (ICONS) {
            if (!ICONS.containsKey(name)) {
                int id = c.getResources().getIdentifier("ic_" + name, "drawable", c.getPackageName());
                android.graphics.drawable.Drawable raw = id == 0 ? null : c.getDrawable(id);
                ICONS.put(name, raw == null ? null : raw.mutate());
            }
            d = ICONS.get(name);
        }
        if (d == null) return false;
        synchronized (d) {
            // Bounds and tint set only when they change: setTint each frame allocates a new tint filter.
            int base = Math.max(1, Math.round(size));
            if (d.getBounds().width() != base) d.setBounds(0, 0, base, base);
            synchronized (TINTS) {
                Integer last = TINTS.get(d);
                if (last == null || last != color) {
                    d.setTint(color);
                    TINTS.put(d, color);
                }
            }
            int save = canvas.save();
            canvas.translate(cx - base / 2f, cy - base / 2f);
            d.draw(canvas);
            canvas.restoreToCount(save);
        }
        return true;
    }

    /** Weather symbol for an Open-Meteo WMO weather code. */
    static String weather(int code, boolean day) {
        if (code <= 1) return day ? "sunny" : "clear_night";
        if (code == 2) return day ? "partly_cloudy_day" : "partly_cloudy_night";
        if (code == 3) return "cloud";
        if (code == 45 || code == 48) return "foggy";
        if (code >= 51 && code <= 57) return "rainy";
        if (code == 65 || code == 67 || code == 82) return "rainy";
        if (code >= 71 && code <= 77 || code == 85 || code == 86) return "snowflake";
        if (code >= 95) return "thunderstorm";
        return "rainy";
    }
}
