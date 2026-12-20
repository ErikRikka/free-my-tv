package io.freemytv;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.TextUtils;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tonight's picks in the drawer, in the weather card's place: 4 portrait posters on the left, and on the right the
 * "Cringe for tonight" shelf (3 tips as rows, then "All 7 tips"), plus the full list drawn over the drawer. Pictures
 * are fetched and shaped (cropped, rounded, a YouTube still whole over its blurred copy) on a worker thread; text is
 * ellipsized when the picks or the layout change. Drawing allocates nothing.
 */
final class EveningShelf {
    static final int AMBER = 0xFFEF9F27, AMBER_INK = 0xFF412402;
    /** Focus indexes: posters 0–7 (two rows of 4), the shelf's rows 8–12, "All N tips" 13. */
    static final int POSTERS = 8, COLS = 4, ROWS = 5, ROW0 = POSTERS, ALL = ROW0 + ROWS;
    private static final int MAX_ROWS = ROWS;

    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> images = new HashMap<>();
    private final List<String> loading = new ArrayList<>();
    private volatile java.util.Set<String> keepUrls = new java.util.HashSet<>();
    private volatile int generation;
    private volatile boolean destroyed;

    private List<EveningPicks.Item> posters = new ArrayList<>(), cringe = new ArrayList<>();
    private long builtAt;
    private int builtDays = -1;   // calendar days since they were picked, for "today" / "yesterday"
    final RectF card = new RectF(), list = new RectF();
    private final RectF[] posterRects = rects(POSTERS), rowRects = rects(MAX_ROWS + 1), listRects = rects(7);
    private final String[] posterTitle = new String[POSTERS], posterWhy = new String[POSTERS], rowTitle = new String[7], listTitle = new String[7];
    // "Why it's funny", wrapped to 2 lines in the width left between the cover and the check button
    private final android.text.StaticLayout[] rowWhy = new android.text.StaticLayout[7], listWhy = new android.text.StaticLayout[7];
    Spring[] focus = springs(ALL + 1), listFocus = springs(7);
    private float k = 1;
    private int visiblePosters = COLS;   // as many as the layout has room for
    // Built when the picks or the layout change, so drawing allocates nothing
    private String tonightLabel = "", builtLabel = "", cringeLabel = "", allLabel = "", tipOnly = "", seenLabel = "";
    private float tonightW, vhsW, allW, tipOnlyW, seenW;
    /** The focused row's "Watched" button has the focus instead of the row (→ from the row). */
    boolean checkFocused;
    private final TextPaint head = new TextPaint(Paint.ANTI_ALIAS_FLAG), small = new TextPaint(Paint.ANTI_ALIAS_FLAG),
            title = new TextPaint(Paint.ANTI_ALIAS_FLAG), why = new TextPaint(Paint.ANTI_ALIAS_FLAG),
            chip = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), photo = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final RectF tmp = new RectF();

    EveningShelf(Runnable changed) {
        this.changed = changed;
        head.setTypeface(Ui.semibold);
        small.setTypeface(Ui.medium);
        title.setTypeface(Ui.semibold);
        why.setTypeface(Ui.medium);
        chip.setTypeface(Ui.semibold);
    }

    boolean visible() {
        return !posters.isEmpty() || !cringe.isEmpty();
    }

    int posterCount() {
        return Math.min(posters.size(), visiblePosters);
    }

    int rowCount() {
        return Math.min(MAX_ROWS, cringe.size());
    }

    /** Whether the shelf ends with "All N tips" (more tips than rows). */
    boolean hasAll() {
        return cringe.size() > MAX_ROWS;
    }

    int listCount() {
        return Math.min(7, cringe.size());
    }

    /** Focus index → the pick it stands for (null for "All N tips"). Posters 0–3, rows 4–6, "All" 7. */
    EveningPicks.Item at(int index) {
        if (index < ROW0) return index < posters.size() ? posters.get(index) : null;
        int r = index - ROW0;
        return r < rowCount() ? cringe.get(r) : null;
    }

    EveningPicks.Item listItem(int i) {
        return i < cringe.size() ? cringe.get(i) : null;
    }

    RectF rectOf(int index) {
        return index < ROW0 ? posterRects[index] : rowRects[index - ROW0];
    }

    RectF listRectOf(int index) {
        return listRects[index];
    }

    void setPicks(List<EveningPicks.Item> p, List<EveningPicks.Item> c, long builtAt) {
        posters = new ArrayList<>(p.subList(0, Math.min(POSTERS, p.size())));
        cringe = new ArrayList<>(c.subList(0, Math.min(7, c.size())));
        this.builtAt = builtAt;
        builtDays = EveningPicks.daysAgo(builtAt, System.currentTimeMillis(), java.util.TimeZone.getDefault());
        prepareText();
        java.util.Set<String> keep = new java.util.HashSet<>();
        for (EveningPicks.Item i : posters) if (i.image != null) keep.add(i.image);
        for (EveningPicks.Item i : cringe) if (i.image != null) keep.add(i.image);
        keepUrls = keep;
        List<Bitmap> drop = new ArrayList<>();
        synchronized (images) {   // yesterday's pictures go: the launcher runs for weeks
            for (java.util.Iterator<Map.Entry<String, Bitmap>> it = images.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Bitmap> e = it.next();
                if (!keep.contains(e.getKey())) {
                    drop.add(e.getValue());
                    it.remove();
                }
            }
        }
        recycleLater(drop);
        if (shapedPosterW > 0 && shapedRowH > 0) {
            for (int i = 0; i < posters.size(); i++) want(posters.get(i).image, true);
            for (EveningPicks.Item i : cringe) want(i.image, false);
        }
    }

    /** The card fills `r`; the list covers `listArea` when open. */
    void layout(RectF r, RectF listArea, float scale) {
        k = scale;
        card.set(r);
        list.set(listArea);
        head.setTextSize(27 * k);
        small.setTextSize(19 * k);
        title.setTextSize(21 * k);
        why.setTextSize(19 * k);
        chip.setTextSize(17 * k);
        float pad = 28 * k, top = r.top + 82 * k, bottom = r.bottom - 26 * k, h = bottom - top, gap = 22 * k;
        // Two rows of 4 portrait (2:3) posters when the card is tall enough, else one row
        int lines = h > 520 * k ? 2 : 1;
        float ph = Math.min((h - gap * (lines - 1)) / lines, 400 * k), pw = ph * 2 / 3;
        for (int i = 0; i < POSTERS; i++) {
            int col = i % COLS, line = i / COLS;
            float x = r.left + pad + col * (pw + gap), y = top + line * (ph + gap);
            if (line >= lines) posterRects[i].setEmpty();
            else posterRects[i].set(x, y, x + pw, y + ph);
        }
        visiblePosters = lines * COLS;
        float sx = posterRects[COLS - 1].right + 60 * k, allH = 40 * k, rowGap = 10 * k;
        float rowH = Math.min(110 * k, (h - allH) / MAX_ROWS - rowGap);
        for (int i = 0; i < MAX_ROWS; i++) rowRects[i].set(sx, top + i * (rowH + rowGap), r.right - pad, top + i * (rowH + rowGap) + rowH);
        rowRects[MAX_ROWS].set(sx, top + MAX_ROWS * (rowH + rowGap), sx + 300 * k, top + MAX_ROWS * (rowH + rowGap) + allH);
        float lt = listArea.top + 78 * k, lh = (listArea.bottom - 24 * k - lt) / 7;
        for (int i = 0; i < 7; i++) listRects[i].set(listArea.left + pad, lt + i * lh, listArea.right - pad, lt + i * lh + lh - 6 * k);
        prepareText();
        // The pictures are shaped to their cells' size: cells of another size get them shaped again (not stretched)
        int pwInt = Math.round(posterRects[0].width()), rhInt = Math.round(rowRects[0].height());
        if (pwInt > 0 && rhInt > 0 && (pwInt != shapedPosterW || rhInt != shapedRowH)) {
            shapedPosterW = pwInt;
            shapedRowH = rhInt;
            generation++;
            List<Bitmap> drop;
            synchronized (images) {
                drop = new ArrayList<>(images.values());
                images.clear();
                loading.clear();
            }
            recycleLater(drop);
            for (EveningPicks.Item i : posters) want(i.image, true);
            for (EveningPicks.Item i : cringe) want(i.image, false);
        }
    }

    private void recycleLater(List<Bitmap> list) {
        if (list.isEmpty()) return;
        main.postDelayed(() -> {
            for (Bitmap b : list) if (b != null && !b.isRecycled()) b.recycle();
        }, 1000);
    }

    void trim() {
        generation++;
        shapedPosterW = -1;
        shapedRowH = -1;
        List<Bitmap> drop;
        synchronized (images) {
            drop = new ArrayList<>(images.values());
            images.clear();
            loading.clear();
        }
        recycleLater(drop);
    }

    void destroy() {
        destroyed = true;
        io.shutdownNow();
        synchronized (images) {
            for (Bitmap b : images.values()) if (b != null && !b.isRecycled()) b.recycle();
            images.clear();
            loading.clear();
        }
    }

    private int shapedPosterW = -1, shapedRowH = -1;

    /** Past midnight the picks are yesterday's: the label says so (called from the home screen's tick). */
    void dateChanged() {
        int days = EveningPicks.daysAgo(builtAt, System.currentTimeMillis(), java.util.TimeZone.getDefault());
        if (days == builtDays) return;
        builtDays = days;
        prepareText();
        changed.run();
    }

    private String builtLabel() {
        if (builtDays < 0) return "";
        java.util.Date at = new java.util.Date(builtAt);
        String time = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(at);
        if (builtDays == 0) return Ui.tr("feito hoje às ", "picked today at ") + time;
        if (builtDays == 1) return Ui.tr("feito ontem às ", "picked yesterday at ") + time;
        return Ui.tr("feito em ", "picked on ") + new java.text.SimpleDateFormat("dd.MM", java.util.Locale.ROOT).format(at);
    }

    private void prepareText() {
        tonightLabel = Ui.tr("Para esta noite", "Tonight");
        builtLabel = builtLabel();
        cringeLabel = Ui.tr("Cringe para esta noite", "Cringe for tonight");
        allLabel = String.format(Ui.tr("Todas as %d dicas  ›", "All %d tips  ›"), listCount());
        tipOnly = Ui.tr("só dica", "tip only");
        seenLabel = "✓";
        seenW = small.measureText(seenLabel);
        tonightW = head.measureText(tonightLabel);
        vhsW = chip.measureText("VHS");
        allW = small.measureText(allLabel);
        tipOnlyW = small.measureText(tipOnly);
        float pw = posterRects[0].width() - 24 * k, rw = textWidth(rowRects[0]), lw = textWidth(listRects[0]);
        for (int i = 0; i < POSTERS; i++) {
            EveningPicks.Item p = i < posters.size() ? posters.get(i) : null;
            posterTitle[i] = p == null ? "" : TextUtils.ellipsize(p.title, title, Math.max(1, pw), TextUtils.TruncateAt.END).toString();
            posterWhy[i] = p == null ? "" : TextUtils.ellipsize(p.why, why, Math.max(1, pw), TextUtils.TruncateAt.END).toString();
        }
        for (int i = 0; i < 7; i++) {
            EveningPicks.Item c = i < cringe.size() ? cringe.get(i) : null;
            rowTitle[i] = c == null || rw <= 0 ? "" : TextUtils.ellipsize(c.title, title, rw, TextUtils.TruncateAt.END).toString();
            listTitle[i] = c == null || lw <= 0 ? "" : TextUtils.ellipsize(c.title, title, lw, TextUtils.TruncateAt.END).toString();
            rowWhy[i] = c == null || rw <= 0 ? null : wrap(c.why, rw);
            listWhy[i] = c == null || lw <= 0 ? null : wrap(c.why, lw);
        }
    }

    /** The room for text in a row: after the 16:9 cover, before the round check button. */
    private float textWidth(RectF r) {
        float th = r.height() - 10 * k, tw = th * 16 / 9, check = Math.min(44 * k, r.height() - 16 * k);
        return r.width() - (5 * k + tw + 16 * k) - (12 * k + check + 18 * k);
    }

    private android.text.StaticLayout wrap(String text, float width) {
        return android.text.StaticLayout.Builder.obtain(text, 0, text.length(), why, Math.max(1, Math.round(width)))
                .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setLineSpacing(0, 1.05f).setIncludePad(false).build();
    }

    boolean step(float dt) {
        boolean moving = false;
        for (Spring s : focus) moving |= s.step(dt);
        for (Spring s : listFocus) moving |= s.step(dt);
        return moving;
    }

    /** Draws the card's contents (the glass under it is the caller's). ink/dim: the drawer's text colors now. */
    void draw(Canvas c, int ink, int dim, boolean night) {
        float pad = 28 * k, base = card.top + 46 * k;
        head.setColor(ink);
        c.drawText(tonightLabel, card.left + pad, base, head);
        if (!builtLabel.isEmpty()) {
            small.setColor(dim);
            c.drawText(builtLabel, card.left + pad + tonightW + 14 * k, base, small);
        }
        int top = -1;
        int shown = posterCount();
        for (int i = 0; i < shown; i++) if (focus[i].value > 0.02f && (top < 0 || focus[i].value > focus[top].value)) top = i;
        for (int i = 0; i < shown; i++) if (i != top) drawPoster(c, i);
        if (top >= 0) drawPoster(c, top);

        if (cringe.isEmpty()) return;
        float sx = rowRects[0].left;
        fill.setShader(null);
        fill.setColor(Ui.alpha(ink, 0.14f));
        c.drawRect(sx - 31 * k, card.top + 70 * k, sx - 30 * k, card.bottom - 26 * k, fill);   // the divider
        float cw = vhsW + 16 * k;
        tmp.set(sx, base - 21 * k, sx + cw, base + 5 * k);
        fill.setColor(AMBER);
        c.drawRoundRect(tmp, 5 * k, 5 * k, fill);
        chip.setColor(AMBER_INK);
        c.drawText("VHS", sx + 8 * k, base - 2 * k, chip);
        head.setColor(night ? 0xFFFAC775 : 0xFF854F0B);
        c.drawText(cringeLabel, sx + cw + 12 * k, base, head);
        for (int i = 0; i < rowCount(); i++) drawRow(c, rowRects[i], i, false, focus[ROW0 + i].value, ink, night, checkFocused && focus[ROW0 + i].target > 0.5f);
        if (hasAll()) {
            float f = Ui.clamp(focus[ALL].value);
            RectF r = rowRects[MAX_ROWS];
            small.setColor(f > 0.5f ? 0xFF111114 : dim);
            float lw = allW + 28 * k;
            tmp.set(r.left, r.centerY() - 17 * k, r.left + lw, r.centerY() + 17 * k);
            if (f > 0.01f) {
                fill.setColor(Ui.alpha(0xFFFFFFFF, f));
                c.drawRoundRect(tmp, 17 * k, 17 * k, fill);
            }
            c.drawText(allLabel, r.left + 14 * k, r.centerY() + 6 * k, small);
        }
    }

    /** The whole cringe list, over the drawer (the glass under it is the caller's). */
    void drawList(Canvas c, int ink, boolean night) {
        float pad = 28 * k, base = list.top + 50 * k;
        float cw = vhsW + 16 * k;
        tmp.set(list.left + pad, base - 21 * k, list.left + pad + cw, base + 5 * k);
        fill.setShader(null);
        fill.setColor(AMBER);
        c.drawRoundRect(tmp, 5 * k, 5 * k, fill);
        chip.setColor(AMBER_INK);
        c.drawText("VHS", list.left + pad + 8 * k, base - 2 * k, chip);
        head.setColor(night ? 0xFFFAC775 : 0xFF854F0B);
        c.drawText(cringeLabel, list.left + pad + cw + 12 * k, base, head);
        for (int i = 0; i < listCount(); i++) drawRow(c, listRects[i], i, true, listFocus[i].value, ink, night, checkFocused && listFocus[i].target > 0.5f);
    }

    private void drawPoster(Canvas c, int i) {
        float f = Ui.clamp(focus[i].value), s = 1 + 0.065f * f;
        RectF r = posterRects[i];
        tmp.set(r.centerX() - r.width() * s / 2, r.centerY() - r.height() * s / 2, r.centerX() + r.width() * s / 2, r.centerY() + r.height() * s / 2);
        Bitmap b = images.get(posters.get(i).image);
        if (b != null) {
            c.drawBitmap(b, null, tmp, photo);
        } else {
            fill.setShader(null);
            fill.setColor(0x33FFFFFF);
            c.drawRoundRect(tmp, 16 * k, 16 * k, fill);
        }
        if (f > 0.01f) {
            fill.setShader(null);
            fill.setStyle(Paint.Style.STROKE);
            fill.setStrokeWidth(3 * k);
            fill.setColor(Ui.alpha(0xEBFFFFFF, f));
            c.drawRoundRect(tmp, 16 * k * s, 16 * k * s, fill);
            fill.setStyle(Paint.Style.FILL);
        }
        title.setColor(f > 0.5f ? 0xFFFFFFFF : 0xEBFFFFFF);
        c.save();
        c.scale(s, s, tmp.left, tmp.bottom);
        c.drawText(posterTitle[i], tmp.left + 12 * k, tmp.bottom - (15 + 22 * f) * k, title);
        if (f > 0.01f) {
            why.setColor(Ui.alpha(0xFFFFFFFF, 0.78f * f));
            c.drawText(posterWhy[i], tmp.left + 12 * k, tmp.bottom - 13 * k, why);
        }
        c.restore();
    }

    private void drawRow(Canvas c, RectF r, int i, boolean inList, float focusValue, int ink, boolean night, boolean onCheck) {
        float f = Ui.clamp(focusValue);
        if (f > 0.01f || onCheck) {
            float bgAlpha = onCheck ? 0.14f : 0.18f * f;
            fill.setShader(null);
            fill.setColor(Ui.alpha(0xFFFFFFFF, bgAlpha));
            c.drawRoundRect(r, 16 * k, 16 * k, fill);
            fill.setStyle(Paint.Style.STROKE);
            fill.setStrokeWidth(k);
            fill.setColor(Ui.alpha(0xFFFFFFFF, onCheck ? 0.22f : 0.20f * f));
            c.drawRoundRect(r, 16 * k, 16 * k, fill);
            fill.setStyle(Paint.Style.FILL);
        }
        EveningPicks.Item item = cringe.get(i);
        float th = r.height() - 10 * k, tw = th * 16 / 9;
        tmp.set(r.left + 5 * k, r.top + 5 * k, r.left + 5 * k + tw, r.top + 5 * k + th);
        Bitmap b = images.get(item.image);
        if (b != null) {
            c.drawBitmap(b, null, tmp, photo);
        } else {
            fill.setColor(night ? 0xFF633806 : 0xFFFAC775);
            c.drawRoundRect(tmp, 10 * k, 10 * k, fill);
        }
        float x = tmp.right + 16 * k;
        android.text.StaticLayout w = inList ? listWhy[i] : rowWhy[i];
        float textH = title.getTextSize() * 1.25f + (w == null ? 0 : w.getHeight());
        float top = r.centerY() - textH / 2;   // title and its 1–2 lines, centered in the row
        title.setColor(f > 0.5f || onCheck ? 0xFFFFFFFF : ink);
        c.drawText(inList ? listTitle[i] : rowTitle[i], x, top + title.getTextSize(), title);
        if (w != null) {
            why.setColor(f > 0.5f || onCheck ? 0xFFFAC775 : night ? 0xCCF9C775 : 0xFF854F0B);
            c.save();
            c.translate(x, top + title.getTextSize() * 1.25f);
            w.draw(c);
            c.restore();
        }
        // Only show the circular check button on the active row (or while focused on it).
        if (f <= 0.01f && !onCheck) return;
        float d = Math.min(44 * k, r.height() - 16 * k) * (onCheck ? 1.05f : 1f);
        tmp.set(r.right - 12 * k - d, r.centerY() - d / 2, r.right - 12 * k, r.centerY() + d / 2);
        fill.setColor(onCheck ? 0xF0F5F5F7 : Ui.alpha(0xFFFFFFFF, 0.22f * f));
        c.drawOval(tmp, fill);
        small.setColor(onCheck ? 0xFF111114 : Ui.alpha(0xFFFFFFFF, Math.max(0.75f, f)));
        c.drawText(seenLabel, tmp.centerX() - seenW / 2, tmp.centerY() + 7 * k, small);
        if (onCheck) {
            String wLabel = Ui.tr("Visto", "Watched");
            float wLen = chip.measureText(wLabel), pW = wLen + 26 * k;
            tmp.set(tmp.left - 8 * k - pW, r.centerY() - 18 * k, tmp.left - 8 * k, r.centerY() + 18 * k);
            fill.setColor(0xF0F5F5F7);
            c.drawRoundRect(tmp, 18 * k, 18 * k, fill);
            chip.setColor(0xFF111114);
            c.drawText(wLabel, tmp.left + 13 * k, r.centerY() + 6 * k, chip);
        } else if (!item.playable()) {
            small.setColor(Ui.alpha(0xFFFFFFFF, 0.65f * f));
            c.drawText(tipOnly, r.right - 12 * k - d - 14 * k - tipOnlyW, r.top + 30 * k, small);
        }
    }

    // MARK: - Pictures

    private void want(String url, boolean poster) {
        if (destroyed || url == null || url.isEmpty() || posterRects[0].width() <= 0 || rowRects[0].height() <= 0) return;
        final int gen = generation;
        synchronized (images) {
            if (images.containsKey(url) || loading.contains(url)) return;
            loading.add(url);
        }
        final float scale = k;
        final int pw = Math.max(1, Math.round(posterRects[0].width() * 1.08f)), ph = Math.max(1, Math.round(posterRects[0].height() * 1.08f));
        final int th = Math.max(1, Math.round(rowRects[0].height() - 10 * k)), tw = th * 16 / 9;
        io.execute(() -> {
            Bitmap shaped = null;
            try {
                if (destroyed || gen != generation) return;
                Bitmap src = fetch(url, poster ? 900 : 1000);   // covers big enough for the taller rows
                if (src != null) {
                    shaped = poster ? poster(src, pw, ph, 16 * scale) : cover(src, tw, th, 10 * scale);
                    src.recycle();
                }
            } catch (Exception | OutOfMemoryError e) {
                AppLog.w("evening picture: " + e.getMessage());
            }
            final Bitmap done = shaped;
            main.post(() -> {
                boolean accept = !destroyed && done != null && gen == generation && keepUrls.contains(url);
                synchronized (images) {
                    loading.remove(url);
                    if (accept) images.put(url, done);
                }
                if (accept) changed.run();
                else if (done != null && !done.isRecycled()) done.recycle();
            });
        });
    }

    private static Bitmap fetch(String url, int maxSide) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (FreeMyTV)");
        try {
            if (c.getResponseCode() != 200) return null;
            byte[] data;
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0 && out.size() < 8 * 1024 * 1024; ) out.write(buf, 0, n);
                data = out.toByteArray();
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            o.inJustDecodeBounds = false;
            o.inSampleSize = 1;
            while (Math.max(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= maxSide) o.inSampleSize *= 2;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } finally {
            c.disconnect();
        }
    }

    /** A portrait poster: a poster as it is; a wide still whole over its blurred copy; darkened at the bottom for text. */
    private static Bitmap poster(Bitmap src, int w, int h, float radius) {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        Bitmap face = coverPlain(src, w, h);   // always a portrait cover: a wide still is cropped to its middle
        Canvas fc = new Canvas(face);
        Paint shade = new Paint();
        shade.setShader(new LinearGradient(0, h * 0.5f, 0, h, 0x00000000, 0xD9000000, Shader.TileMode.CLAMP));
        fc.drawRect(0, h * 0.5f, w, h, shade);
        rounded(c, face, w, h, radius);
        face.recycle();
        return out;
    }

    private static Bitmap cover(Bitmap src, int w, int h, float radius) {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Bitmap face = coverPlain(src, w, h);
        rounded(new Canvas(out), face, w, h, radius);
        face.recycle();
        return out;
    }

    private static Bitmap coverPlain(Bitmap src, int w, int h) {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        float s = Math.max(w / (float) src.getWidth(), h / (float) src.getHeight());
        float sw = src.getWidth() * s, sh = src.getHeight() * s;
        new Canvas(out).drawBitmap(src, null, new RectF((w - sw) / 2, (h - sh) / 2, (w + sw) / 2, (h + sh) / 2),
                new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    private static void rounded(Canvas c, Bitmap face, int w, int h, float radius) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new BitmapShader(face, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        c.drawRoundRect(new RectF(0, 0, w, h), radius, radius, p);
    }

    private static RectF[] rects(int n) {
        RectF[] r = new RectF[n];
        for (int i = 0; i < n; i++) r[i] = new RectF();
        return r;
    }

    private static Spring[] springs(int n) {
        Spring[] s = new Spring[n];
        for (int i = 0; i < n; i++) s[i] = new Spring(0.28f, 0.85f, 0);
        return s;
    }
}
