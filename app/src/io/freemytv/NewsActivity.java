package io.freemytv;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The News tile's feed: one story to a screen (its picture, topic, source, headline and a short retelling). Up and Down
 * go through the stories, Right asks for more like this (or takes it back), OK tells the story in detail, Back leaves.
 * A story counts as read after two seconds on screen.
 */
public class NewsActivity extends Activity {
    private static final long READ_AFTER = 2000, CACHE_MAX = 60L * 1024 * 1024;
    private static final int HOT = 0xFFFF6A4D, USEFUL = 0xFF6FD3A8;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService images = Executors.newFixedThreadPool(2);
    private News news;
    private List<NewsOrder.Story> stories;
    private int index;
    private float h, w;
    private FrameLayout root;
    private View page;
    private Bars bars;
    private TextView count, hints, note, detailsTitle, detailsText;
    private ScrollView details;
    private ReelsActivity.Sign heart, loading;
    private ObjectAnimator spin;
    private boolean waitingDetails, reading;
    private Speaker voice;
    private int readFrom, queuedTo, heard;
    private final Runnable autoRead = this::startReading;
    private static final Object CACHE_LOCK = new Object();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        h = dm.heightPixels;
        w = dm.widthPixels;
        news = News.get(this);
        stories = news.unreadOrdered();
        String start = getIntent().getStringExtra("story");
        for (int i = 0; start != null && i < stories.size(); i++) {
            if (stories.get(i).id.equals(start)) {   // from the story on top, then the rest: the end means all of them read
                List<NewsOrder.Story> from = new ArrayList<>(stories.subList(i, stories.size()));
                from.addAll(stories.subList(0, i));
                stories = from;
                break;
            }
        }

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        bars = new Bars(this);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(h * 0.004f) + 1, Gravity.TOP);
        bp.leftMargin = bp.rightMargin = Math.round(h * 0.074f);
        bp.topMargin = Math.round(h * 0.046f);
        count = text(Ui.semibold, 0.024f, 0xFFFFFFFF);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        cp.rightMargin = Math.round(h * 0.074f);
        cp.bottomMargin = Math.round(h * 0.1f);
        hints = text(Ui.medium, 0.02f, 0x80FFFFFF);
        hints.setGravity(Gravity.END);
        hints.setLineSpacing(0, 1.3f);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        hp.rightMargin = Math.round(h * 0.074f);
        hp.bottomMargin = Math.round(h * 0.074f) - Math.round(h * 0.004f);
        cp.bottomMargin = hp.bottomMargin + Math.round(h * 0.11f);

        int sign = Math.round(h * 0.2f);
        heart = new ReelsActivity.Sign(this);
        heart.setAlpha(0f);
        loading = new ReelsActivity.Sign(this);
        loading.set(ReelsActivity.Sign.LOADING);
        loading.setVisibility(View.GONE);
        spin = ObjectAnimator.ofFloat(loading, "rotation", 0f, 360f);
        spin.setDuration(900);
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.setInterpolator(new LinearInterpolator());

        details = new ScrollView(this);
        details.setBackgroundColor(0xE0000000);
        details.setVisibility(View.GONE);
        details.setFillViewport(true);
        details.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = Math.round(h * 0.1f);
        col.setPadding(pad, pad, pad, pad);
        detailsTitle = text(Ui.displaySemibold, 0.05f, Color.WHITE);
        detailsTitle.setLineSpacing(0, 1.05f);
        col.addView(detailsTitle, new LinearLayout.LayoutParams(Math.round(w * 0.6f), ViewGroup.LayoutParams.WRAP_CONTENT));
        detailsText = text(Ui.regular, 0.03f, 0xEBFFFFFF);
        detailsText.setLineSpacing(0, 1.4f);
        LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(Math.round(w * 0.6f), ViewGroup.LayoutParams.WRAP_CONTENT);
        dp.topMargin = Math.round(h * 0.035f);
        col.addView(detailsText, dp);
        details.addView(col);

        note = text(Ui.medium, 0.03f, Color.WHITE);
        note.setPadding(Math.round(h / 40), Math.round(h / 80), Math.round(h / 40), Math.round(h / 80));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xCC1E1E22);
        pill.setCornerRadius(h * 0.05f);
        note.setBackground(pill);
        note.setAlpha(0f);
        FrameLayout.LayoutParams np = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        np.topMargin = Math.round(h / 12);

        root.addView(bars, bp);
        root.addView(count, cp);
        root.addView(hints, hp);
        root.addView(details, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(heart, new FrameLayout.LayoutParams(sign, sign, Gravity.CENTER));
        root.addView(loading, new FrameLayout.LayoutParams(sign / 2, sign / 2, Gravity.CENTER));
        root.addView(note, np);
        setContentView(root);
        show(0);
        // Opened by the assistant to read the news: it says its few words and leaves first.
        if (getIntent().getBooleanExtra("read", false)) ui.postDelayed(autoRead, 3000);
    }

    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        ui.removeCallbacks(autoRead);
        if (intent.getBooleanExtra("read", false) && !reading) {
            if (details.getVisibility() == View.VISIBLE) closeDetails();
            ui.postDelayed(autoRead, 500);
        }
    }

    private TextView text(android.graphics.Typeface face, float size, int color) {
        TextView t = new TextView(this);
        t.setTypeface(face);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, h * size);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** The story at index on screen, slid in from below (dir 1), above (-1) or just there (0). */
    private void show(int dir) {
        ui.removeCallbacks(markRead);
        waitingDetails = false;
        spin.cancel();
        loading.setVisibility(View.GONE);
        shownAt = android.os.SystemClock.uptimeMillis();
        View old = page;
        page = index < stories.size() ? storyPage(stories.get(index)) : endPage();
        root.addView(page, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (old != null) {
            float d = w * 0.05f * dir;   // sideways: → is the next story, ← the one before
            page.setAlpha(0f);
            page.setTranslationX(d);
            page.animate().alpha(1f).translationX(0).setDuration(260).setInterpolator(new DecelerateInterpolator()).start();
            old.animate().alpha(0f).translationX(-d).setDuration(220).withEndAction(() -> root.removeView(old)).start();
        }
        boolean story = index < stories.size();
        bars.setVisibility(story ? View.VISIBLE : View.GONE);
        count.setVisibility(story ? View.VISIBLE : View.GONE);
        hints.setVisibility(story ? View.VISIBLE : View.GONE);
        if (story) hints.setText(hintsFor(stories.get(index)));
        count.setText((index + 1) + " / " + stories.size());
        bars.invalidate();
        if (story) {
            ui.postDelayed(markRead, READ_AFTER);
            if (index + 1 < stories.size()) prefetch(stories.get(index + 1).image);
        }
    }

    /** The keys that do something on this story (no "details" where there's nothing more to tell). */
    private String hintsFor(NewsOrder.Story s) {
        return Ui.tr("◀ ▶ notícias", "◀ ▶ stories") + (s.more ? "\n" + Ui.tr("OK — detalhes", "OK — details") : "")
                + "\n" + (s.liked ? Ui.tr("▲ tirar gosto", "▲ unlike") : Ui.tr("▲ gosto", "▲ like")) + "  "
                + (s.disliked ? Ui.tr("▼ tirar não gosto", "▼ undo dislike") : Ui.tr("▼ não gosto", "▼ dislike")) + "\n" + (reading ? Ui.tr("⏯ parar", "⏯ stop") : Ui.tr("⏯ ouvir", "⏯ listen"));
    }

    private long shownAt;

    /** Paging past a story that was on screen a moment counts as read too (not only after 2 s). */
    private void leaving() {
        if (index < stories.size() && android.os.SystemClock.uptimeMillis() - shownAt >= 600) news.markRead(stories.get(index).id);
    }

    private final Runnable markRead = () -> {
        if (index < stories.size()) news.markRead(stories.get(index).id);
    };

    private View storyPage(NewsOrder.Story s) {
        FrameLayout f = new FrameLayout(this);
        // Until (or without) a picture: the topic's own colour light. A sharp photo fills the screen; a small one is
        // its own blurred self behind, and itself as a card on the right — never stretched into a smear.
        f.addView(new Ambient(this, s.topic), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setVisibility(View.GONE);
        f.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ImageView card = new ImageView(this);
        card.setScaleType(ImageView.ScaleType.CENTER_CROP);
        card.setVisibility(View.GONE);
        card.setClipToOutline(true);
        card.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), h * 0.022f);
            }
        });
        card.setElevation(h * 0.03f);
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(1, 1, Gravity.END | Gravity.TOP);
        cardLp.rightMargin = Math.round(h * 0.074f);
        cardLp.topMargin = Math.round(h * 0.13f);
        f.addView(card, cardLp);
        load(s.image, img, card);
        View scrim = new View(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[] {0xF5000000, 0xD9000000, 0x99000000, 0x33000000, 0x00000000}));   // dark enough under the text on a white photo
        f.addView(scrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(h * 0.85f), Gravity.BOTTOM));
        View top = new View(this);   // and a little at the top, for the bars
        top.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0x73000000, 0x00000000}));
        f.addView(top, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(h * 0.16f), Gravity.TOP));

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        if (s.topic != null && !s.topic.isEmpty()) {
            TextView chip = text(Ui.semibold, 0.021f, Color.WHITE);
            chip.setText(News.topic(s.topic));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0x8C000000);
            bg.setCornerRadius(h);
            chip.setBackground(bg);
            int px = Math.round(h * 0.014f), py = Math.round(h * 0.007f);
            chip.setPadding(px, py, px, py);
            line.addView(chip);
        }
        if ("hot".equals(s.flag) || "practical".equals(s.flag)) {
            TextView flag = text(Ui.semibold, 0.021f, "hot".equals(s.flag) ? HOT : USEFUL);
            flag.setText("● " + ("hot".equals(s.flag) ? Ui.tr("em alta", "talked about") : Ui.tr("importante para a viagem", "useful for the trip")));
            line.addView(flag, margins(Math.round(h * 0.018f), 0));
        }
        TextView meta = text(Ui.medium, 0.021f, 0xB3FFFFFF);
        meta.setText(s.source + " · " + when(s.at));
        line.addView(meta, margins(Math.round(h * 0.018f), 0));
        body.addView(line);
        TextView title = text(Ui.displaySemibold, 0.058f, Color.WHITE);
        title.setText(s.title);
        title.setMaxLines(3);
        title.setLineSpacing(0, 1.05f);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.addView(title, margins(0, Math.round(h * 0.022f)));
        TextView summary = text(Ui.regular, 0.029f, 0xC7FFFFFF);
        summary.setText(s.summary);
        summary.setMaxLines(5);
        summary.setLineSpacing(0, 1.35f);
        summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.addView(summary, margins(0, Math.round(h * 0.022f)));
        if (s.credit != null) {   // a stock photo, not the story's own: its photographer, as Unsplash asks
            TextView credit = text(Ui.medium, 0.017f, 0x80FFFFFF);
            credit.setText(Ui.tr("Foto: ", "Photo: ") + s.credit);
            body.addView(credit, margins(0, Math.round(h * 0.016f)));
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.round(w * 0.6f), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        lp.leftMargin = Math.round(h * 0.074f);
        lp.bottomMargin = Math.round(h * 0.074f);
        f.addView(body, lp);
        shade(body);
        return f;
    }

    /** A soft shadow under every line of text in it: readable on a white or busy picture too. */
    private void shade(ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v instanceof ViewGroup) shade((ViewGroup) v);
            else if (v instanceof TextView && v.getBackground() == null) ((TextView) v).setShadowLayer(h * 0.008f, 0, h * 0.002f, 0xD9000000);
        }
    }

    private LinearLayout.LayoutParams margins(int left, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.leftMargin = left;
        p.topMargin = top;
        return p;
    }

    private View endPage() {
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setGravity(Gravity.CENTER);
        f.setBackgroundColor(0xFF0B0B0D);
        TextView t = text(Ui.displaySemibold, 0.05f, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setText(stories.isEmpty() ? Ui.tr("Nada novo por enquanto", "Nothing new yet") : Ui.tr("Você leu tudo", "You've read everything"));
        f.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView sub = text(Ui.regular, 0.028f, 0xB3FFFFFF);
        long next = news.nextUpdateAt();
        sub.setText(String.format(Ui.tr("Próxima atualização por volta das %s", "Next update around %s"),
                new SimpleDateFormat("HH:mm", Locale.US).format(new Date(next))));
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = Math.round(h * 0.02f);
        f.addView(sub, sp);
        return f;
    }

    private String when(long at) {
        long now = System.currentTimeMillis();
        boolean today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date(now)).equals(new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date(at)));
        return new SimpleDateFormat(today ? "HH:mm" : "d MMM, HH:mm", Ui.ru ? Ui.RU : Locale.getDefault()).format(new Date(at));
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (details.getVisibility() == View.VISIBLE) {   // the long retelling: Up and Down scroll it, Back closes it
            if (!down) return k != KeyEvent.KEYCODE_BACK || closeDetails();
            if (k == KeyEvent.KEYCODE_DPAD_DOWN) details.smoothScrollBy(0, Math.round(h * 0.3f));
            else if (k == KeyEvent.KEYCODE_DPAD_UP) details.smoothScrollBy(0, -Math.round(h * 0.3f));
            return true;
        }
        if (!down) return super.dispatchKeyEvent(e);
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_RIGHT:   // the counter and bars are on top: the stories go sideways
                ui.removeCallbacks(autoRead);
                if (index < stories.size()) {
                    boolean wasReading = reading;
                    if (wasReading) stopReading();
                    leaving();
                    index++;
                    show(1);
                    if (wasReading && index < stories.size()) startReading();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                ui.removeCallbacks(autoRead);
                if (index > 0) {
                    boolean wasReading = reading;
                    if (wasReading) stopReading();
                    leaving();
                    index--;
                    show(-1);
                    if (wasReading) startReading();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (index < stories.size() && e.getRepeatCount() == 0) like(stories.get(index));
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (index < stories.size() && e.getRepeatCount() == 0) dislike(stories.get(index));
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                ui.removeCallbacks(autoRead);
                if (e.getRepeatCount() == 0 && index < stories.size()) {
                    if (reading) stopReading();
                    else startReading();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                ui.removeCallbacks(autoRead);
                if (index < stories.size() && e.getRepeatCount() == 0 && !waitingDetails && stories.get(index).more) {
                    stopReading();
                    openDetails(stories.get(index));
                }
                return true;
            default:
                return super.dispatchKeyEvent(e);
        }
    }

    private void like(NewsOrder.Story s) {
        boolean on = news.toggleLike(s.id);
        s.liked = on;   // ▲ again takes it back, and once more likes it again: the hint says which comes next
        if (on) s.disliked = false;
        hints.setText(hintsFor(s));
        heart.set(on ? ReelsActivity.Sign.HEART : ReelsActivity.Sign.UNHEART);
        heart.animate().cancel();
        heart.setScaleX(0.6f);
        heart.setScaleY(0.6f);
        heart.setAlpha(1f);
        heart.animate().setStartDelay(0).scaleX(1.15f).scaleY(1.15f).setDuration(220).withEndAction(() ->
                heart.animate().alpha(0f).setStartDelay(350).setDuration(300).start()).start();
        say(on ? Ui.tr("Mais assim", "More like this") : Ui.tr("Gosto retirado", "Like taken back"));
    }

    /** ▼: less like this (its topic and source weigh less), or taken back. */
    private void dislike(NewsOrder.Story s) {
        boolean on = news.toggleDislike(s.id);
        s.disliked = on;
        if (on) s.liked = false;
        hints.setText(hintsFor(s));
        heart.set(ReelsActivity.Sign.UNHEART);
        heart.animate().cancel();
        heart.setScaleX(0.6f);
        heart.setScaleY(0.6f);
        heart.setAlpha(on ? 1f : 0.5f);
        heart.animate().setStartDelay(0).scaleX(1.15f).scaleY(1.15f).setDuration(220).withEndAction(() ->
                heart.animate().alpha(0f).setStartDelay(350).setDuration(300).start()).start();
        say(on ? Ui.tr("Menos disso", "Less of this") : Ui.tr("Retirado", "Dislike taken back"));
    }

    private void openDetails(NewsOrder.Story s) {
        waitingDetails = true;
        if (s.details == null) {
            loading.setVisibility(View.VISIBLE);
            spin.start();
        }
        news.details(s.id, text -> {
            if (isFinishing() || index >= stories.size() || stories.get(index) != s) return;   // moved on meanwhile
            waitingDetails = false;
            spin.cancel();
            loading.setVisibility(View.GONE);
            if (text == null) {
                say(Ui.tr("Não deu para carregar os detalhes", "Couldn't load details"));
                return;
            }
            if (text.isEmpty()) {   // the sources hold nothing more: said once, and OK goes quiet on this one
                say(Ui.tr("Não há mais detalhes", "Nothing more to add"));
                hints.setText(hintsFor(s));
                return;
            }
            detailsTitle.setText(s.title);
            detailsText.setText(text);
            details.scrollTo(0, 0);
            details.setAlpha(0f);
            details.setVisibility(View.VISIBLE);
            details.animate().alpha(1f).setDuration(200).start();
        });
    }

    private boolean closeDetails() {
        details.animate().alpha(0f).setDuration(150).withEndAction(() -> details.setVisibility(View.GONE)).start();
        return true;
    }

    private void say(String text) {
        note.setText(text);
        note.animate().cancel();
        note.setAlpha(1f);
        note.animate().alpha(0f).setStartDelay(1400).setDuration(400).withEndAction(() -> note.animate().setStartDelay(0)).start();
    }

    // MARK: - Pictures: downloaded once into the cache, decoded at screen size, off the main thread

    private static final int SHARP = 1100;   // narrower than this, a picture would be a smear across a 4K screen

    private void load(String url, ImageView full, ImageView card) {
        if (url == null) return;
        images.execute(() -> {
            Bitmap b = decode(file(url, true));
            if (b == null) return;
            boolean sharp = b.getWidth() >= SHARP;
            Bitmap blur = sharp ? null : blur(b);
            ui.post(() -> {
                if (isDestroyed()) return;
                full.setImageBitmap(sharp ? b : blur);
                fadeIn(full);
                if (sharp) return;
                full.setColorFilter(0x59000000, android.graphics.PorterDuff.Mode.SRC_ATOP);   // the blur stays in the back
                float scale = Math.min(Math.min(h * 0.5f / b.getHeight(), w * 0.36f / b.getWidth()), 1.8f);
                ViewGroup.LayoutParams lp = card.getLayoutParams();
                lp.width = Math.round(b.getWidth() * scale);
                lp.height = Math.round(b.getHeight() * scale);
                card.setLayoutParams(lp);
                card.setImageBitmap(b);
                fadeIn(card);
            });
        });
    }

    private static void fadeIn(View v) {
        v.setVisibility(View.VISIBLE);
        v.setAlpha(0f);
        v.animate().alpha(1f).setDuration(220).start();
    }

    /** A soft blur, cheaply: down to a few dozen pixels and back up, in two filtered steps. */
    private static Bitmap blur(Bitmap b) {
        int w1 = Math.max(8, b.getWidth() / 8), h1 = Math.max(8, b.getHeight() / 8);
        Bitmap a = Bitmap.createScaledBitmap(b, w1, h1, true);
        Bitmap c = Bitmap.createScaledBitmap(a, Math.max(4, w1 / 4), Math.max(4, h1 / 4), true);
        a.recycle();
        return Bitmap.createScaledBitmap(c, w1 * 2, h1 * 2, true);
    }

    private void prefetch(String url) {
        if (url != null) images.execute(() -> file(url, true));
    }

    private File file(String url, boolean fetch) {
        File dir = new File(getCacheDir(), "news-img");
        File f = new File(dir, Integer.toHexString(url.hashCode()) + "-" + url.length() + ".img");
        if (f.exists() || !fetch) return f;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File part = new File(f.getPath() + "." + Thread.currentThread().getId() + ".part");
        long total = 0;
        final long maxBytes = 10L * 1024 * 1024;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(NewsFeeds.encodeUrl(url)).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36");
            try {
                if (c.getResponseCode() != 200) return f;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while (total < maxBytes && (n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                }
            } finally {
                c.disconnect();
            }
            if (total <= 0 || !part.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                return f;
            }
            prune(dir);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
        return f;
    }

    private Bitmap decode(File f) {
        if (!f.exists()) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        o.inJustDecodeBounds = false;
        o.inSampleSize = 1;
        while (o.outWidth / (o.inSampleSize * 2) >= w && o.outHeight / (o.inSampleSize * 2) >= h) o.inSampleSize *= 2;
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    /** The cache stays under 60 MB: the oldest pictures go first. */
    private static void prune(File dir) {
        synchronized (CACHE_LOCK) {
            File[] all = dir.listFiles((d, name) -> !name.endsWith(".part"));
            if (all == null) return;
            long total = 0;
            for (File f : all) total += f.length();
            if (total <= CACHE_MAX) return;
            java.util.Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File f : all) {
                if (total <= CACHE_MAX * 3 / 4) break;
                total -= f.length();
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    // MARK: - Read aloud: the assistant's voice reads the stories one after another, and the feed turns with it

    private static final int SPOKEN = 500;
    /** How the news is read: a live radio host, not an announcer reading a list. */
    private static String hostStyle() {
        if (Ui.ru) {
            return "Ты ведущий живого радиовыпуска новостей и рассказываешь их другу, а не зачитываешь сводку. "
                    + "Говори естественно, с живой интонацией: меняй темп, делай короткие паузы между мыслями, выделяй голосом главное. "
                    + "Лёгкие и забавные новости — с улыбкой в голосе, тяжёлые — спокойнее и серьёзнее. Бодро, но без крика, пафоса и "
                    + "дикторской монотонности. Язык — как в тексте.";
        }
        return "Read like a warm, natural radio news host telling a friend what happened today: lively pacing, natural pauses, "
                + "no announcer stiffness.";
    }

    /** The host's few words before a story: where the reading starts, a new topic, the same one again, the last. */
    private String lead(int i) {
        NewsOrder.Story s = stories.get(i);
        String topic = News.topic(s.topic).toLowerCase(Ui.ru ? Ui.RU : Locale.getDefault());
        if (i == readFrom) return Ui.tr("Vamos às notícias.", "Here's what's new.");
        if (i == stories.size() - 1) return Ui.tr("E, para terminar:", "And finally:");
        String before = stories.get(i - 1).topic;
        if (before != null && before.equalsIgnoreCase(s.topic)) return Ui.tr("E mais sobre isso:", "More on that:");
        return topic.isEmpty() ? Ui.tr("Agora:", "Next:") : String.format(Ui.tr("Agora — %s.", "Now, %s."), topic);
    }

    private void startReading() {
        if (reading || index >= stories.size() || isFinishing()) return;
        reading = true;
        String voiceName = Gemini.enabled() ? Config.GEMINI_NEWS_VOICE : Config.NEWS_VOICE;
        voice = new Speaker(this, hostStyle(), voiceName);
        readFrom = index;
        queuedTo = index;
        heard = 0;
        queueAhead();
        note.animate().cancel();
        note.setText(Ui.tr("Lendo em voz alta · ⏯ parar", "Reading aloud · ⏯ stop"));
        note.setAlpha(1f);
        hints.setText(hintsFor(stories.get(index)));
        ui.postDelayed(follow, 250);
    }

    /** Two stories said ahead, never more: a story you stop before isn't paid for. */
    private void queueAhead() {
        while (queuedTo < stories.size() && queuedTo <= readFrom + heard + 1) {
            int i = queuedTo++;
            voice.say(lead(i) + " " + NewsOrder.spoken(stories.get(i), SPOKEN));
        }
    }

    private final Runnable follow = new Runnable() {
        @Override public void run() {
            if (!reading) return;
            int p = voice.played();
            if (p > heard) {
                heard = p;
                int next = readFrom + heard;
                if (next >= stories.size()) {   // all read: the end screen, and quiet
                    stopReading();
                    index = stories.size();
                    show(1);
                    return;
                }
                index = next;
                show(1);
                queueAhead();
            }
            ui.postDelayed(this, 250);
        }
    };

    private void stopReading() {
        if (!reading) return;
        reading = false;
        ui.removeCallbacks(follow);
        Speaker v = voice;
        voice = null;
        if (v != null) new Thread(v::release, "news-voice-stop").start();
        note.animate().alpha(0f).setDuration(200).start();
        if (index < stories.size()) hints.setText(hintsFor(stories.get(index)));
    }

    @Override protected void onPause() {
        super.onPause();
        ui.removeCallbacks(autoRead);
        leaving();
        stopReading();   // another app in front, or the TV asleep: the voice stops with the screen
    }

    @Override protected void onDestroy() {
        spin.cancel();
        ui.removeCallbacksAndMessages(null);
        images.shutdownNow();
        super.onDestroy();
    }

    /** A story with no picture: its topic's colour, lit softly from a corner (each topic its own hue). */
    private static final class Ambient extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final float hue;
        private android.graphics.Shader a, b;

        Ambient(android.content.Context c, String topic) {
            super(c);
            hue = ((topic == null ? 0 : topic.toLowerCase(Locale.ROOT).hashCode()) & 0xFFFF) % 360;
        }

        private static int hsv(float hue, float s, float v, int alpha) {
            return Color.HSVToColor(alpha, new float[] {(hue + 360) % 360, s, v});
        }

        @Override protected void onSizeChanged(int width, int height, int ow, int oh) {
            a = new android.graphics.RadialGradient(width * 0.78f, height * 0.12f, width * 0.75f,
                    hsv(hue, 0.75f, 0.62f, 0xD9), hsv(hue, 0.75f, 0.62f, 0), android.graphics.Shader.TileMode.CLAMP);
            b = new android.graphics.RadialGradient(width * 0.12f, height * 1.05f, width * 0.65f,
                    hsv(hue + 40, 0.65f, 0.45f, 0xB3), hsv(hue + 40, 0.65f, 0.45f, 0), android.graphics.Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(hsv(hue, 0.55f, 0.12f, 0xFF));
            p.setShader(a);
            c.drawRect(0, 0, getWidth(), getHeight(), p);
            p.setShader(b);
            c.drawRect(0, 0, getWidth(), getHeight(), p);
        }
    }

    /** The thin bars along the top: one for each story, the ones behind filled. */
    private final class Bars extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Bars(android.content.Context c) {
            super(c);
        }

        @Override protected void onDraw(Canvas c) {
            int n = stories.size();
            if (n == 0) return;
            float gap = Math.min(h * 0.006f, getWidth() / (float) n * 0.3f), seg = (getWidth() - gap * (n - 1)) / n, r = getHeight() / 2f;
            for (int i = 0; i < n; i++) {
                p.setColor(i < index ? 0xBFFFFFFF : i == index ? 0xFFFFFFFF : 0x47FFFFFF);
                float x = i * (seg + gap);
                c.drawRoundRect(x, 0, x + seg, getHeight(), r, r, p);
            }
        }
    }
}
