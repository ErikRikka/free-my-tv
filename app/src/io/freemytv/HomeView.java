package io.freemytv;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.media.tv.TvInputManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The home screen, styled after the Apple TV app with the macOS 27 glass:
 *  - at the top left, the "For You" title and the tabs (Explore, Movies, Shows); at the top right, icon-only glass
 *    buttons (Live TV, HDMI Inputs, Settings), with the focused one's name below it, and the small crypto quotes
 *    (logo + price) at the right end of the tab row;
 *  - three cards with the titles recommended for right now in the selected tab (Recs, from TMDB); the background is
 *    the first card's photo, heavily blurred and almost white (Backdrop); without one, a light gradient;
 *  - at the bottom, the glass shelf with the apps (icons in each brand's color, like the tvOS Dock; the focused one
 *    grows);
 *  - ↓ on the shelf: everything moves up and the bottom drawer appears (inputs, shortcuts, weather for the next hours
 *    and quotes with the 24 h change); the background lightens (darkens at night). ↑ or Back closes it;
 *  - from sunset to sunrise, a night look: dark background, smoked glass and white text.
 * Measurements are in a 1920×1080 space (k = width / 1920). The screen is split into layers so the TV's weak GPU only
 * redraws what changed.
 */
final class HomeView extends ViewGroup implements Choreographer.FrameCallback, HomeData.Listener, Recs.Listener, News.Listener, Spotify.Listener,
        Evening.Listener {
    // tvOS grid (Human Interface Guidelines): content inside the safe area, 80 px from the sides and 60 from top and
    // bottom; 40 px between items; 7 columns of 217 px (the apps). The shelf glass extends 36 px past the tiles (the
    // same padding on all four sides) and the tile corners are concentric with it (glass radius = radius + padding).
    private static final float MARGIN = 80, CONTENT_R = 1840;
    // Shelf: tiles with corners concentric with the glass (glass radius = tile radius + padding).
    // Shelf like the tvOS 27 Dock: 5:3 icons (210 × 126) in each brand's color, 48 apart, and the glass bar hugging
    // them with 40 of padding (the focused icon grows 20% without touching its edge).
    private static final float SHELF_PAD = 20, TILE_GAP = 40;
    private static final float TILE_RADIUS = 22, TILE_MAX_W = 270;
    // Tile focus (Apple TV style): it grows from the center and its shadow drops (it "rises" toward the viewer).
    private static final float FOCUS_GROW = 0.09f;
    // Corner capsule: height and top offset of the unified top-right status module.
    private static final float CAPSULE_TOP = 48, CAPSULE_H = 62, BUTTON = 46;
    // Bottom drawer (measured with it open; everything moves up by SHIFT).
    private static final float SHIFT = 560, ROW_TOP = 540, CARDS_TOP = 708, CARDS_H = 300;
    // "All Apps" sheet.
    private static final int COLUMNS = 5, VISIBLE_ROWS = 3;
    private static final float GRID_W = 300, GRID_H = 169, GRID_GAP = 40, GRID_ROW = 239, GRID_TOP = 196, GRID_RADIUS = 22;
    private static final int SMOKE = 0xFF111113, INK = 0xFF1C1C1E, WHITE = 0xFFF5F5F7;
    private static final int UP_COLOR = 0xFF30D158, DOWN_COLOR = 0xFFFF453A;
    private static final long TOAST_MS = 6000, FADE_MS = 800;
    /** Blur radii of the shadow and shadowDeep paints (Shadows needs them to draw the same blur on older TVs). */
    private static final float SHADOW_BLUR = 26, DEEP_BLUR = 30;
    private static final int SKY = 0, HERO = 1, STATUS = 2, PLATTER = 3, TILES = 4, DRAWER = 5, SHEET = 6, TOAST = 7;
    private static final int Z_SHELF = 2;
    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor();
    // Light design (the L_ constants): tab bar, cards and shelf.
    private static final float L_TABBAR_TOP = 158, L_TABBAR_H = 68;
    private static final float L_PLATTER_TOP = 854, L_TILE_H = 126;
    private static final float L_DATE_BASE = 330, L_CLOCK_BASE = 540, L_WEATHER_BASE = 626, L_QUOTES_BASE = 694;
    private static final int L_INK = 0xFF1D1D1F, L_DIM = 0xFF6E6E73, L_FAINT = 0xFF8E8E93;
    private static final int Z_TOP = 4, Z_CARDS = 5, Z_EVENING = 6;

    private final Activity activity;
    private final Scene scene = new Scene();
    private final HomeData data;
    private final Recs recs;
    private final Click click;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SharedPreferences ui;
    private final TvInputManager tvInputs;
    private final Spoken spoken = new Spoken(this, new Spoken.Source() {
        @Override public void items(List<Integer> out) { a11yItems(out); }
        @Override public String text(int id) { return a11yText(id); }
        @Override public boolean bounds(int id, Rect out) { return a11yBounds(id, out); }
        @Override public int focused() { return a11yFocused(); }
        @Override public void focus(int id) { a11yFocus(id); }
        @Override public void click(int id) { activate(); }
        @Override public boolean clickable(int id) { return (id - 1) / 1000 != WIDGETS; }
    });
    private final RectF a11yRect = new RectF();
    private final Layer sky, heroLayer, status, platter, tiles, drawerLayer, sheetLayer, toastLayer;
    private int zone = Z_SHELF;

    // Night look (like Apple's "Automatic" appearance): darker from sunset to sunrise, with a 2 s transition.
    private static final long NIGHT_MS = 2000;
    private boolean nightTarget;
    private float night, nightFrom;     // 0 = day, 1 = night
    private long nightAt;
    private final int[] glassNight = new int[Backdrop.GW * Backdrop.GH], frostNight = new int[Backdrop.FW * Backdrop.FH];
    private final int[] neutralGlassPx = new int[Backdrop.GW * Backdrop.GH], neutralFrostPx = new int[Backdrop.FW * Backdrop.FH];
    private boolean nightPair;          // the glass holds both photos (day and night), blended by `night`
    private Shader nightGradient;

    // At the top: icon-only buttons (3 to 6); the active feed card
    private int topIndex = 3, cardIndex;
    private int widgetIndex;    // with TalkBack on, the drawer's weather (0) or quotes (1) card can take the focus
    private List<Recs.Pick> cards = new ArrayList<>();
    private static final int TOP_COUNT = 7;   // slots 0..2 unused, 3..6 corner buttons
    // tvOS 17 home: the pick's title, meta and "Watch" at the top left over the photo; a glass capsule at the top right
    // (time, weather, buttons) with the next hours below it.
    private static final float H_EYEBROW_TOP = 156, H_EYEBROW_H = 34;
    private static final float H_TITLE_BASE = 274, H_PILL_H = 64;
    private static final float H_PLOT_TOP = 314, H_PLOT_W = 820;
    private static final float H_PANEL_H = 76;
    private Paint hTitle, hEyebrow, hPill, hClock;
    private TextPaint hTitleLayoutPaint;
    private float pillCap, pillX;   // cap and x-height of the "Watch" text, to center it by eye
    private TextPaint hPlot;
    private StaticLayout heroPlot, heroTitle2;
    private float heroShift;    // a two-line title moves everything below it down by one line
    private String heroKey = "", heroTitleText = "", heroMetaText = "", heroEyebrowText = "", heroPillText = "";
    private LinearGradient dockRimShader;
    private float dockRimTop = -1, dockRimBottom = -1;
    private Recs.Pick heroPick;
    private String heroLanguage, heroPickMeta;
    private final RectF topCapsule = new RectF(), panelRect = new RectF(), pillRect = new RectF(), refreshRect = new RectF();
    private boolean onRefresh;   // the news hero: "Refresh" focused, next to "Read"
    private boolean waitingRefresh;   // a "Refresh" pressed: its result shown when it ends
    private final Spring[] topFocus = new Spring[TOP_COUNT];
    private final RectF[] topRects = new RectF[TOP_COUNT];
    private String feedKey;
    private long shownAt;       // when the shown pick appeared
    private long lastKeyAt = SystemClock.uptimeMillis();
    private Ambient ambient;
    /** Like a screensaver: after 30 s without a key, the shown app's picks move on by themselves every 10 s, round. */
    private static final long FIREPLACE_AFTER = 5 * 60_000L;
    private final Runnable slideshow = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long now = SystemClock.uptimeMillis();
            if (Prefs.fireplace() && now - lastKeyAt >= FIREPLACE_AFTER) ambient.start();   // 5 min without a key: a quiet fireplace
            // ...for 20 minutes: then no one is looking, and each new pick is a download and a decode (the pictures go on).
            // The VPN's and Reels' pictures change on their own every 8 s while the tile is focused, without end.
            // (the news a little slower: there's a summary to read)
            boolean pictures = Recs.MEMES.equals(feedKey) || Recs.NATURE.equals(feedKey), news = News.SHELF_ID.equals(feedKey);
            if ((pictures || news ? now - lastKeyAt >= 3000 && now - shownAt >= (news ? 12_000 : 8000)
                    : now - lastKeyAt >= 30_000 && now - lastKeyAt < 20 * 60_000L && now - shownAt >= 10_000) && cards.size() > 1
                    && !sheetOpen && !drawerOpen) {
                cardIndex = (cardIndex + 1) % cards.size();
                showCurrentPick();
                wake();
            }
            handler.postDelayed(this, 1000);
        }
    };
    private final Map<String, String> feedShown = new HashMap<>();   // per app: the pick you were on, to come back to it
    // Weather for the next hours, in the title row; Spotify's "now playing" on the tab row; VPN state for the VPN tile.
    private String headerNow = "";
    private final String[] headerHour = new String[4], headerHourTemp = new String[4], headerHourSymbol = new String[4];
    private final float[] headerHourW = new float[4];
    private int headerHours;
    private long headerAt = -1;
    private int headerPrefs = -1;
    private Paint hHourLabel, hHourTemp, npPaint;
    private Spotify spotify;
    private String npText = "";
    private Bitmap npArt;
    private final RectF npRect = new RectF();
    private volatile boolean vpnOn;
    private ConnectivityManager.NetworkCallback vpnCallback;
    private final Spring[] cardFocus = new Spring[3];
    private final RectF[] cardRects = new RectF[3];
    private final List<HomeApps.Item> lightButtons = new ArrayList<>();
    private Paint lQuote, lTip, lDate, lClock, lWeather, lClockQuote, staleQuote;
    private Shader lightGradient;

    // Shelf
    private List<HomeApps.Item> shelf = new ArrayList<>();
    private Spring[] tileFocus = new Spring[0];
    private RectF[] tileRects = new RectF[0];
    private final Map<String, Bitmap> crispLogos = new HashMap<>();   // logos already sized for the focused tile
    /** Each app's tile like its Apple TV icon: brand colors (top, bottom) and logo (0 = as is, 1 = white, 2 = dark). */
    private static final Map<String, int[]> TILE_STYLE = new HashMap<>();
    static {
        TILE_STYLE.put("netflix", new int[] {0xFF0A0A0A, 0xFF000000, 0});
        TILE_STYLE.put("youtube", new int[] {0xFF1C1C1E, 0xFF09090A, 0});
        TILE_STYLE.put("globoplay", new int[] {0xFFFF8A1F, 0xFFFF2D5A, 1});
        TILE_STYLE.put("prime", new int[] {0xFF2AA8FF, 0xFF0A68D4, 1});
        TILE_STYLE.put("disney", new int[] {0xFF173584, 0xFF08143F, 0});
        TILE_STYLE.put("max", new int[] {0xFF5C30E8, 0xFF221684, 0});
        TILE_STYLE.put("appletv", new int[] {0xFF1C1C1E, 0xFF000000, 0});
        TILE_STYLE.put("kinowatch", new int[] {0xFF27C1F1, 0xFF0B87C9, 1});
        TILE_STYLE.put("kinopoisk", new int[] {0xFFFF7A1F, 0xFFEE4D00, 1});
        TILE_STYLE.put("redshield", new int[] {0xFF5B4FA6, 0xFF372D74, 1});
        TILE_STYLE.put("reels", new int[] {0xFFC1358F, 0xFFF5683D, 2});   // the white glyph on Instagram's colors (logos/reels-dark.png)
        TILE_STYLE.put("news", new int[] {0xFF3B8BFF, 0xFF1D5BE0, 2});
    }
    private final android.graphics.PorterDuffColorFilter whiteLogo =
            new android.graphics.PorterDuffColorFilter(0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
    private final RectF platterRect = new RectF();
    private int shelfIndex;

    // Moving apps on the shelf (as on Apple TV): hold OK on a tile, then ← → move it, OK drops it, Back cancels. The
    // lifted tile wiggles; the others slide to their new places (each slot's x offset is a spring that returns to 0).
    private static final long HOLD_MS = 500, WIGGLE_MS = 300;
    private static final float LIFT_GROW = 0.08f, WIGGLE_DEG = 1.5f;
    private boolean reordering, reorderAnim, okHeld, holdArmed;
    private int liftIndex = -1;
    private long reorderAt;
    private float wiggle;
    private Spring[] tileSlide = new Spring[0];
    private final Spring moveLift = new Spring(0.3f, 0.72f, 0);
    private List<HomeApps.Item> reorderOrigin;
    private final Runnable holdStart = () -> {
        if (!this.okDown || !this.holdArmed) return;
        if (zone == Z_CARDS) toggleLike();
        else startReorder();
    };

    // Background
    private long bgFadeAt;
    private Backdrop bgFrom, bgTo;     // null = gradient (no photo)
    private final int[] frostMix = new int[Backdrop.FW * Backdrop.FH];

    // Bottom drawer
    private final RectF weatherCard = new RectF(), quotesCard = new RectF();
    // Tonight's picks, in the weather card's place: focus 0–7 posters, 8–12 the cringe shelf's rows, 13 "All N tips"
    private final EveningShelf evening = new EveningShelf(() -> {
        drawerDirty = true;
        wake();
    });
    private int eveningIndex, listIndex;
    private boolean eveningList;   // the whole cringe list over the drawer
    private final RectF tmpEvening = new RectF(), tmpList = new RectF();
    private float drawerShift = SHIFT;   // how far the home screen rises for the drawer: more with both weather and picks
    private final Spring drawer = new Spring(0.46f, 0.92f, 0);
    private boolean drawerOpen;

    // "All Apps" sheet
    private List<HomeApps.Item> others = new ArrayList<>();
    private Spring[] gridFocus = new Spring[0];
    private String[] gridLabels;
    private final Spring sheet = new Spring(0.38f, 0.9f, 0);
    private final Spring scroll = new Spring(0.34f, 1f, 0);
    private final RectF focusedCell = new RectF();
    private boolean sheetOpen;
    private int gridIndex;

    // Toasts
    private final ArrayDeque<String> toasts = new ArrayDeque<>();
    private StaticLayout toast;
    private long toastAt;
    private final Runnable toastWake = this::wakeToast;

    private void wakeToast() {
        toastLayer.invalidate();
        wake();
    }

    // Frames
    private boolean running, destroyed, tilesDirty, statusDirty, heroDirty, drawerDirty, gridDirty, motionDirty = true;
    private boolean drawerWasMoving, sheetWasMoving, idle;
    private long lastNanos;
    private int w, h;
    private float k = 1;
    private String clockText = "", dateText = "", weatherLine = "";
    private long weatherLineAt = -1;
    private int weatherLinePrefs = -1;
    private String weatherLineLanguage = "";
    private long clockMinute = -1;
    private boolean okDown, backDown;

    private Paint cardTitle, cardText, cardDim, cardDimRight, bigTemp, hourPaint, hourTemp;
    private Paint pricePaint, changePaint, sheetTitle;
    private TextPaint gridLabel, toastPaint;
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowSoft = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowDeep = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Shadows shadows = new Shadows();
    private final LruCache<Bitmap, BitmapShader> imageShaders = new LruCache<>(32);
    private final Matrix imageMatrix = new Matrix();
    private final Paint imageFill = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint unreadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chevronPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String unreadText = "";
    private int unreadShown = -1;
    private Paint pagerCount;
    private String pagerText = "";
    private int pagerAt = -1, pagerOf = -1;
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint veil = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tileFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final RectF tmp = new RectF(), cell = new RectF(), screen = new RectF();
    private final TextPaint fitPaint = new TextPaint();
    private final RectF gridCell = new RectF();
    private LinearGradient[] tileShaders = new LinearGradient[0];
    private LinearGradient tileGlow, cardSheen;
    private float tileShaderH, cardSheenH;
    private android.graphics.ColorFilter veilFilter;
    private float veilAmount = -1;
    private int veilColor;
    private final float[] veilMatrix = new float[20];
    private HomeData.Weather textWeather;
    private long textPricesAt = -1, textMinute = -1;
    private int textPrefs = -1;
    private String textLanguage;
    private String weatherTitle, nowTemp, highLow, sunriseText, sunsetText, staleText;
    private final String[] hourText = new String[6], hourTempText = new String[6];
    private final String[] priceText = new String[HomeData.COINS.length], changeText = new String[HomeData.COINS.length];

    /** One layer of the screen. It draws in full-screen coordinates: the glass needs each pixel's real position. */
    private final class Layer extends View {
        private final int kind;

        Layer(Context c, int kind) {
            super(c);
            this.kind = kind;
        }

        @Override protected void onDraw(Canvas c) {
            if (hTitle == null) return;
            c.translate(-getLeft(), -getTop());
            // The layer may be shifted (bottom drawer): the glass reads the background from where it really is. The
            // drawer and the top buttons are always drawn as if resting in place (they are only visible there and are
            // not redrawn while they move).
            scene.setOffset(0, kind == DRAWER || kind == STATUS ? 0 : getTranslationY());
            switch (kind) {
                case SKY: drawSky(c); break;
                case HERO: drawLightTop(c); break;
                case STATUS: drawLightButtons(c); break;
                case PLATTER: drawPlatter(c); break;
                case TILES: drawTiles(c); break;
                case DRAWER: drawDrawer(c); break;
                case SHEET: drawSheet(c); break;
                default: drawToast(c); break;
            }
            scene.setOffset(0, 0);
        }
    }

    private final Runnable reloadSoon = this::reload;

    private final TvInputManager.TvInputCallback inputCallback = new TvInputManager.TvInputCallback() {
        @Override public void onInputStateChanged(String inputId, int state) { reloadSoon(); }
        @Override public void onInputAdded(String inputId) { reloadSoon(); }
        @Override public void onInputRemoved(String inputId) { reloadSoon(); }
    };

    private void reloadSoon() {
        handler.removeCallbacks(reloadSoon);
        handler.postDelayed(reloadSoon, 500);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            wake();
            data.refreshIfStale();
            recs.refreshIfStale();
            if (Prefs.news()) News.get(getContext()).refreshIfStale();
            Evening.get(getContext()).refreshIfDue();
            evening.dateChanged();
            checkNotices();
            updatePalette();
            checkNight(true);
            updatePicks();      // three new ones every hour
            int left = SleepTimer.left(getContext());
            String sleep = sleepLabel(left);   // "Sleep in N min" counts down, and ends
            if (left > 0 || (sleepButton() != null && !sleep.equals(sleepButton().label))) {
                makeLightButtons();
                statusDirty = true;
                wake();
            }
            handler.postDelayed(this, 15_000);
        }
    };

    HomeView(Activity a) {
        super(a);
        activity = a;
        data = HomeData.get(a);
        recs = Recs.get(a);
        click = new Click(a);
        ambient = new Ambient(a);
        ui = a.getSharedPreferences("home-ui", Context.MODE_PRIVATE);
        tvInputs = (TvInputManager) a.getSystemService(Context.TV_INPUT_SERVICE);
        setFocusable(true);
        sky = new Layer(a, SKY);
        heroLayer = new Layer(a, HERO);
        status = new Layer(a, STATUS);
        platter = new Layer(a, PLATTER);
        tiles = new Layer(a, TILES);
        drawerLayer = new Layer(a, DRAWER);
        sheetLayer = new Layer(a, SHEET);
        toastLayer = new Layer(a, TOAST);
        // Hardware layers on the GPU: only the one that changed is redrawn; moving, fading and scaling stay cheap.
        // Not on Android 9 to 11: on older GPUs (a Mi Box 3's Mali-450) redrawing and compositing a big layer on every
        // frame cost more than drawing straight to the screen (measured: focus on the picks 33 → 12 ms a frame, the
        // drawer 19 → 17 ms).
        for (View v : new View[] {heroLayer, status, platter, tiles, drawerLayer, sheetLayer}) v.setLayerType(Ui.LEGACY ? LAYER_TYPE_NONE : LAYER_TYPE_HARDWARE, null);
        for (View v : new View[] {sky, heroLayer, status, platter, tiles, drawerLayer, sheetLayer, toastLayer}) {
            v.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);   // TalkBack reads the items (Spoken)
            addView(v);
        }
        setContentDescription("Socks OS");
        drawerLayer.setVisibility(INVISIBLE);
        for (int i = 0; i < TOP_COUNT; i++) {
            topFocus[i] = new Spring(0.26f, 0.85f, 0);
            topRects[i] = new RectF();
        }
        for (int i = 0; i < 3; i++) {
            cardFocus[i] = new Spring(0.32f, 0.78f, 0);
            cardRects[i] = new RectF();
        }
        makeLightButtons();
        recs.setLight(true);
        recs.enableFeeds();
        checkNight(false);
        sheetLayer.setVisibility(INVISIBLE);
        scene.setMotion(0.6f, 0f);
        updatePalette();
        // First time: right away (a cold start opens with the apps already there); missing logos come from reload().
        setShelf(HomeApps.shelf(a, false));
        layoutDrawer();
    }

    // MARK: - Lifecycle (called by HomeActivity)

    void resume() {
        if (running) return;
        running = true;
        checkNight(false);
        lastNanos = 0;
        data.addListener(this);
        recs.addListener(this);
        News.get(getContext()).addListener(this);
        Evening.get(getContext()).addListener(this);
        onEvening();
        loadDrawerBg();
        data.refreshIfStale();
        recs.refreshIfStale();
        if (Prefs.news()) News.get(getContext()).refreshIfStale();
        Evening.get(getContext()).refreshIfDue();
        if (tvInputs != null) tvInputs.registerCallback(inputCallback, handler);
        if (spotify == null) spotify = new Spotify(this);
        spotify.start();
        watchVpn(true);
        handler.postDelayed(tick, 15_000);
        lastKeyAt = SystemClock.uptimeMillis();
        handler.removeCallbacks(slideshow);
        handler.postDelayed(slideshow, 1000);
        checkNotices();
        reload();
        updatePalette();
        updatePicks();
        if (sheetOpen) closeSheet();
        sheet.snap(sheet.target);
        motionDirty = true;
        invalidateAll();
        idle = false;
        Choreographer.getInstance().postFrameCallback(this);
        spoken.readAgain();
    }

    void pause() {
        if (!running) return;
        running = false;
        cancelReorder(true);
        handler.removeCallbacks(holdStart);
        okDown = backDown = false;
        okHeld = holdArmed = false;
        Choreographer.getInstance().removeFrameCallback(this);
        handler.removeCallbacks(tick);
        handler.removeCallbacks(slideshow);
        ambient.stop();
        handler.removeCallbacks(reloadSoon);
        data.removeListener(this);
        recs.removeListener(this);
        News.get(getContext()).removeListener(this);
        Evening.get(getContext()).removeListener(this);
        if (tvInputs != null) tvInputs.unregisterCallback(inputCallback);
        if (spotify != null) spotify.stop();
        watchVpn(false);
    }

    @Override public void onSpotify() {
        String text = spotify.playing ? spotify.title + (spotify.artist.isEmpty() ? "" : " — " + spotify.artist) : "";
        if (npPaint != null && !text.isEmpty()) {
            fitPaint.set(npPaint);
            text = TextUtils.ellipsize(text, fitPaint, 640 * k, TextUtils.TruncateAt.END).toString();
        }
        npText = text;
        npArt = spotify.playing ? spotify.art : null;
        heroKey = "";
        heroDirty = true;
        wake();
    }

    /** Any VPN up (Red Shield VPN and the like): a green dot on that app's tile. */
    private void watchVpn(boolean on) {
        ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        try {
            if (!on) {
                if (vpnCallback != null) cm.unregisterNetworkCallback(vpnCallback);
                vpnCallback = null;
                return;
            }
            if (vpnCallback != null) return;
            vpnOn = false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) vpnOn = true;
            }
            vpnCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { vpnChanged(true); }
                @Override public void onLost(Network n) { vpnChanged(false); }
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), vpnCallback, handler);
        } catch (RuntimeException e) {
            AppLog.w("vpn watch: " + e.getMessage());
        }
    }

    private void vpnChanged(boolean on) {
        if (vpnOn == on) return;
        vpnOn = on;
        tilesDirty = true;
        wake();
    }

    void trim() {
        shadows.trim();
        evening.trim();
        crispLogos.clear();
        imageShaders.evictAll();
    }

    void destroy() {
        destroyed = true;
        pause();
        handler.removeCallbacksAndMessages(null);
        if (spotify != null) {
            spotify.destroy();
            spotify = null;
        }
        evening.destroy();
        ambient.release();
        click.release();
        trim();
        if (drawerBg != null) {
            if (!drawerBg.isRecycled()) drawerBg.recycle();
            drawerBg = null;
        }
    }

    /** Starting state (Home pressed while the home screen is showing): first app focused, drawer and sheet closed. */
    void reset(boolean animated) {
        wake();
        cancelReorder(!animated);
        evening.checkFocused = false;
        eveningList = false;
        zone = Z_SHELF;
        shelfIndex = 0;
        sheetOpen = false;
        drawerOpen = false;
        if (animated) {
            sheet.target = 0;
            drawer.target = 0;
        } else {
            sheet.snap(0);
            drawer.snap(0);
        }
        retarget(!animated);
        motionDirty = true;
    }

    /** The corner buttons, with their names in the current language: all apps, sleep timer, home and TV settings. */
    private void makeLightButtons() {
        lightButtons.clear();
        lightButtons.add(HomeApps.action(HomeApps.ALL_APPS, "all", Ui.tr("Todos os Apps", "All Apps"), "apps"));
        lightButtons.add(HomeApps.action(HomeApps.SLEEP, "sleep", sleepLabel(SleepTimer.left(getContext())), "timer"));
        lightButtons.add(HomeApps.action(HomeApps.SETTINGS, "settings", Ui.tr("Configurações", "Settings"), "settings"));
        lightButtons.add(HomeApps.action(HomeApps.ANDROID_SETTINGS, "tv-settings", Ui.tr("Ajustes da TV", "TV Settings"), "tv_settings"));
    }

    private HomeApps.Item sleepButton() {
        for (HomeApps.Item it : lightButtons) if (it.kind == HomeApps.SLEEP) return it;
        return null;
    }

    private static String sleepLabel(int minutes) {
        return minutes == 0 ? Ui.tr("Timer desligado", "Sleep timer off")
                : Ui.tr("Desligar em ", "Sleep in ") + minutes + Ui.tr(" min", " min");
    }

    @Override public void onData() {
        wake();
        updatePalette();
        checkNight(true);
        heroDirty = statusDirty = drawerDirty = true;
        platter.invalidate();
    }

    @Override public void onRecs() {
        wake();
        updatePicks();
    }

    /** Tonight's picks arrived (or the screen came back): the drawer shows them in the weather card's place. */
    @Override public void onEvening() {
        Evening e = Evening.get(getContext());
        evening.setPicks(e.enabled() ? e.posters() : new ArrayList<>(), e.enabled() ? e.cringe() : new ArrayList<>(), e.builtAt());
        if (!evening.visible() && zone == Z_EVENING) {
            zone = WIDGETS;
            eveningList = false;
        }
        if (evening.rowCount() == 0) evening.checkFocused = false;
        // fewer picks than before: the focus stays on something that's there
        int row0 = EveningShelf.ROW0, all = EveningShelf.ALL;
        if (eveningIndex < row0 && eveningIndex >= evening.posterCount()) eveningIndex = evening.posterCount() > 0 ? evening.posterCount() - 1 : row0;
        if (eveningIndex >= row0 && eveningIndex < all && eveningIndex >= row0 + evening.rowCount()) eveningIndex = row0 + Math.max(0, evening.rowCount() - 1);
        if (eveningIndex == all && !evening.hasAll()) eveningIndex = row0 + Math.max(0, evening.rowCount() - 1);
        listIndex = Math.max(0, Math.min(listIndex, evening.listCount() - 1));
        if (eveningList && evening.listCount() == 0) eveningList = false;
        retarget(false);
        layoutDrawer();
        wake();
    }

    private boolean eveningShown() {
        return evening.visible();
    }

    /** OK on a pick: its title in KINO.WATCH or YouTube; a tip that wasn't found anywhere only says so. */
    private void playEvening(EveningPicks.Item p) {
        if (p == null) return;
        if (!p.playable()) {
            showToast(Ui.tr("Só uma dica: procure ", "Only a tip: look for ") + "«" + p.title + "»");
            return;
        }
        click.open();
        String pkg = "kinowatch".equals(p.app) ? Recs.KINOWATCH : Recs.YOUTUBE;
        try {
            activity.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(p.link))
                    .setPackage(pkg).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            AppLog.w("couldn't open " + p.link + ": " + e.getMessage());
            showToast(Ui.tr("Não abriu.", "Couldn't open it."));
        }
    }

    /** New stories, or one read: the count on the tile and, with the tile focused, the stories on top. */
    @Override public void onNews() {
        News news = News.get(getContext());
        if (waitingRefresh && !news.busy()) {   // the end of a "Refresh": what it found
            waitingRefresh = false;
            int n = news.lastAdded();
            showToast(n < 0 ? Ui.tr("Não consegui atualizar as notícias.", "Couldn't refresh the news.")
                    : n == 0 ? Ui.tr("Nada de novo por agora.", "Nothing new for now.")
                    : Ui.tr("Notícias novas: ", "New stories: ") + n);
        }
        syncFeed();
        if (News.SHELF_ID.equals(feedKey)) updateCards();
        tilesDirty = true;
        wake();
    }

    private void invalidateAll() {
        for (View v : new View[] {sky, heroLayer, status, platter, tiles, drawerLayer}) v.invalidate();
    }

    // MARK: - Size and layers

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        float kk = width / 1920f;
        measure(sky, width, height);
        measure(heroLayer, width, Math.round(790 * kk));
        measure(status, Math.round(1160 * kk), Math.round(330 * kk));   // room for the hours panel's shadow
        // Sized to what they draw (the glass and its shadow; the grown tiles and their shadows): smaller layers are
        // cheaper for the GPU to composite on every frame of the drawer animation.
        measure(platter, width, Math.round(320 * kk));
        measure(tiles, width, Math.round(270 * kk));
        measure(drawerLayer, width, Math.round(830 * kk));   // from 250: room for the weather above the picks
        measure(sheetLayer, width, height);
        measure(toastLayer, Math.round(1000 * kk), Math.round(220 * kk));
        setMeasuredDimension(width, height);
    }

    private static void measure(View v, int width, int height) {
        v.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = r - l, height = b - t;
        float kk = width / 1920f;
        sky.layout(0, 0, width, height);
        place(heroLayer, 0, 0);
        place(status, width - status.getMeasuredWidth(), 0);
        place(platter, 0, Math.round(790 * kk));
        place(tiles, 0, Math.round(810 * kk));
        platter.setPivotX(width / 2f);
        platter.setPivotY((L_PLATTER_TOP - 790) * kk);
        tiles.setPivotX(width / 2f);
        tiles.setPivotY((L_PLATTER_TOP - 810) * kk);
        place(drawerLayer, 0, Math.round(250 * kk));
        sheetLayer.layout(0, 0, width, height);
        sheetLayer.setPivotX(width / 2f);
        sheetLayer.setPivotY(height / 2f);
        place(toastLayer, (width - toastLayer.getMeasuredWidth()) / 2, 0);
    }

    private static void place(View v, int x, int y) {
        v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        w = width;
        h = height;
        k = w / 1920f;
        screen.set(0, 0, w, h);
        scene.setSize(w, h);
        makePaints();
        gridLabels = null;
        clockMinute = -1;
        updateClock();
        layoutShelf();
        layoutDrawer();
        layoutLight();
        updatePicks();
        motionDirty = true;
        wake();
    }

    private void makePaints() {
        lQuote = Ui.numbers(Ui.regular, 21 * k, L_FAINT);
        lTip = Ui.text(Ui.semibold, 25 * k, L_INK);
        lTip.setTextAlign(Paint.Align.CENTER);
        lTip.setShadowLayer(14 * k, 0, 1 * k, 0x99000000);
        lDate = Ui.text(Ui.semibold, 34 * k, L_DIM);
        lClock = Ui.numbers(Ui.light, 200 * k, L_INK);
        lClock.setLetterSpacing(-0.01f);
        lWeather = Ui.text(Ui.medium, 34 * k, L_DIM);
        hHourLabel = Ui.numbers(Ui.medium, 21 * k, L_DIM);
        hHourTemp = Ui.numbers(Ui.semibold, 26 * k, L_INK);
        npPaint = Ui.text(Ui.medium, 25 * k, L_DIM);
        hTitle = Ui.text(Ui.displaySemibold, 88 * k, WHITE);
        hTitle.setLetterSpacing(-0.03f);
        hTitle.setShadowLayer(28 * k, 0, 4 * k, 0x73000000);
        hTitleLayoutPaint = new TextPaint(hTitle);
        hEyebrow = Ui.text(Ui.semibold, 14 * k, 0xD1FFFFFF);
        hEyebrow.setLetterSpacing(0.12f);
        hPill = Ui.text(Ui.semibold, 23 * k, WHITE);
        Rect glyph = new Rect();
        hPill.getTextBounds("Н", 0, 1, glyph);
        pillCap = -glyph.top;
        hPill.getTextBounds("н", 0, 1, glyph);
        pillX = -glyph.top;
        hClock = Ui.numbers(Ui.semibold, 27 * k, WHITE);
        hClock.setLetterSpacing(-0.02f);
        hPlot = new TextPaint(Ui.text(Ui.regular, 24 * k, 0xBDFFFFFF));
        hPlot.setShadowLayer(16 * k, 0, 1 * k, 0x99000000);
        headerAt = -1;
        heroKey = "";
        lClockQuote = Ui.numbers(Ui.medium, 28 * k, L_DIM);
        lightGradient = null;
        staleQuote = Ui.text(Ui.medium, 21 * k, 0x99FFFFFF);
        staleQuote.setTextAlign(Paint.Align.RIGHT);
        cardTitle = Ui.text(Ui.semibold, 25 * k, 0xB3FFFFFF);
        cardText = Ui.text(Ui.medium, 29 * k, 0xF2FFFFFF);
        cardDim = Ui.numbers(Ui.medium, 23 * k, 0xADFFFFFF);
        cardDimRight = Ui.text(Ui.medium, 21 * k, 0x99FFFFFF);
        cardDimRight.setTextAlign(Paint.Align.RIGHT);
        bigTemp = Ui.numbers(Ui.light, 100 * k, 0xFFFFFFFF);
        hourPaint = Ui.numbers(Ui.medium, 24 * k, 0xC7FFFFFF);
        pagerCount = Ui.numbers(Ui.medium, 22 * k, 0xB3FFFFFF);
        hourPaint.setTextAlign(Paint.Align.CENTER);
        hourTemp = Ui.numbers(Ui.medium, 26 * k, 0xF2FFFFFF);
        hourTemp.setTextAlign(Paint.Align.CENTER);
        pricePaint = Ui.numbers(Ui.medium, 26 * k, 0xF2FFFFFF);
        pricePaint.setTextAlign(Paint.Align.RIGHT);
        changePaint = Ui.numbers(Ui.semibold, 21 * k, 0xFFFFFFFF);
        changePaint.setTextAlign(Paint.Align.CENTER);
        sheetTitle = Ui.text(Ui.displaySemibold, 40 * k, 0xFFFFFFFF);
        sheetTitle.setTextAlign(Paint.Align.CENTER);
        gridLabel = new TextPaint(Ui.text(Ui.medium, 24 * k, 0x99FFFFFF));
        gridLabel.setTextAlign(Paint.Align.CENTER);
        toastPaint = new TextPaint(Ui.text(Ui.medium, 26 * k, 0xF2FFFFFF));
        shadow.setMaskFilter(new BlurMaskFilter(SHADOW_BLUR * k, BlurMaskFilter.Blur.NORMAL));
        shadowSoft.setMaskFilter(new BlurMaskFilter(12 * k, BlurMaskFilter.Blur.NORMAL));
        shadowDeep.setMaskFilter(new BlurMaskFilter(DEEP_BLUR * k, BlurMaskFilter.Blur.NORMAL));
        halo.setMaskFilter(new BlurMaskFilter(22 * k, BlurMaskFilter.Blur.NORMAL));
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(2 * k);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(2.5f * k);
        chevronPaint.setStyle(Paint.Style.STROKE);
        chevronPaint.setStrokeCap(Paint.Cap.ROUND);
        chevronPaint.setStrokeJoin(Paint.Join.ROUND);
        chevronPaint.setStrokeWidth(2.2f * k);
    }

    // MARK: - Frames: 60 per second while something moves; nothing is redrawn when still

    @Override public void doFrame(long frameTimeNanos) {
        if (!running) return;
        float dt = lastNanos == 0 ? 1 / 60f : Math.min(0.05f, (frameTimeNanos - lastNanos) / 1e9f);
        lastNanos = frameTimeNanos;
        long up = SystemClock.uptimeMillis();

        boolean tilesMoving = step(tileFocus, dt);
        if (reorderAnim) tilesMoving |= stepReorder(dt, up);
        boolean topMoving = step(topFocus, dt), cardsMoving = step(cardFocus, dt);
        if (topMoving) status.invalidate();
        boolean heroMoving = topMoving | cardsMoving;
        boolean drawerItemsMoving = evening.step(dt);
        boolean gridMoving = step(gridFocus, dt) | scroll.step(dt);
        boolean drawerMoving = drawer.step(dt);
        boolean sheetMoving = sheet.step(dt);
        boolean toastFading = tickToast(up);
        boolean bgFading = tickBackgroundFade(up);
        boolean nightMoving = tickNight(up);

        if (drawerMoving || sheetMoving || drawerWasMoving || sheetWasMoving || motionDirty) updateMotion();
        // Opening and closing the drawer only moves the cached layers: redrawing the glass on every frame made the TV
        // drop frames (measured: ~50 ms of GPU per frame). The app tiles have no glass; the top buttons fade out as
        // they rise; the drawer is drawn resting in place; the glass shelf is redrawn once the drawer stops, so the
        // glass shows the background where it ended up.
        if (tilesMoving || tilesDirty) tiles.invalidate();
        if (statusDirty || bgFading) status.invalidate();
        if (heroMoving || heroDirty) heroLayer.invalidate();
        if (drawerItemsMoving || drawerDirty || bgFading) drawerLayer.invalidate();
        if (gridMoving || gridDirty) sheetLayer.invalidate();
        if (drawerMoving || bgFading) sky.invalidate();
        if (bgFading || (drawerWasMoving && !drawerMoving)) platter.invalidate();
        drawerWasMoving = drawerMoving;
        sheetWasMoving = sheetMoving;
        tilesDirty = statusDirty = heroDirty = drawerDirty = gridDirty = motionDirty = false;
        if (updateClock()) {
            status.invalidate();
            if (!picksOn()) heroLayer.invalidate();
        }

        // Busy only while springs or active fades are animating (not when drawer/sheet/toast is static).
        boolean busy = tilesMoving || heroMoving || drawerItemsMoving || gridMoving || drawerMoving
                || sheetMoving || toastFading || bgFading || nightMoving;
        idle = !busy;
        if (busy) Choreographer.getInstance().postFrameCallback(this);
        else Choreographer.getInstance().postFrameCallbackDelayed(this, 1000);
    }

    private void wake() {
        if (!running || !idle) return;
        idle = false;
        lastNanos = 0;
        Choreographer.getInstance().removeFrameCallback(this);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private static boolean step(Spring[] springs, float dt) {
        boolean moving = false;
        for (Spring s : springs) moving |= s.step(dt);
        return moving;
    }

    /** Drawer and sheet: the layers' positions and opacity (without redrawing their content). */
    private void updateMotion() {
        float d = drawer.value, dc = Ui.clamp(d), s = Ui.clamp(sheet.value);
        float home = 1 - s, top = home * (1 - smoothstep(0, 0.32f, dc));
        float shift = drawerShift * k;
        float lift = -d * shift;
        show(heroLayer, top, lift);
        show(status, top, lift);
        float dockAlpha = home * (1 - 0.68f * dc);
        float dockScale = 1 - 0.04f * dc;
        show(platter, dockAlpha, lift);
        show(tiles, dockAlpha, lift);
        platter.setScaleX(dockScale);
        platter.setScaleY(dockScale);
        tiles.setScaleX(dockScale);
        tiles.setScaleY(dockScale);
        float da = home * smoothstep(0.1f, 0.6f, dc);
        drawerLayer.setTranslationY((1 - d) * shift);
        drawerLayer.setAlpha(da);
        drawerLayer.setVisibility(da > 0.002f ? VISIBLE : INVISIBLE);
        sheetLayer.setVisibility(s > 0.001f || sheetOpen ? VISIBLE : INVISIBLE);
        sheetLayer.setAlpha(s);
        float scale = 1.04f - 0.04f * s;
        sheetLayer.setScaleX(scale);
        sheetLayer.setScaleY(scale);
    }

    private static void show(View v, float alpha, float translationY) {
        v.setAlpha(alpha);
        v.setTranslationY(translationY);
        v.setVisibility(alpha > 0.002f ? VISIBLE : INVISIBLE);
    }

    private boolean updateClock() {
        long now = System.currentTimeMillis();
        long minute = now / 60_000;
        if (minute == clockMinute || lClock == null) return false;
        clockMinute = minute;
        clockText = Ui.clock(now);
        dateText = Ui.date(now);
        return true;
    }

    private void updatePalette() {
        HomeData.Weather wx = data.weather;
        Shaders.sky(scene.palette, System.currentTimeMillis(), wx.sunrise, wx.sunset);
        scene.applyPalette();
    }

    // MARK: - Recommendations and background

    /** This hour's picks: the cards and the background image (called when Recs notifies and every 15 s). */
    private void updatePicks() {
        if (hTitle == null) return;
        syncFeed();     // a feed that just arrived for the focused tile takes over
        updateCards();
    }

    private static boolean samePicks(List<Recs.Pick> a, List<Recs.Pick> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!Recs.key(a.get(i)).equals(Recs.key(b.get(i)))) return false;
        return true;
    }

    /** Swaps the background with a cross-fade (from one image to another, from the gradient to an image, or back). */
    private void showBackdrop(Backdrop b) {
        if (b == bgTo) return;
        long up = SystemClock.uptimeMillis();
        // In the middle of another swap, start from whichever is more visible.
        if (bgFadeAt == 0 || fadeEase(bgFadeAt, up) >= 0.5f) bgFrom = bgTo;
        bgTo = b;
        bgFadeAt = up;
        nightPair = false;
        if (b == null || glassOf(b) == null) return;
        if (bgFrom == null || glassOf(bgFrom) == null) {
            scene.setFrost(frostOf(b));
            scene.setGlassImage(glassOf(b));
        } else {
            scene.setGlassImages(glassOf(bgFrom), glassOf(b));
        }
    }

    /** What the glass shows: the photo lightened (by day), darkened (at night) or blended in between. */
    private int[] glassOf(Backdrop b) {
        if (b.nightGlass == null || night <= 0.001f) return b.lightGlass;
        if (night >= 0.999f) return b.nightGlass;
        // During the transition, the blend (only for the current background; a photo fading in uses the nearer side).
        if (b != bgTo) return night < 0.5f ? b.lightGlass : b.nightGlass;
        for (int i = 0; i < glassNight.length; i++) glassNight[i] = mix(b.lightGlass[i], b.nightGlass[i], night);
        return glassNight;
    }

    /** No photo: the glass reads the background's own tint (dark when dark() == 1). */
    private void neutralGlass() {
        int color = blend(0xFFEBEBF0, 0xFF141416, Math.max(night, dark()));
        java.util.Arrays.fill(neutralFrostPx, color);
        java.util.Arrays.fill(neutralGlassPx, color);
        scene.setFrost(neutralFrostPx);
        scene.setGlassImage(neutralGlassPx);
        nightPair = false;
    }

    /** What the frosted glass shows (drawer, toasts): the blurred photo, darkened at night. */
    private int[] frostOf(Backdrop b) {
        if (b.nightFrost == null || night <= 0.001f) return b.frost;
        if (night >= 0.999f) return b.nightFrost;
        if (b != bgTo) return night < 0.5f ? b.frost : b.nightFrost;
        for (int i = 0; i < frostNight.length; i++) frostNight[i] = mix(b.frost[i], b.nightFrost[i], night);
        return frostNight;
    }

    // MARK: - Night look

    /** Day or night right now (from the sun at your location); `animate`: with the transition. */
    private void checkNight(boolean animate) {
        boolean want = data.isNight(System.currentTimeMillis());
        if (want == nightTarget) return;
        nightTarget = want;
        if (animate && running) {
            nightFrom = night;
            nightAt = SystemClock.uptimeMillis();
        } else {
            night = want ? 1 : 0;
            nightAt = 0;
            nightChanged();
        }
    }

    /** Advances the day ⇄ night transition; true while it runs. */
    private boolean tickNight(long up) {
        if (nightAt == 0) return false;
        float t = Ui.clamp((up - nightAt) / NIGHT_MS), to = nightTarget ? 1 : 0;
        night = nightFrom + (to - nightFrom) * t * t * (3 - 2 * t);
        if (t >= 1) {
            night = to;
            nightAt = 0;
        }
        nightChanged();
        return true;
    }

    /** Redraws for the current night value (the glass now reads the lightened, blended or darkened photo). */
    private void nightChanged() {
        if (bgFadeAt == 0 && bgTo != null && bgTo.lightGlass != null) {
            scene.setFrost(frostOf(bgTo));
            if (nightAt != 0 && bgTo.nightGlass != null) {
                if (!nightPair) {
                    scene.setGlassImages(bgTo.lightGlass, bgTo.nightGlass);
                    nightPair = true;
                }
                scene.setGlassMix(night);
            } else {
                scene.setGlassImage(glassOf(bgTo));
                nightPair = false;
            }
        } else if (bgFadeAt == 0 && bgTo == null) {
            neutralGlass();
        }
        heroDirty = statusDirty = tilesDirty = drawerDirty = true;
        sky.invalidate();
        platter.invalidate();
    }

    /** How dark it is: 0 = day, 1 = night (in between during the transition). */
    private float dark() {
        return 1;   // over the photo: white text and smoked glass, day and night
    }

    /** The day color or the night color, depending on the night value (blended during the transition). */
    private int tone(int onLight, int onDark) {
        return blend(onLight, onDark, dark());
    }

    private float tone(float onLight, float onDark) {
        return onLight + (onDark - onLight) * dark();
    }

    /** Text colors for the current night value (dark by day, white at night). */
    private void applyTone() {
        lQuote.setColor(tone(L_FAINT, 0xB8FFFFFF));
        lTip.setColor(tone(L_INK, WHITE));
        lDate.setColor(tone(L_DIM, 0xFF98989D));
        lClock.setColor(tone(L_INK, WHITE));
        lWeather.setColor(tone(L_DIM, 0xFF98989D));
        hHourLabel.setColor(tone(L_DIM, 0xFF98989D));
        hHourTemp.setColor(tone(L_INK, WHITE));
        npPaint.setColor(tone(L_DIM, 0xFFAEAEB2));
        lClockQuote.setColor(tone(L_DIM, 0xFF98989D));
        staleQuote.setColor(tone(L_FAINT, 0x99FFFFFF));
    }

    private boolean tickBackgroundFade(long up) {
        if (bgFadeAt == 0) return false;
        float e = fadeEase(bgFadeAt, up);
        if (bgTo != null && bgFrom != null && glassOf(bgFrom) != null && glassOf(bgTo) != null) {
            if (drawerLayer.getVisibility() == VISIBLE || toast != null) {
                int[] from = frostOf(bgFrom), to = frostOf(bgTo);
                for (int i = 0; i < frostMix.length; i++) frostMix[i] = mix(from[i], to[i], e);
                scene.setFrost(frostMix);
            }
            scene.setGlassMix(e);
        }
        if (e >= 1) {
            bgFadeAt = 0;
            bgFrom = null;
            if (bgTo == null) {
                neutralGlass();
            } else {
                scene.setFrost(frostOf(bgTo));
                if (glassOf(bgTo) != null) scene.setGlassImage(glassOf(bgTo));
            }
        }
        return true;
    }

    private float fadeEase(long start, long up) {
        return fadeEase(start, up, FADE_MS);
    }

    private static float fadeEase(long start, long up, float duration) {
        float t = Ui.clamp((up - start) / duration);
        return t * t * (3 - 2 * t);
    }

    private static int mix(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 255) * (1 - f) + ((b >> 16) & 255) * f);
        int g = Math.round(((a >> 8) & 255) * (1 - f) + ((b >> 8) & 255) * f);
        int bl = Math.round((a & 255) * (1 - f) + (b & 255) * f);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    // MARK: - Background

    private void drawSky(Canvas c) {
        drawLightSky(c);
    }

    /** Blends a color on top (the drawer's veil) as part of drawing the image, without another layer. */
    private android.graphics.ColorFilter veil(float amount, int color) {
        if (amount <= 0.002f) return null;
        amount = Math.round(amount * 255) / 255f;
        if (amount == veilAmount && color == veilColor) return veilFilter;
        veilAmount = amount;
        veilColor = color;
        float keep = 1 - amount;
        veilMatrix[0] = keep;  veilMatrix[1] = 0;    veilMatrix[2] = 0;    veilMatrix[3] = 0; veilMatrix[4] = ((color >> 16) & 255) * amount;
        veilMatrix[5] = 0;     veilMatrix[6] = keep; veilMatrix[7] = 0;    veilMatrix[8] = 0; veilMatrix[9] = ((color >> 8) & 255) * amount;
        veilMatrix[10] = 0;    veilMatrix[11] = 0;   veilMatrix[12] = keep; veilMatrix[13] = 0; veilMatrix[14] = (color & 255) * amount;
        veilMatrix[15] = 0;    veilMatrix[16] = 0;   veilMatrix[17] = 0;   veilMatrix[18] = 1; veilMatrix[19] = 0;
        return veilFilter = new android.graphics.ColorMatrixColorFilter(veilMatrix);
    }

    private void drawImage(Canvas c, Bitmap image, float alpha) {
        if (image == null || alpha <= 0.004f) return;
        imagePaint.setAlpha(Math.round(255 * Math.min(1, alpha)));
        c.drawBitmap(image, null, screen, imagePaint);
    }

    // MARK: - Quotes and shelf

    private void setShelf(List<HomeApps.Item> list) {
        wake();
        cancelReorder(true);    // the list changed under the move (an app installed or removed)
        tileShaders = new LinearGradient[0];
        boolean same = list.size() == shelf.size();
        for (int i = 0; same && i < list.size(); i++) same = list.get(i).key.equals(shelf.get(i).key);
        shelf = list;
        if (!same || tileFocus.length != list.size()) {
            tileFocus = new Spring[list.size()];
            tileSlide = new Spring[list.size()];
            tileRects = new RectF[list.size()];
            for (int i = 0; i < tileFocus.length; i++) {
                tileFocus[i] = new Spring(0.34f, 0.74f, 0);
                tileSlide[i] = new Spring(0.32f, 0.86f, 0);
                tileRects[i] = new RectF();
            }
            shelfIndex = Math.min(shelfIndex, Math.max(0, list.size() - 1));
            retarget(true);
            layoutShelf();
        }
        tilesDirty = true;
        platter.invalidate();
    }

    private void layoutShelf() {
        int n = shelf.size();
        float pad = SHELF_PAD * k, gap = TILE_GAP * k, th = L_TILE_H * k;
        float full = (CONTENT_R - MARGIN) * k;
        float tw = Math.min(TILE_MAX_W * k, (full - Math.max(0, n - 1) * gap) / Math.max(1, n));
        float width = n * tw + Math.max(0, n - 1) * gap, left = (w - width) / 2f;
        float top = L_PLATTER_TOP * k;
        platterRect.set(left - pad, top, left + width + pad, top + th + 2 * pad);
        float x = left, y = top + pad;
        for (int i = 0; i < n; i++) {
            tileRects[i].set(x, y, x + tw, y + th);
            x += tw + gap;
        }
        crispLogos.clear();
    }

    /** Shelf layer: concentric Double-Bezel glass bar and its shadow. */
    private void drawPlatter(Canvas c) {
        if (shelf.isEmpty()) return;
        float radius = (TILE_RADIUS + SHELF_PAD) * k;   // exact concentric radius: 22 + 20 = 42
        float bezel = 6 * k, outerR = radius + bezel;
        tmp.set(platterRect);
        tmp.inset(-bezel, -bezel);
        tmp.offset(0, 22 * k);
        shadow.setColor(tone(0x1F000000, 0x66000000));
        shadows.draw(c, tmp, outerR, SHADOW_BLUR * k, shadow);
        // Outer Double-Bezel tray
        tmp.set(platterRect);
        tmp.inset(-bezel, -bezel);
        fill.setShader(null);
        fill.setColor(0x0BFFFFFF);
        c.drawRoundRect(tmp, outerR, outerR, fill);
        border.setStrokeWidth(k);
        border.setColor(0x1AFFFFFF);
        c.drawRoundRect(tmp, outerR, outerR, border);
        // Inner glass core
        scene.liquid(c, platterRect, radius, tone(0xFFFFFFFF, SMOKE), tone(0.42f, 0.22f), tone(0.03f, 0.06f),
                tone(30, 34) * k, tone(22, 28) * k, tone(0.65f, 0.90f), 1);
        if (dockRimShader == null || dockRimTop != platterRect.top || dockRimBottom != platterRect.bottom) {
            dockRimTop = platterRect.top;
            dockRimBottom = platterRect.bottom;
            dockRimShader = new LinearGradient(0, dockRimTop, 0, dockRimBottom, 0x28FFFFFF, 0x05FFFFFF, Shader.TileMode.CLAMP);
        }
        border.setShader(dockRimShader);
        border.setStrokeWidth(1.2f * k);
        c.drawRoundRect(platterRect, radius, radius, border);
        border.setShader(null);
        float chevronFade = 1 - smoothstep(0, 0.25f, Ui.clamp(drawer.value));
        if (drawerHasContent() && chevronFade > 0.02f) {
            float cx = w / 2f, cy = platterRect.bottom + 24 * k, cw = 13 * k, ch = 6 * k;
            chevronPaint.setColor(Ui.alpha(WHITE, 0.34f * chevronFade));
            c.drawLine(cx - cw, cy - ch, cx, cy + ch, chevronPaint);
            c.drawLine(cx, cy + ch, cx + cw, cy - ch, chevronPaint);
        }
    }

    /** The quotes row's text and sizes, for one set of coins, prices and text size. */
    private final class Quotes {
        final int[] coins;
        final double[] prices;
        final float size, cap, halfCap;
        final String[] values;
        final float[] glyphs, widths;

        Quotes(int[] coins, double[] all, Paint text) {
            this.coins = coins;
            size = text.getTextSize();
            cap = Ui.cap(text);
            halfCap = Ui.halfCap(text);
            int n = coins.length;
            prices = new double[n];
            values = new String[n];
            glyphs = new float[n];
            widths = new float[n];
            for (int i = 0; i < n; i++) {
                prices[i] = all[coins[i]];
                values[i] = HomeData.compact(prices[i]);
                glyphs[i] = Glyphs.width(getContext(), HomeData.COINS[coins[i]], cap);
                widths[i] = text.measureText(values[i]);
            }
        }

        boolean matches(int[] now, double[] all, float textSize) {
            if (now != coins || textSize != size) return false;
            for (int i = 0; i < coins.length; i++) if (Double.compare(all[coins[i]], prices[i]) != 0) return false;
            return true;
        }
    }

    private Quotes quotes;

    /** Coin logo + price in the configured currency, in a row at the right end of the tab bar. */
    private void drawQuotes(Canvas c) {
        boolean clock = !picksOn();
        float right = platterRect.isEmpty() ? CONTENT_R * k : platterRect.right - SHELF_PAD * k;
        applyTone();
        Paint text = clock ? lClockQuote : lQuote;
        // The corner buttons' names appear in this row: the quotes fade out while one of them has focus.
        float fade = 1;
        if (!clock) fade = 1 - topFocusSum();
        if (fade <= 0.01f) return;
        int textColor = text.getColor();
        text.setColor(Ui.alpha(textColor, fade));
        int n = HomeData.coinCount();
        if (n == 0) { text.setColor(textColor); return; }
        // Measured once per set of prices: this row is redrawn on every frame of the cards' focus animation, and
        // measuring text there cost ~3 ms a frame on a Mi Box 3.
        int[] coins = HomeData.active();
        Quotes q = quotes;
        if (q == null || !q.matches(coins, data.prices, text.getTextSize())) {
            q = quotes = new Quotes(coins, data.prices, text);
        }
        // On the tab row, at the right.
        float base = clock ? L_QUOTES_BASE * k : (L_TABBAR_TOP + L_TABBAR_H / 2) * k + q.halfCap;
        float cap = q.cap, gap = (clock ? 8 : 6) * k, spacing = (clock ? 32 : 24) * k;
        float total = spacing * (n - 1);
        for (int i = 0; i < n; i++) total += q.glyphs[i] + gap + q.widths[i];
        float x = clock ? MARGIN * k : right - total;
        int coinColor = clock ? text.getColor() : Ui.alpha(tone(0xB38E8E93, 0x8CFFFFFF), fade);
        for (int i = 0; i < n; i++) {
            Glyphs.coin(getContext(), c, HomeData.COINS[coins[i]], x + q.glyphs[i] / 2, base - cap / 2, cap, coinColor);
            x += q.glyphs[i] + gap;
            c.drawText(q.values[i], x, base, text);
            x += q.widths[i] + spacing;
        }
        text.setColor(textColor);
        String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
        if (stale.isEmpty()) return;
        if (clock) c.drawText(stale, x - spacing + 24 * k + staleQuote.measureText(stale), base, staleQuote);
        else c.drawText(stale, right - total - 24 * k, base, staleQuote);
    }

    private void drawTiles(Canvas c) {
        // The focused one last: it grows over its neighbors without being covered by them.
        int top = -1;
        float most = 0.02f;
        for (int i = 0; i < shelf.size(); i++) {
            if (tileFocus[i].value > most) {
                most = tileFocus[i].value;
                top = i;
            }
        }
        if (liftIndex >= 0 && liftIndex < shelf.size() && moveLift.value > 0.02f) top = liftIndex;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < shelf.size(); i++) {
                if ((pass == 0) == (i == top)) continue;
                // Moving apps: the tile slides from where it was and the lifted one wiggles (only then: no extra work
                // otherwise).
                float dx = i < tileSlide.length ? tileSlide[i].value : 0;
                float angle = i == liftIndex ? wiggle * moveLift.value : 0;
                if (dx == 0 && angle == 0) {
                    drawShelfTile(c, i);
                    continue;
                }
                c.save();
                c.translate(dx, 0);
                c.rotate(angle, tileRects[i].centerX(), tileRects[i].centerY());
                drawShelfTile(c, i);
                c.restore();
            }
        }
    }

    /**
     * App icon like the ones in the tvOS 27 Dock: the brand color edge to edge (a soft gradient) with the logo.
     * Focused: it grows 20% from the center, with a deep shadow (it "rises" toward the viewer) and a subtle glow at the
     * top. No border and no reflection, as Apple does it.
     */
    private void drawShelfTile(Canvas c, int i) {
        HomeApps.Item it = shelf.get(i);
        // Lifted to be moved: a little bigger than focused, with a deeper shadow.
        float l = i == liftIndex ? Math.max(0, moveLift.value) : 0;
        float f = tileFocus[i].value, fc = Ui.clamp(f), s = 1 + FOCUS_GROW * f + LIFT_GROW * l;
        RectF base = tileRects[i];
        float bw = base.width(), bh = base.height(), r0 = TILE_RADIUS * k;
        float cx = base.centerX(), cy = base.centerY() - 4 * k * fc;
        cell.set(cx - bw * s / 2, cy - bh * s / 2, cx + bw * s / 2, cy + bh * s / 2);
        float r = r0 * s;
        int[] style = TILE_STYLE.get(it.key);
        // Soft colored ambient glow under the focused tile + calmer dark shadow.
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
        tmp.offset(0, (4 + 12 * f + 6 * l) * k);
        if (fc > 0.01f && style != null) {
            shadowDeep.setColor(Ui.alpha(style[0], 0.42f * fc));
            shadows.draw(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        }
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.14f, 0.24f) + tone(0.14f, 0.22f) * fc + 0.14f * Ui.clamp(l)));
        shadows.draw(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        c.restore();
        if (it.logo != null && style != null) {
            if (tileShaders.length != shelf.size() || tileShaderH != bh) {
                tileShaders = new LinearGradient[shelf.size()];
                tileShaderH = bh;
                tileGlow = new LinearGradient(0, -bh / 2, 0, bh * 0.05f, 0x38FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
            }
            if (tileShaders[i] == null) {
                tileShaders[i] = new LinearGradient(0, -bh / 2, 0, bh / 2, style[0], style[1], Shader.TileMode.CLAMP);
            }
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
            tileFill.setShader(tileShaders[i]);
            tileFill.setAlpha(255);
            c.drawRoundRect(tmp, r0, r0, tileFill);
            if (fc > 0.01f) {
                tileFill.setShader(tileGlow);
                tileFill.setAlpha(Math.round(255 * fc));
                c.drawRoundRect(tmp, r0, r0, tileFill);
                tileFill.setAlpha(255);
                border.setShader(null);
                border.setStrokeWidth(1.5f * k);
                border.setColor(Ui.alpha(0xFFFFFFFF, 0.45f * fc));
                c.drawRoundRect(tmp, r0, r0, border);
            }
            tileFill.setShader(null);
            c.restore();
            drawLogo(c, it, cell, s, style[2]);
        } else if (it.logo != null) {
            tileFill.setShader(null);
            tileFill.setColor(0xFF161618);
            c.drawRoundRect(cell, r, r, tileFill);
            drawLogo(c, it, cell, s, 0);
        } else {
            if (it.tile != null) roundImage(c, it.tile, cell, r);
        }
        // Gently dim resting tiles so the active tile pops without noisy shadows.
        if (fc < 0.99f) {
            tileFill.setShader(null);
            tileFill.setColor(Ui.alpha(0xFF000000, 0.20f * (1 - fc)));
            c.drawRoundRect(cell, r, r, tileFill);
        }
        if (News.SHELF_ID.equals(it.pkg)) drawUnread(c, cell, s);
        if (it.pkg != null && it.pkg.contains("vpn")) {
            float dot = 9 * k * s, dx = cell.right - 22 * k * s, dy = cell.top + 22 * k * s;
            tileFill.setShader(null);
            tileFill.setColor(0x99000000);
            c.drawCircle(dx, dy, dot + 3 * k * s, tileFill);
            tileFill.setColor(vpnOn ? 0xFF34C759 : 0xFF8E8E93);
            c.drawCircle(dx, dy, dot, tileFill);
        }
    }

    /** The News tile's unread count: a white capsule at its top right (nothing when all is read). */
    private void drawUnread(Canvas c, RectF cell, float s) {
        int n = News.get(getContext()).unreadCount();
        if (n <= 0) return;
        if (n != unreadShown) {   // the text is built only when the count changes, never per frame
            unreadShown = n;
            unreadText = n > 99 ? "99+" : String.valueOf(n);
            unreadPaint.setTypeface(Ui.semibold);
            unreadPaint.setTextAlign(Paint.Align.CENTER);
        }
        float h = 30 * k * s, pad = 11 * k * s;
        unreadPaint.setTextSize(19 * k * s);
        float w = Math.max(h, unreadPaint.measureText(unreadText) + pad * 2);
        float right = cell.right - 10 * k * s, top = cell.top + 10 * k * s;
        tmp.set(right - w, top, right, top + h);
        unreadPaint.setColor(0xF2FFFFFF);
        c.drawRoundRect(tmp, h / 2, h / 2, unreadPaint);
        unreadPaint.setColor(0xFF111114);
        c.drawText(unreadText, tmp.centerX(), tmp.centerY() + 7 * k * s, unreadPaint);
    }

    /**
     * `image` stretched over `cell`, with corners of radius `r`. Android 12+ clips to the rounded shape; on Android 9 to
     * 11 that anti-aliased clip costs the GPU a mask on every frame of a focus animation (measured on a Mi Box 3: most of
     * a 49 ms frame), so there the image is the shader of a rounded rectangle instead, which looks the same.
     */
    private void roundImage(Canvas c, Bitmap image, RectF cell, float r) {
        if (!Ui.LEGACY) {
            clip.reset();
            clip.addRoundRect(cell, r, r, Path.Direction.CW);
            c.save();
            c.clipPath(clip);
            c.drawBitmap(image, null, cell, bitmapPaint);
            c.restore();
            return;
        }
        BitmapShader shader = imageShaders.get(image);
        if (shader == null) {
            shader = new BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            imageShaders.put(image, shader);
        }
        imageMatrix.setScale(cell.width() / image.getWidth(), cell.height() / image.getHeight());
        imageMatrix.postTranslate(cell.left, cell.top);
        shader.setLocalMatrix(imageMatrix);
        imageFill.setShader(shader);
        c.drawRoundRect(cell, r, r, imageFill);
        imageFill.setShader(null);
    }

    /**
     * Logo at its "optical" size (all with the same amount of ink, plus each one's own adjustment, never past 80% × 62%
     * of the tile), centered and already filtered down to the focused tile size: when focused it is drawn pixel for
     * pixel, without resampling.
     */
    private void drawLogo(Canvas c, HomeApps.Item it, RectF box, float s, int mode) {
        Bitmap logo = crispLogo(it, mode == 2 && it.logoDark != null);
        if (logo == null) return;
        float scale = s / (1 + FOCUS_GROW);
        float dw = logo.getWidth() * scale, dh = logo.getHeight() * scale;
        float left = box.centerX() - dw / 2, top = box.centerY() - dh / 2;
        if (scale > 0.998f) {
            left = Math.round(left);
            top = Math.round(top);
        }
        tmp.set(left, top, left + dw, top + dh);
        bitmapPaint.setColorFilter(mode == 1 ? whiteLogo : null);
        c.drawBitmap(logo, null, tmp, bitmapPaint);
        bitmapPaint.setColorFilter(null);
    }

    private Bitmap crispLogo(HomeApps.Item it, boolean dark) {
        Bitmap src = dark ? it.logoDark : it.logo;
        if (tileRects.length == 0) return src;
        String key = it.key + "@" + System.identityHashCode(src) + "@" + Math.round(tileRects[0].width());
        Bitmap cached = crispLogos.get(key);
        if (cached != null) return cached;
        float bw = tileRects[0].width() * (1 + FOCUS_GROW), bh = tileRects[0].height() * (1 + FOCUS_GROW);
        float lw = src.getWidth(), lh = src.getHeight();
        float scale = (float) Math.sqrt(bw * bh * 0.085f / (lw * lh * Math.max(0.08f, it.logoInk))) * it.logoScale;
        scale = Math.min(scale, Math.min(bw * 0.76f / lw, bh * 0.58f / lh));
        Bitmap out = downscale(src, Math.round(lw * scale), Math.round(lh * scale));
        crispLogos.put(key, out);
        return out;
    }

    /** Halves the size while it can (a 2×2 average, no aliasing), then finishes at the exact size. */
    private static Bitmap downscale(Bitmap src, int w, int h) {
        w = Math.max(1, w);
        h = Math.max(1, h);
        Bitmap b = src;
        while (b.getWidth() / 2 >= w && b.getHeight() / 2 >= h) {
            Bitmap half = Bitmap.createScaledBitmap(b, b.getWidth() / 2, b.getHeight() / 2, true);
            if (b != src) b.recycle();
            b = half;
        }
        Bitmap out = Bitmap.createScaledBitmap(b, w, h, true);
        if (b != src && b != out) b.recycle();
        return out;
    }

    // MARK: - Bottom drawer

    /** Something to show under the dock: tonight's picks, or the weather and quotes cards. */
    private boolean drawerHasContent() {
        return eveningShown() || Prefs.weather() || Prefs.quotes() && HomeData.active().length > 0;
    }

    /** Up out of the picks: closes the drawer. */
    private void leaveEvening() {
        closeDrawer();
    }

    private void layoutDrawer() {
        float left = MARGIN * k, right = CONTENT_R * k;
        boolean picks = eveningShown();
        float shiftWas = drawerShift;
        drawerShift = picks ? 822 : SHIFT;
        if (drawerShift != shiftWas) motionDirty = true;
        float cardsTop = (picks ? 266 : ROW_TOP - 10) * k, split = left + (right - left) * 0.585f;
        boolean wx = Prefs.weather(), qt = Prefs.quotes() && HomeData.active().length > 0;
        // A card that is off gives its room to the other one.
        weatherCard.set(left, cardsTop, qt ? split - 16 * k : right, cardsTop + CARDS_H * k);
        quotesCard.set(wx ? split + 16 * k : left, cardsTop, right, cardsTop + CARDS_H * k);
        // Tonight's picks take both cards' place, a little taller (posters need the height); their list covers the drawer.
        float eveningTop = cardsTop, eveningBottom = 1032 * k;
        tmpEvening.set(left, eveningTop, right, eveningBottom);
        tmpList.set(left, cardsTop, right, eveningBottom);
        evening.layout(tmpEvening, tmpList, k);
        drawerDirty = true;
    }

    private void openDrawer() {
        if (!drawerHasContent()) return;
        drawerOpen = true;
        drawer.target = 1;
        if (eveningShown()) {
            zone = Z_EVENING;
            eveningList = false;
            eveningIndex = evening.posterCount() > 0 ? 0 : EveningShelf.ROW0;
        } else {
            zone = WIDGETS;
            widgetIndex = Prefs.weather() ? 0 : 1;
        }
        drawerDirty = true;
    }

    private void closeDrawer() {
        eveningList = false;
        evening.checkFocused = false;
        drawerOpen = false;
        drawer.target = 0;
        zone = Z_SHELF;
    }

    /** Color for the drawer's text and symbols: dark by day, white at night. */
    private int drawerInk(float alpha) {
        return Ui.alpha(tone(L_INK, 0xFFFFFFFF), alpha);
    }

    /** Glass for a drawer card or button: white by day, smoked at night (both during the transition). */
    private void drawerGlass(Canvas c, RectF r, float radius, float lightTint, int shadowColor, float drop) {
        float dk = dark();
        if (dk < 0.999f) {
            tmp.set(r);
            tmp.offset(0, drop);
            shadow.setColor(Ui.alpha(shadowColor, 1 - dk));
            shadows.draw(c, tmp, radius, SHADOW_BLUR * k, shadow);
            scene.glass(c, r, radius, 0xFFFFFFFF, lightTint, 0, 0, 0.02f, 1, 1 - dk);
        }
        if (dk > 0.001f) scene.glass(c, r, radius, SMOKE, 0.4f, 0, 0, 0.02f, 1, dk);
    }

    private void drawerCard(Canvas c, RectF r) {
        drawerGlass(c, r, 30 * k, 0.72f, 0x1A000000, 10 * k);
    }

    private void drawDrawer(Canvas c) {
        if (!drawerHasContent()) return;
        cardTitle.setColor(tone(L_DIM, 0xB3FFFFFF));
        cardText.setColor(drawerInk(0.95f));
        cardDim.setColor(tone(L_DIM, 0xADFFFFFF));
        cardDimRight.setColor(tone(L_FAINT, 0x99FFFFFF));
        bigTemp.setColor(drawerInk(1));
        hourPaint.setColor(tone(L_DIM, 0xC7FFFFFF));
        hourTemp.setColor(drawerInk(0.95f));
        pricePaint.setColor(drawerInk(0.95f));
        if (eveningShown()) {
            float bezel = 6 * k;
            tmp.set(evening.card);
            tmp.inset(-bezel, -bezel);
            fill.setShader(null);
            fill.setColor(0x0AFFFFFF);
            c.drawRoundRect(tmp, 36 * k, 36 * k, fill);
            border.setShader(null);
            border.setStrokeWidth(k);
            border.setColor(0x1AFFFFFF);
            c.drawRoundRect(tmp, 36 * k, 36 * k, border);
            drawerCard(c, evening.card);
            border.setColor(0x1FFFFFFF);
            c.drawRoundRect(evening.card, 30 * k, 30 * k, border);
            evening.draw(c, drawerInk(0.95f), tone(L_DIM, 0xADFFFFFF), dark() > 0.5f);
            if (eveningList) {
                // Solid under the list: the posters and buttons must not show through its text.
                fill.setShader(null);
                fill.setColor(dark() > 0.5f ? 0xFF161618 : 0xFFF2F2F4);
                c.drawRoundRect(evening.list, 30 * k, 30 * k, fill);
                evening.drawList(c, drawerInk(0.95f), dark() > 0.5f);
            }
            return;
        }
        if (Prefs.weather()) drawWeatherCard(c, weatherCard);
        if (Prefs.quotes() && HomeData.active().length > 0) drawQuotesCard(c, quotesCard);
    }

    /** Weather for your location: now (large), the next 6 hours, and sunrise and sunset. */
    private void drawWeatherCard(Canvas c, RectF r) {
        drawerCard(c, r);
        if (Ui.LEGACY) weatherSnapshot.draw(c, r, drawerCardsKey(), cc -> drawWeather(cc, r));
        else drawWeather(c, r);
    }

    private void drawWeather(Canvas c, RectF r) {
        refreshDrawerText();
        float x = r.left + 34 * k;
        c.drawText(weatherTitle, x, r.top + 54 * k, cardTitle);
        HomeData.Weather wx = textWeather;
        if (Double.isNaN(wx.temp)) {
            c.drawText(Ui.tr("Sem dados do clima agora.", "No weather data right now."), x, r.top + 120 * k, cardDim);
            return;
        }
        String symbol = Symbols.weather(wx.code, wx.isDay);
        float sw = Symbols.width(getContext(), symbol, 52 * k);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, r.top + 132 * k, 52 * k, drawerInk(0.95f));
        c.drawText(nowTemp, x + sw + 18 * k - Ui.leftBearing(bigTemp, nowTemp), r.top + 170 * k, bigTemp);
        c.drawText(HomeData.condition(wx.code, wx.isDay), x, r.top + 220 * k, cardText);
        c.drawText(highLow, x, r.top + 258 * k, cardDim);
        float split = r.left + 392 * k;
        fill.setShader(null);
        fill.setColor(tone(0x1A000000, 0x24FFFFFF));
        c.drawRoundRect(split - k, r.top + 34 * k, split + k, r.bottom - 34 * k, k, k, fill);
        float hx = split + 30 * k, hw = (r.right - 30 * k - hx) / 6;
        for (int i = 0; i < wx.hours.size() && i < 6; i++) {
            float hc = hx + hw * (i + 0.5f);
            c.drawText(hourText[i], hc, r.top + 96 * k, hourPaint);
            Symbols.draw(getContext(), c, Symbols.weather(wx.hourCode.get(i), wx.hourDay.get(i)), hc, r.top + 142 * k, 30 * k, drawerInk(0.9f));
            c.drawText(hourTempText[i], hc, r.top + 196 * k, hourTemp);
        }
        float sx = hx, base = r.top + 258 * k;
        if (wx.sunrise != 0) sx = sunItem(c, "sunrise", sunriseText, sx, base) + 36 * k;
        if (wx.sunset != 0) sunItem(c, "sunset", sunsetText, sx, base);
    }

    private void refreshDrawerText() {
        HomeData.Weather wx = data.weather;
        boolean settings = Prefs.version != textPrefs || !Ui.language.equals(textLanguage);
        textPrefs = Prefs.version;
        textLanguage = Ui.language;
        if (wx != textWeather || settings) {
            textWeather = wx;
            weatherTitle = Prefs.city().isEmpty() ? Ui.tr("Clima", "Weather") : Prefs.city();
            nowTemp = HomeData.degrees(wx.temp);
            highLow = Ui.ru ? "Макс. " + HomeData.degrees(wx.max) + "   Мин. " + HomeData.degrees(wx.min)
                    : Ui.en ? "H:" + HomeData.degrees(wx.max) + "   L:" + HomeData.degrees(wx.min)
                    : Ui.de ? "H:" + HomeData.degrees(wx.max) + "   T:" + HomeData.degrees(wx.min)
                    : "Máx. " + HomeData.degrees(wx.max) + "   Mín. " + HomeData.degrees(wx.min);
            for (int i = 0; i < wx.hours.size() && i < 6; i++) {
                hourText[i] = HomeData.hour(wx.hours.get(i));
                hourTempText[i] = HomeData.degrees(wx.hourTemp.get(i));
            }
            sunriseText = Ui.tr("Nascer ", "Sunrise ") + Ui.time(wx.sunrise);
            sunsetText = Ui.tr("Pôr do sol ", "Sunset ") + Ui.time(wx.sunset);
        }
        long minute = System.currentTimeMillis() / 60_000;
        if (data.pricesAt != textPricesAt || minute != textMinute || settings) {
            textPricesAt = data.pricesAt;
            textMinute = minute;
            String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
            staleText = stale.isEmpty() ? Ui.tr("variação em 24 h", "24h change") : Ui.tr("de ", "", "de ") + stale;
            for (int i = 0; i < HomeData.COINS.length; i++) {
                priceText[i] = HomeData.brl(data.prices[i]);
                changeText[i] = HomeData.change(data.changes[i]);
            }
        }
    }

    private float sunItem(Canvas c, String symbol, String label, float x, float base) {
        float size = 22 * k, sw = Symbols.width(getContext(), symbol, size);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, base - Ui.halfCap(cardDim), size, tone(L_DIM, 0xB3FFFFFF));
        c.drawText(label, x + sw + 10 * k, base, cardDim);
        return x + sw + 10 * k + cardDim.measureText(label);
    }

    /** Prices in the configured currency with the 24 h change (green/red, like Apple's Stocks app). */
    private void drawQuotesCard(Canvas c, RectF r) {
        drawerCard(c, r);
        if (Ui.LEGACY) quotesSnapshot.draw(c, r, drawerCardsKey(), cc -> drawPrices(cc, r));
        else drawPrices(c, r);
    }

    /**
     * What the drawer cards show depends on: the data, the settings, the language, day or night, and the minute (the
     * sunrise and sunset, "12 min ago").
     */
    private String drawerCardsKey() {
        return data.weatherAt + "|" + data.pricesAt + "|" + Prefs.version + "|" + Ui.language + "|"
                + Float.floatToIntBits(dark()) + "|" + System.currentTimeMillis() / 60_000;
    }

    /**
     * Android 9 to 11: a drawer card's content (its text and symbols, not its glass) kept as a bitmap. The drawer is
     * redrawn on every frame of its focus animation, and laying that text out again took ~15 ms a frame on a Mi Box 3.
     */
    private static final class Snapshot {
        private Bitmap bitmap;
        private String key = "";

        void draw(Canvas c, RectF r, String key, Consumer<Canvas> content) {
            int left = Math.round(r.left), top = Math.round(r.top);
            int w = Math.max(1, Math.round(r.right) - left), h = Math.max(1, Math.round(r.bottom) - top);
            if (bitmap == null || bitmap.getWidth() != w || bitmap.getHeight() != h) {
                bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                this.key = "";
            }
            if (!key.equals(this.key)) {
                bitmap.eraseColor(0);
                Canvas cc = new Canvas(bitmap);
                cc.translate(-left, -top);
                content.accept(cc);
                this.key = key;
            }
            c.drawBitmap(bitmap, left, top, null);
        }
    }

    private final Snapshot weatherSnapshot = new Snapshot(), quotesSnapshot = new Snapshot();

    private void drawPrices(Canvas c, RectF r) {
        float x = r.left + 34 * k, right = r.right - 34 * k;
        refreshDrawerText();
        c.drawText(Ui.tr("Cotações", "Crypto"), x, r.top + 54 * k, cardTitle);
        c.drawText(staleText, right, r.top + 54 * k, cardDimRight);
        float cap = Ui.cap(cardText);
        int[] coins = HomeData.active();
        for (int j = 0; j < coins.length; j++) {
            int i = coins[j];
            float base = r.top + (110 + 52 * j) * k, mid = base - cap / 2;
            float gw = Glyphs.width(getContext(), HomeData.COINS[i], cap);
            Glyphs.coin(getContext(), c, HomeData.COINS[i], x + 14 * k, mid, cap, tone(L_DIM, 0xCCFFFFFF));
            c.drawText(HomeData.coinName(i), x + Math.max(gw, 28 * k) / 2 + 30 * k, base, cardText);
            c.drawText(priceText[i], right - 128 * k, base, pricePaint);
            double change = data.changes[i];
            if (Double.isNaN(change)) continue;
            int color = change >= 0 ? tone(0xFF248A3D, UP_COLOR) : tone(0xFFD70015, DOWN_COLOR);
            tmp.set(right - 108 * k, mid - 17 * k, right, mid + 17 * k);
            fill.setShader(null);
            fill.setColor(Ui.alpha(color, 0.2f));
            c.drawRoundRect(tmp, 17 * k, 17 * k, fill);
            changePaint.setColor(color);
            c.drawText(changeText[i], tmp.centerX(), mid + Ui.halfCap(changePaint), changePaint);
        }
    }

    // MARK: - Focus

    /** Sets the springs' targets from the current focus (snap: no animation). */
    private void retarget(boolean snap) {
        syncFeed();
        // Only the group whose focus changed is redrawn (moving along the shelf doesn't redraw the hero or top buttons).
        boolean tilesChanged = aim(tileFocus, !sheetOpen && zone == Z_SHELF ? shelfIndex : -1, snap);
        boolean drawerChanged = aim(evening.focus, !sheetOpen && zone == Z_EVENING && !eveningList ? eveningIndex : -1, snap);
        drawerChanged |= aim(evening.listFocus, !sheetOpen && zone == Z_EVENING && eveningList ? listIndex : -1, snap);
        boolean topChanged = aim(topFocus, !sheetOpen && zone == Z_TOP ? topIndex : -1, snap);
        boolean heroChanged = aim(cardFocus, !sheetOpen && zone == Z_CARDS ? 0 : -1, snap) | topChanged;
        tilesDirty |= snap || tilesChanged;
        statusDirty |= snap || topChanged;
        heroDirty |= snap || heroChanged;
        drawerDirty |= snap || drawerChanged;
        spoken.focusMoved();
    }

    /** Aims a group's springs (only `focused` at 1); returns true if any target changed. */
    private static boolean aim(Spring[] springs, int focused, boolean snap) {
        boolean changed = false;
        for (int i = 0; i < springs.length; i++) {
            float target = i == focused ? 1 : 0;
            changed |= springs[i].target != target;
            springs[i].target = target;
            if (snap) springs[i].snap(target);
        }
        return changed;
    }

    // MARK: - "All Apps" sheet

    private void setOthers(List<HomeApps.Item> list) {
        others = list;
        gridFocus = new Spring[list.size()];
        for (int i = 0; i < gridFocus.length; i++) gridFocus[i] = new Spring(0.3f, 0.82f, 0);
        gridLabels = null;
        gridIndex = Math.min(gridIndex, Math.max(0, list.size() - 1));
        retargetGrid(true);
        gridDirty = true;
    }

    private void openSheet() {
        sheetOpen = true;
        gridIndex = 0;
        scroll.snap(0);
        retargetGrid(true);
        retarget(false);
        sheet.target = 1;
        gridDirty = true;
    }

    private void closeSheet() {
        sheetOpen = false;
        sheet.target = 0;
        retarget(false);
    }

    private void retargetGrid(boolean snap) {
        for (int i = 0; i < gridFocus.length; i++) {
            gridFocus[i].target = sheetOpen && i == gridIndex ? 1 : 0;
            if (snap) gridFocus[i].snap(gridFocus[i].target);
        }
        int rows = Math.max(1, (others.size() + COLUMNS - 1) / COLUMNS);
        int visible = Math.min(rows, VISIBLE_ROWS);
        int r = gridIndex / COLUMNS;
        float target = scroll.target;
        if (r < target) target = r;
        else if (r > target + visible - 1) target = r - visible + 1;
        scroll.target = Math.max(0, Math.min(rows - visible, target));
        if (snap) scroll.snap(scroll.target);
        spoken.focusMoved();
    }

    private void drawSheet(Canvas c) {
        c.drawColor(0xA8000000);
        float shift = scroll.value * GRID_ROW * k;
        c.drawText(Ui.tr("Todos os Apps", "All Apps"), w / 2f, 124 * k - shift, sheetTitle);
        int n = others.size();
        if (gridLabels == null || gridLabels.length != n) {
            gridLabels = new String[n];
            for (int i = 0; i < n; i++) {
                gridLabels[i] = TextUtils.ellipsize(others.get(i).label, gridLabel, (GRID_W - 10) * k, TextUtils.TruncateAt.END).toString();
            }
        }
        float gridWidth = COLUMNS * GRID_W + (COLUMNS - 1) * GRID_GAP;
        float left = (1920 - gridWidth) / 2 * k;
        float gridTop = GRID_TOP * k;
        for (int i = 0; i < n; i++) {
            int r = i / COLUMNS, col = i % COLUMNS;
            float y = gridTop + r * GRID_ROW * k - shift;
            if (y > h || y + GRID_ROW * k < 0) continue;
            float x = left + col * (GRID_W + GRID_GAP) * k;
            gridCell.set(x, y, x + GRID_W * k, y + GRID_H * k);
            float f = gridFocus[i].value;
            drawCard(c, others.get(i).tile, gridCell, GRID_RADIUS * k, f, 0.08f);
            if (sheetOpen && i == gridIndex) focusedCell.set(cell);
            gridLabel.setColor(blend(0x99FFFFFF, 0xFFFFFFFF, Ui.clamp(f)));
            c.drawText(gridLabels[i], gridCell.centerX(), gridCell.bottom + (40 + 6 * f) * k, gridLabel);
        }
    }

    /** 16:9 sheet card. Focused (the shelf's subtle focus): it grows, with a shadow, a soft sheen and a thin border. */
    private void drawCard(Canvas c, Bitmap image, RectF base, float radius, float f, float grow) {
        float s = 1 + grow * f;
        float cx = base.centerX(), cy = base.centerY();
        cell.set(cx - base.width() * s / 2, cy - base.height() * s / 2, cx + base.width() * s / 2, cy + base.height() * s / 2);
        float r = radius * s;
        float fc = Ui.clamp(f);
        if (f > 0.01f) {
            tmp.set(cell);
            tmp.offset(0, 16 * k * f);
            shadow.setColor(Ui.alpha(0xFF000000, 0.55f * fc));
            shadows.draw(c, tmp, r, SHADOW_BLUR * k, shadow);
        }
        if (image != null) roundImage(c, image, cell, r);
        if (f > 0.01f) {
            float bh = base.height();
            if (cardSheen == null || cardSheenH != bh) {
                cardSheen = new LinearGradient(0, -bh / 2, 0, 0, 0x1AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
                cardSheenH = bh;
            }
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-base.width() / 2, -bh / 2, base.width() / 2, bh / 2);
            sheen.setShader(cardSheen);
            sheen.setAlpha(Math.round(255 * fc));
            c.drawRoundRect(tmp, radius, radius, sheen);
            sheen.setAlpha(255);
            c.restore();
        }
        if (fc < 0.99f) {
            veil.setColor(Ui.alpha(0xFF000000, 0.08f * (1 - fc)));
            c.drawRoundRect(cell, r, r, veil);
        }
        border.setColor(0x14FFFFFF);
        c.drawRoundRect(cell, r, r, border);
        if (f > 0.01f) {
            rim.setShader(null);
            rim.setColor(Ui.alpha(0xFFFFFFFF, 0.4f * fc));
            rim.setStrokeWidth(1.5f * k);
            c.drawRoundRect(cell, r, r, rim);
            rim.setStrokeWidth(2.5f * k);
        }
    }

    // MARK: - Toasts

    void showToast(String text) {
        toasts.add(text);
        announceForAccessibility(text);
        wake();
    }

    /** Advances the toast queue; returns true while a toast fades in or out (animation). */
    private boolean tickToast(long up) {
        if (toast != null && up - toastAt > TOAST_MS) {
            toast = null;
            toastLayer.invalidate();
        }
        if (toast == null && toastPaint != null) {
            String next = toasts.poll();
            if (next != null) {
                toast = layout(next);
                toastAt = up;
                handler.removeCallbacks(toastWake);
                handler.postDelayed(toastWake, Math.max(0, TOAST_MS - 450));
            }
        }
        if (toast == null) return false;
        long age = up - toastAt;
        boolean fading = age < 350 || age > TOAST_MS - 450;
        if (fading) toastLayer.invalidate();
        return fading;
    }

    private void drawToast(Canvas c) {
        if (toast == null) return;
        float age = (SystemClock.uptimeMillis() - toastAt) / 1000f;
        float a = Math.min(Ui.clamp(age / 0.3f), Ui.clamp((TOAST_MS / 1000f - age) / 0.4f));
        if (a <= 0) return;
        float padX = 28 * k, padY = 18 * k, icon = 26 * k, iconW = Symbols.width(getContext(), "bell", icon);
        float tw = toast.getWidth() + iconW + 16 * k, th = toast.getHeight();
        float toastTop = 64 * k - (1 - a) * 16 * k;
        tmp.set((w - tw) / 2f - padX, toastTop, (w + tw) / 2f + padX, toastTop + th + 2 * padY);
        int save = c.saveLayerAlpha(tmp.left - 4, tmp.top - 4, tmp.right + 4, tmp.bottom + 4, Math.round(255 * a));
        scene.glass(c, tmp, Math.min(tmp.height() / 2, 32 * k), SMOKE, 0.55f, 0, 0, 0.02f, 1);
        Symbols.draw(getContext(), c, "bell", tmp.left + padX + iconW / 2, tmp.centerY(), icon, 0xEBFFFFFF);
        c.translate(tmp.left + padX + iconW + 16 * k, tmp.top + padY);
        toast.draw(c);
        c.restoreToCount(save);
    }

    private StaticLayout layout(String text) {
        int max = Math.round(720 * k);
        int width = (int) Math.min(max, Math.ceil(Layout.getDesiredWidth(text, toastPaint)));
        return StaticLayout.Builder.obtain(text, 0, text.length(), toastPaint, Math.max(1, width))
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    /** New notices from the main process (mode switches, the check after the TV boots): those from the last 24 h. */
    private void checkNotices() {
        final Context c = getContext().getApplicationContext();
        LOADER.execute(() -> {
            JSONArray list = HomeMode.state(c).optJSONArray("notices");
            if (list == null) return;
            long seen = ui.getLong("seenNotice", 0), newest = seen;
            long cutoff = System.currentTimeMillis() - 24 * 3600_000L;
            final List<String> fresh = new ArrayList<>();
            for (int i = list.length() - 1; i >= 0; i--) {   // the list comes newest first
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                long at = o.optLong("at");
                if (at <= seen || at < cutoff) continue;
                fresh.add(o.optString("text"));
                newest = Math.max(newest, at);
            }
            if (newest > seen) ui.edit().putLong("seenNotice", newest).apply();
            if (!fresh.isEmpty()) handler.post(() -> { for (String t : fresh) showToast(t); });
        });
    }

    // MARK: - Lists (in the background, so returning to the home screen isn't delayed)

    private void reload() {
        final Context c = getContext().getApplicationContext();
        LOADER.execute(() -> {
            final List<HomeApps.Item> s = HomeApps.shelf(c, true);
            final List<HomeApps.Item> o = HomeApps.others(c);
            handler.post(() -> {
                if (destroyed) return;
                setShelf(s);
                if (!sheetOpen) setOthers(o);
            });
        });
    }

    // MARK: - Keys: only the arrows, OK and Back (system keys pass through to the system)

    boolean onKey(KeyEvent e) {
        lastKeyAt = SystemClock.uptimeMillis();
        ambient.stop();
        wake();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (reordering) return reorderKey(e, down);
        int code = e.getKeyCode();
        if (down && code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER
                && code != KeyEvent.KEYCODE_NUMPAD_ENTER) {
            holdArmed = false;      // another key while OK is held: no move mode
            handler.removeCallbacks(holdStart);
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (down) move(-1, 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) move(1, 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) move(0, -1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) move(0, 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // Opens on release, and only if the press happened here: the release of an OK pressed inside another
                // app opens nothing.
                // Held on a shelf app (~0.5 s): move mode. A timer, since not every remote repeats a held key, or the
                // long-press repeat, whichever comes first; the release after a hold opens nothing.
                if (down) {
                    if (e.getRepeatCount() == 0) {
                        okDown = true;
                        okHeld = false;
                        handler.removeCallbacks(holdStart);
                        holdArmed = canReorder() || (!sheetOpen && zone == Z_CARDS && cardIndex < cards.size());
                        if (holdArmed) handler.postDelayed(holdStart, HOLD_MS);
                    } else if (okDown && holdArmed && e.isLongPress()) {
                        handler.removeCallbacks(holdStart);
                        holdArmed = false;
                        if (zone == Z_CARDS) toggleLike();
                        else startReorder();
                    }
                } else {
                    holdArmed = false;
                    handler.removeCallbacks(holdStart);
                    if (okDown && !okHeld && !e.isCanceled() && spoken.keyClick()) activate();
                    okDown = okHeld = false;
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) back();
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    private void back() {
        if (sheetOpen) {
            closeSheet();
        } else if (zone == Z_EVENING && eveningList) {
            eveningList = false;
            evening.checkFocused = false;
            retarget(false);
        } else if (zone == WIDGETS || zone == Z_EVENING) {
            closeDrawer();
            retarget(false);
        } else if (zone != Z_SHELF) {
            zone = Z_SHELF;
            retarget(false);
        } else {
            return;
        }
        click.move();
    }

    /**
     * Posters 0–7 in a grid of 4 columns, then the shelf's rows (ROW0…) and "All" (ALL); in the open list, its rows.
     * → from a poster in the last column goes to the shelf, ← from the shelf back to the posters. False when nothing moved.
     */
    private boolean moveEvening(int dx, int dy) {
        final int row0 = EveningShelf.ROW0, all = EveningShelf.ALL, cols = EveningShelf.COLS;
        boolean onRow = eveningList || eveningIndex >= row0 && eveningIndex < row0 + evening.rowCount();
        if (onRow && dx > 0 && !evening.checkFocused) {   // → from a cringe row: its "Watched" button
            evening.checkFocused = true;
            drawerDirty = true;
            return true;
        }
        if (onRow && dx < 0 && evening.checkFocused) {
            evening.checkFocused = false;
            drawerDirty = true;
            return true;
        }
        if (eveningList) {
            int next = Math.max(0, Math.min(evening.listCount() - 1, listIndex + dy));
            if (dx != 0 || next == listIndex) return false;
            listIndex = next;
            return true;
        }
        if (eveningIndex == all || dy == 0) evening.checkFocused = false;
        int posters = evening.posterCount(), rows = evening.rowCount(), last = evening.hasAll() ? all : row0 + rows - 1;
        if (eveningIndex < row0) {
            int col = eveningIndex % cols, line = eveningIndex / cols;
            if (dy != 0) {
                if (dy < 0 && line == 0) {
                    leaveEvening();
                    return true;
                }
                if (dy > 0) {
                    if ((line + 1) * cols >= posters) return false;
                    eveningIndex = Math.min(posters - 1, eveningIndex + dy * cols);
                    return true;
                }
                int next = eveningIndex + dy * cols;
                if (next < 0 || next >= posters) return false;
                eveningIndex = next;
                return true;
            }
            int next = eveningIndex + dx;
            if (dx > 0 && (col == cols - 1 || next >= posters)) {
                if (rows == 0) return false;
                eveningIndex = row0 + Math.min(rows - 1, line * 2);   // to the shelf, about level with this row
                return true;
            }
            if (dx < 0 && col == 0) return false;
            eveningIndex = next;
            return true;
        }
        if (dx < 0) {   // back to the posters, the row nearest in height
            if (posters == 0) return false;
            int line = Math.min((posters - 1) / cols, eveningIndex >= row0 + 2 && posters > cols ? 1 : 0);
            eveningIndex = Math.min(posters - 1, line * cols + cols - 1);
            return true;
        }
        if (dx > 0) return false;
        if (rows == 0) {
            if (dy < 0) {
                leaveEvening();
                return true;
            }
            return false;
        }
        int next = eveningIndex + dy;
        if (eveningIndex == all && dy < 0) next = row0 + rows - 1;   // from "All" up to the last row
        else if (dy > 0 && next > row0 + rows - 1) next = evening.hasAll() ? all : eveningIndex;
        if (next < row0) {
            leaveEvening();
            return true;
        }
        if (next > last || next == eveningIndex) return false;
        eveningIndex = next;
        return true;
    }

    private void move(int dx, int dy) {
        if (sheetOpen) {
            moveGrid(dx, dy);
            return;
        }
        if (moveLight(dx, dy)) return;
        switch (zone) {
            case Z_SHELF:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(shelf.size() - 1, shelfIndex + dx));
                    if (next == shelfIndex) return;
                    shelfIndex = next;
                } else if (dy > 0) {
                    if (!drawerHasContent()) return;
                    openDrawer();
                } else {
                    return;
                }
                break;
            case Z_EVENING:
                if (!moveEvening(dx, dy)) return;
                break;
            case WIDGETS: {
                List<Integer> on = widgets();
                int at = on.indexOf(widgetIndex);
                if (dy < 0 || at < 0) {
                    closeDrawer();
                } else if (dx != 0 && talkBack() && at + dx >= 0 && at + dx < on.size()) {
                    widgetIndex = on.get(at + dx);
                } else {
                    return;
                }
                break;
            }
            default:
                return;
        }
        retarget(false);
        click.move();
    }

    private void moveGrid(int dx, int dy) {
        int n = others.size();
        if (n == 0) return;
        int r = gridIndex / COLUMNS, col = gridIndex % COLUMNS;
        int rows = (n + COLUMNS - 1) / COLUMNS;
        int next = gridIndex;
        if (dx != 0) {
            int candidate = gridIndex + dx;
            if (candidate >= 0 && candidate < n && candidate / COLUMNS == r) next = candidate;
        } else {
            int targetRow = r + dy;
            if (targetRow >= 0 && targetRow < rows) next = Math.min(n - 1, targetRow * COLUMNS + col);
        }
        if (next == gridIndex) return;
        gridIndex = next;
        retargetGrid(false);
        click.move();
        gridDirty = true;
    }

    private void activate() {
        wake();
        if (reordering) {   // TalkBack's click while moving an app: drop it
            dropReorder();
            return;
        }
        HomeApps.Item it;
        RectF r;
        if (!sheetOpen && zone == WIDGETS) return;   // a widget is only read
        if (!sheetOpen && zone == Z_EVENING) {
            EveningPicks.Item row = eveningList ? evening.listItem(listIndex) : eveningIndex >= EveningShelf.ROW0 ? evening.at(eveningIndex) : null;
            if (evening.checkFocused && row != null) {   // "Watched": the next tip takes its place
                click.open();
                Evening.get(getContext()).watched(row);
                showToast(Ui.tr("Visto. Aqui vai outro.", "Watched. Here's another one."));
            } else if (eveningList) {
                playEvening(evening.listItem(listIndex));
            } else if (eveningIndex == EveningShelf.ALL) {
                click.open();
                eveningList = true;
                listIndex = 0;
                retarget(false);
            } else {
                playEvening(evening.at(eveningIndex));
            }
            return;
        }
        if (sheetOpen) {
            if (others.isEmpty()) return;
            it = others.get(gridIndex);
            r = focusedCell;
        } else if (zone == Z_TOP) {
            if (topIndex < 3 || topIndex - 3 >= lightButtons.size()) return;
            it = lightButtons.get(topIndex - 3);
            r = topRects[topIndex];
        } else if (zone == Z_CARDS) {
            Recs.Pick p = cardIndex < cards.size() ? cards.get(cardIndex) : null;
            if (onRefresh && News.SHELF_ID.equals(feedKey)) {
                click.open();
                boolean started = News.get(getContext()).refreshNow();
                if (started) waitingRefresh = true;
                showToast(started ? Ui.tr("A procurar notícias…", "Looking for news…") : Ui.tr("Já estou a procurar.", "Already looking."));
                heroDirty = true;
                return;
            }
            if (p == null || p.pkg == null) return;
            if ("news".equals(p.source)) {   // the story itself, in the news feed
                click.open();
                activity.startActivity(new android.content.Intent().setClassName("io.freemytv", NewsActivity.class.getName())
                        .putExtra("story", p.link));
                return;
            }
            if (p.link != null) {   // straight to the title in its app
                click.open();
                try {
                    activity.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(p.link))
                            .setPackage(p.pkg).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                } catch (RuntimeException e) {
                    AppLog.w("couldn't open " + p.link + ": " + e.getMessage());
                }
            }
            it = HomeApps.app(p.pkg, Recs.serviceName(p));
            r = cardRects[0];
        } else {
            if (shelf.isEmpty()) return;
            it = shelf.get(shelfIndex);
            r = tileRects[shelfIndex];
        }
        click.open();
        if (News.SHELF_ID.equals(it.pkg)) {   // the tile and the hero's button: the feed, from the story on top
            Recs.Pick shown = News.SHELF_ID.equals(feedKey) && !cards.isEmpty() ? cards.get(Math.min(cardIndex, cards.size() - 1)) : null;
            android.content.Intent feed = new android.content.Intent().setClassName("io.freemytv", NewsActivity.class.getName());
            if (shown != null && "news".equals(shown.source)) feed.putExtra("story", shown.link);
            activity.startActivity(feed);
            return;
        }
        if (it.kind == HomeApps.ALL_APPS) {
            openSheet();
            return;
        }
        if (it.kind == HomeApps.SLEEP) {
            int minutes = SleepTimer.step(getContext());
            it.label = sleepLabel(minutes);
            showToast(minutes == 0 ? Ui.tr("Timer desligado.", "Sleep timer off.")
                    : Ui.tr("A TV desliga em ", "The TV will sleep in ") + minutes + Ui.tr(" min.", " min."));
            statusDirty = true;
            return;
        }
        if (it.kind == HomeApps.INPUTS) {
            openDrawer();
            retarget(false);
            return;
        }
        boolean opened = HomeApps.open(activity, it, this, Math.round(r.left), Math.round(r.top),
                Math.round(r.width()), Math.round(r.height()));
        if (!opened) showToast(Ui.tr("Não deu para abrir ", "Couldn't open ") + it.label + ".");
    }

    // MARK: - Moving apps on the shelf

    private boolean canReorder() {
        if (sheetOpen || zone != Z_SHELF || shelfIndex >= shelf.size() || shelf.size() < 2) return false;
        HomeApps.Item it = shelf.get(shelfIndex);
        return it.kind == HomeApps.APP && it.pkg != null;
    }

    private void startReorder() {
        handler.removeCallbacks(holdStart);
        holdArmed = false;
        if (reordering || !canReorder()) return;
        wake();
        reordering = reorderAnim = okHeld = true;
        reorderOrigin = new ArrayList<>(shelf);
        liftIndex = shelfIndex;
        reorderAt = SystemClock.uptimeMillis();
        moveLift.target = 1;
        click.open();
        showToast(Ui.tr("← → para mover · OK para soltar · Voltar para cancelar",
                "← → to move · OK to drop · Back to cancel"));
        retarget(false);    // TalkBack reads "Moving <app>, position i of n"
    }

    /** Keys while moving an app: nothing else on the home screen gets them (system keys still go to the system). */
    private boolean reorderKey(KeyEvent e, boolean down) {
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) shiftReorder(e.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // The press that lifted the app is still held: its repeats and release do nothing; a new press drops it.
                if (down && e.getRepeatCount() == 0) {
                    okDown = okHeld = false;
                    dropReorder();
                } else if (!down) {
                    okDown = okHeld = false;
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) {
                        cancelReorder(false);
                        click.move();
                    }
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    /** Swaps the lifted app with its neighbor; both slide from where they are to their new slots. */
    private void shiftReorder(int dx) {
        int i = shelfIndex, j = i + dx;
        if (j < 0 || j >= shelf.size()) return;
        HomeApps.Item it = shelf.get(i);
        shelf.set(i, shelf.get(j));
        shelf.set(j, it);
        Spring f = tileFocus[i];
        tileFocus[i] = tileFocus[j];
        tileFocus[j] = f;
        Spring s = tileSlide[i];
        tileSlide[i] = tileSlide[j];
        tileSlide[j] = s;
        float d = tileRects[i].left - tileRects[j].left;
        tileSlide[j].value += d;
        tileSlide[i].value -= d;
        if (tileShaders.length == shelf.size()) {
            LinearGradient g = tileShaders[i];
            tileShaders[i] = tileShaders[j];
            tileShaders[j] = g;
        }
        shelfIndex = liftIndex = j;
        reorderAnim = true;
        wake();
        retarget(false);
        click.move();
    }

    /** OK: drops the app where it is and saves the shelf's new order. */
    private void dropReorder() {
        if (!reordering) return;
        reordering = false;
        moveLift.target = 0;
        boolean changed = false;
        for (int i = 0; i < shelf.size() && !changed; i++) changed = shelf.get(i) != reorderOrigin.get(i);
        reorderOrigin = null;
        click.open();
        retarget(false);
        if (!changed) return;
        final List<String> order = new ArrayList<>();
        for (HomeApps.Item it : shelf) order.add(it.pkg);
        final Context c = getContext().getApplicationContext();
        LOADER.execute(() -> {
            // The saved list may hold more than the shelf shows (apps not installed, past the limit): the shown ones
            // take their new order in the same slots, the others stay where they were.
            List<String> all = HomeApps.shelfPackages(c), out = new ArrayList<>(all);
            int next = 0;
            for (int s = 0; s < out.size() && next < order.size(); s++) {
                if (order.contains(out.get(s))) out.set(s, order.get(next++));
            }
            if (next < order.size()) {
                out = new ArrayList<>(order);
                for (String p : all) if (!order.contains(p)) out.add(p);
            }
            final List<String> save = out;
            handler.post(() -> Prefs.setShelf(save));
        });
    }

    /** Back, or leaving the home screen: the original order comes back (sliding, unless `snap`). */
    private void cancelReorder(boolean snap) {
        if (!reordering && !reorderAnim) return;
        if (reordering) {
            reordering = false;
            moveLift.target = 0;
            int n = shelf.size();
            if (reorderOrigin != null && reorderOrigin.size() == n) {
                HomeApps.Item lifted = shelf.get(shelfIndex);
                Spring[] focus = new Spring[n], slide = new Spring[n];
                LinearGradient[] shaders = tileShaders.length == n ? new LinearGradient[n] : tileShaders;
                for (int a = 0; a < n; a++) {
                    int b = shelf.indexOf(reorderOrigin.get(a));
                    focus[a] = tileFocus[b];
                    slide[a] = tileSlide[b];
                    slide[a].value += tileRects[b].left - tileRects[a].left;
                    if (shaders != tileShaders) shaders[a] = tileShaders[b];
                }
                shelf = reorderOrigin;
                tileFocus = focus;
                tileSlide = slide;
                tileShaders = shaders;
                shelfIndex = liftIndex = shelf.indexOf(lifted);
            }
            reorderOrigin = null;
            retarget(snap);
        }
        if (snap) {
            moveLift.snap(0);
            for (Spring s : tileSlide) s.snap(0);
            wiggle = 0;
            liftIndex = -1;
            reorderAnim = false;
            tilesDirty = true;
        } else {
            wake();
        }
    }

    /** One frame of the move: the slides, the lift and the wiggle. Returns true while any of them moves. */
    private boolean stepReorder(float dt, long up) {
        boolean moving = step(tileSlide, dt) | moveLift.step(dt);
        if (reordering || moveLift.value > 0.001f) {
            wiggle = WIGGLE_DEG * (float) Math.sin((up - reorderAt) * (2 * Math.PI / WIGGLE_MS));
            moving = true;
        } else {
            wiggle = 0;
        }
        reorderAnim = moving;
        return moving;
    }

    // MARK: - TalkBack: every reachable item as a virtual node (Spoken). Id = group * 1000 + index + 1.

    /** The drawer's weather (0) and quotes (1) cards: read by TalkBack, never focused by the remote. */
    private static final int GRID = 9, WIDGETS = 8;

    private static int a11yId(int group, int index) {
        return group * 1000 + index + 1;
    }

    @Override public AccessibilityNodeProvider getAccessibilityNodeProvider() {
        return spoken;
    }

    // The assistant asks for the screen's contents when it opens; built from the TalkBack nodes, an item that moved
    // meanwhile comes back null and Android crashes on it. The assistant doesn't need them.
    @Override public void onProvideVirtualStructure(android.view.ViewStructure structure) {
    }

    private void a11yItems(List<Integer> out) {
        if (sheetOpen) {
            for (int i = 0; i < others.size(); i++) out.add(a11yId(GRID, i));
            return;
        }
        for (int i = 3; i < 3 + lightButtons.size(); i++) out.add(a11yId(Z_TOP, i));
        if (canFocusCards()) out.add(a11yId(Z_CARDS, Math.max(0, Math.min(cardIndex, cards.size() - 1))));
        for (int i = 0; i < shelf.size(); i++) out.add(a11yId(Z_SHELF, i));
        if (drawerOpen && eveningShown()) {
            if (eveningList) {
                for (int i = 0; i < evening.listCount(); i++) out.add(a11yId(Z_EVENING, 100 + i));
            } else {
                for (int i = 0; i < evening.posterCount(); i++) out.add(a11yId(Z_EVENING, i));
                for (int i = 0; i < evening.rowCount(); i++) out.add(a11yId(Z_EVENING, EveningShelf.ROW0 + i));
                if (evening.hasAll()) out.add(a11yId(Z_EVENING, EveningShelf.ALL));
            }
        }
        if (drawerOpen && !eveningShown() && Prefs.weather()) out.add(a11yId(WIDGETS, 0));
        if (drawerOpen && !eveningShown() && Prefs.quotes() && HomeData.active().length > 0) out.add(a11yId(WIDGETS, 1));
    }

    private String a11yText(int id) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        switch (group) {
            case GRID:
                if (i >= others.size()) return "";
                return label(others, i) + ", " + (i + 1) + Ui.tr(" de ", " of ") + others.size();
            case Z_TOP:
                return i >= 3 ? label(lightButtons, i - 3) : "";
            case Z_CARDS: return i < cards.size() ? pickText(cards.get(i)) : "";
            case Z_SHELF:
                if (reordering && i == shelfIndex) {
                    return Ui.tr("Movendo ", "Moving ", "Moviendo ") + label(shelf, i)
                            + Ui.tr(", posição ", ", position ", ", posición ") + (i + 1) + Ui.tr(" de ", " of ") + shelf.size();
                }
                return label(shelf, i);
            case Z_EVENING: {
                if (!eveningShown()) return "";
                if (i >= 100) {
                    EveningPicks.Item p = evening.listItem(i - 100);
                    return p == null ? "" : eveningItemText(p);
                }
                if (i == EveningShelf.ALL) return String.format(Ui.tr("Todas as %d dicas", "All %d tips"), evening.listCount());
                EveningPicks.Item p = evening.at(i);
                return p == null ? "" : eveningItemText(p);
            }
            case WIDGETS: return i == 0 ? weatherText() : quotesText();
            default: return "";
        }
    }

    private static String eveningItemText(EveningPicks.Item p) {
        if (p == null) return "";
        return (p.title == null ? "" : p.title) + (p.why != null && !p.why.isEmpty() ? ", " + p.why : "");
    }

    /**
     * Where the item is now. Items off screen (the sheet's hidden rows, the top while the drawer is open) get a thin
     * strip at that edge, so TalkBack's arrows can still reach them; going there brings them in.
     */
    private boolean a11yBounds(int id, Rect out) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        float dy;
        switch (group) {
            case GRID: {
                if (!sheetOpen || i >= others.size()) return false;
                float gridWidth = COLUMNS * GRID_W + (COLUMNS - 1) * GRID_GAP;
                float x = ((1920 - gridWidth) / 2 + (i % COLUMNS) * (GRID_W + GRID_GAP)) * k;
                float y = (GRID_TOP + (i / COLUMNS - scroll.target) * GRID_ROW) * k;
                a11yRect.set(x, y, x + GRID_W * k, y + GRID_H * k);
                dy = 0;
                break;
            }
            case Z_TOP:
                if (i < 3 || i >= 3 + lightButtons.size()) return false;
                a11yRect.set(topRects[i]);
                dy = status.getTranslationY();
                break;
            case Z_CARDS:
                if (!canFocusCards() || i >= cards.size()) return false;
                RectF anchor = onRefresh && News.SHELF_ID.equals(feedKey) ? refreshRect : pillRect;
                a11yRect.set(anchor.isEmpty() ? cardRects[Math.min(i, cardRects.length - 1)] : anchor);
                dy = heroLayer.getTranslationY();
                break;
            case Z_SHELF:
                if (i >= tileRects.length) return false;
                a11yRect.set(tileRects[i]);
                dy = tiles.getTranslationY();
                break;
            case Z_EVENING:
                if (!drawerOpen || !eveningShown()) return false;
                if (i >= 100) {
                    int idx = i - 100;
                    if (!eveningList || idx >= evening.listCount()) return false;
                    a11yRect.set(evening.listRectOf(idx));
                } else if (i == EveningShelf.ALL) {
                    if (!evening.hasAll()) return false;
                    a11yRect.set(evening.rectOf(i));
                } else if (i >= EveningShelf.ROW0) {
                    if (i - EveningShelf.ROW0 >= evening.rowCount()) return false;
                    a11yRect.set(evening.rectOf(i));
                } else {
                    if (i >= evening.posterCount()) return false;
                    a11yRect.set(evening.rectOf(i));
                }
                dy = 0;
                break;
            case WIDGETS:
                if (!drawerOpen || eveningShown()) return false;
                a11yRect.set(i == 0 ? weatherCard : quotesCard);
                dy = 0;
                break;
            default:
                return false;
        }
        a11yRect.offset(0, dy);
        float edge = 24 * k;
        if (a11yRect.top >= h - edge) a11yRect.set(a11yRect.left, h - edge, a11yRect.right, h);
        else if (a11yRect.bottom <= edge) a11yRect.set(a11yRect.left, 0, a11yRect.right, edge);
        a11yRect.round(out);
        return out.width() > 0 && out.height() > 0;
    }

    private int a11yFocused() {
        if (sheetOpen) return others.isEmpty() ? -1 : a11yId(GRID, gridIndex);
        switch (zone) {
            case Z_TOP: return a11yId(Z_TOP, topIndex);
            case Z_CARDS: return canFocusCards() && cardIndex < cards.size() ? a11yId(Z_CARDS, cardIndex) : -1;
            case Z_SHELF: return shelf.isEmpty() ? -1 : a11yId(Z_SHELF, shelfIndex);
            case Z_EVENING: return eveningShown() ? a11yId(Z_EVENING, eveningList ? 100 + listIndex : eveningIndex) : -1;
            case WIDGETS: return a11yId(WIDGETS, widgetIndex);
            default: return -1;
        }
    }

    /** The drawer's widgets that are on (0 weather, 1 quotes), with the drawer open. */
    private List<Integer> widgets() {
        List<Integer> out = new ArrayList<>();
        if (!drawerOpen || eveningShown()) return out;
        if (Prefs.weather()) out.add(0);
        if (Prefs.quotes() && HomeData.active().length > 0) out.add(1);
        return out;
    }

    /** A spoken-feedback service (TalkBack) is on. */
    private boolean talkBack() {
        AccessibilityManager am = (AccessibilityManager) getContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
        return am != null && am.isEnabled()
                && !am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isEmpty();
    }

    /** TalkBack moved to an item: the remote's focus goes there (opening or closing the drawer on the way). */
    private void a11yFocus(int id) {
        wake();
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        if (group == GRID) {
            if (!sheetOpen || i >= others.size()) return;
            gridIndex = i;
            retargetGrid(false);
            gridDirty = true;
            click.move();
            return;
        }
        if (sheetOpen || reordering) return;
        switch (group) {
            case Z_EVENING:
                if (!eveningShown()) return;
                if (!drawerOpen) openDrawer();
                if (i >= 100) {
                    int idx = i - 100;
                    if (idx >= evening.listCount()) return;
                    eveningList = true;
                    listIndex = idx;
                } else {
                    eveningList = false;
                    if (i == EveningShelf.ALL) {
                        if (!evening.hasAll()) return;
                    } else if (i >= EveningShelf.ROW0) {
                        if (i - EveningShelf.ROW0 >= evening.rowCount()) return;
                    } else if (i >= evening.posterCount()) {
                        return;
                    }
                    eveningIndex = i;
                }
                break;
            case WIDGETS:
                if (!widgets().contains(i)) return;
                widgetIndex = i;
                break;
            case Z_TOP:
                if (i < 3 || i >= 3 + lightButtons.size()) return;
                if (drawerOpen) closeDrawer();
                topIndex = i;
                break;
            case Z_CARDS:
                if (!canFocusCards() || i >= cards.size()) return;
                if (drawerOpen) closeDrawer();
                cardIndex = i;
                showCurrentPick();
                break;
            case Z_SHELF:
                if (i >= shelf.size()) return;
                if (drawerOpen) closeDrawer();
                shelfIndex = i;
                break;
            default:
                return;
        }
        zone = group;
        retarget(false);
        click.move();
    }

    private static String label(List<HomeApps.Item> list, int i) {
        return i >= 0 && i < list.size() && list.get(i).label != null ? list.get(i).label : "";
    }

    /** A recommendation: title, details and the app that plays it. */
    private static String pickText(Recs.Pick p) {
        if (p == null) return "";
        StringBuilder s = new StringBuilder(p.title == null ? "" : p.title);
        if (p.meta != null && !p.meta.isEmpty()) s.append(", ").append(p.meta);
        String app = Recs.serviceName(p);
        if (app != null && !app.isEmpty()) s.append(". App: ").append(app);
        return s.toString();
    }

    /** The weather card as TalkBack reads it: what it shows, in the same words and units. */
    private String weatherText() {
        StringBuilder s = new StringBuilder(Prefs.city().isEmpty() ? Ui.tr("Clima", "Weather") : Prefs.city());
        HomeData.Weather wx = data.weather;
        if (Double.isNaN(wx.temp)) return s.append(". ").append(Ui.tr("Sem dados do clima agora.", "No weather data right now.")).toString();
        s.append(". ").append(HomeData.degrees(wx.temp)).append(", ").append(HomeData.condition(wx.code, wx.isDay))
                .append(Ui.tr(". Máxima ", ". High ")).append(HomeData.degrees(wx.max))
                .append(Ui.tr(", mínima ", ", low ")).append(HomeData.degrees(wx.min)).append('.');
        int hours = Math.min(6, wx.hours.size());
        if (hours > 0) s.append(Ui.tr(" Próximas horas: ", " Next hours: "));
        for (int i = 0; i < hours; i++) {
            s.append(HomeData.hour(wx.hours.get(i))).append(' ').append(HomeData.degrees(wx.hourTemp.get(i))).append(i < hours - 1 ? ", " : ".");
        }
        if (wx.sunrise != 0) s.append(Ui.tr(" Nascer do sol ", " Sunrise ")).append(Ui.time(wx.sunrise)).append('.');
        if (wx.sunset != 0) s.append(Ui.tr(" Pôr do sol ", " Sunset ")).append(Ui.time(wx.sunset)).append('.');
        return s.toString();
    }

    /** The quotes card as TalkBack reads it: each coin with its price and 24 h change. */
    private String quotesText() {
        StringBuilder s = new StringBuilder(Ui.tr("Cotações", "Crypto"));
        String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
        s.append(", ").append(stale.isEmpty() ? Ui.tr("variação em 24 h", "24h change") : Ui.tr("de ", "", "de ") + stale).append('.');
        for (int i : HomeData.active()) {
            s.append(' ').append(HomeData.coinName(i)).append(' ').append(HomeData.brl(data.prices[i]));
            if (!Double.isNaN(data.changes[i])) s.append(", ").append(HomeData.change(data.changes[i]));
            s.append('.');
        }
        return s.toString();
    }

    // MARK: - Light design: title, tabs, cards and icon-only buttons

    private boolean canFocusCards() {
        return picksOn() && !cards.isEmpty() && !Recs.NATURE.equals(feedKey) && !Recs.MEMES.equals(feedKey);
    }

    private void layoutLight() {
        if (hTitle == null) return;
        for (int i = 0; i < 3; i++) topRects[i].setEmpty();
        float b = BUTTON * k, pad = (CAPSULE_H - BUTTON) / 2 * k, right = CONTENT_R * k - pad, cy = (CAPSULE_TOP + CAPSULE_H / 2) * k;
        for (int i = lightButtons.size() - 1; i >= 0; i--) {
            topRects[3 + i].set(right - b, cy - b / 2, right, cy + b / 2);
            right -= b + 8 * k;
        }
        // The picks are the photo itself; cardRects only anchor the fallback focus area.
        for (int i = 0; i < 3; i++) cardRects[i].set(MARGIN * k, 446 * k, MARGIN * k + 340 * k, (446 + H_PILL_H) * k);
        heroDirty = statusDirty = true;
    }

    /** The three cards of the current feed and the background taken from the first one. */
    private void updateCards() {
        List<Recs.Pick> list = News.SHELF_ID.equals(feedKey) ? News.get(getContext()).picks() : feedKey != null ? recs.feed(feedKey) : recs.main();
        if (!samePicks(list, cards)) {
            Recs.Pick shown = cards.isEmpty() ? null : cards.get(Math.min(cardIndex, cards.size() - 1));
            cards = list;
            int keep = shown == null ? -1 : indexOf(list, shown);
            cardIndex = keep >= 0 ? keep : Math.min(cardIndex, Math.max(0, list.size() - 1));
            if (zone == Z_CARDS && !canFocusCards()) {
                zone = Z_SHELF;
                retarget(false);
            }
        }
        markLiked();
        showCurrentPick();
        heroDirty = true;
        spoken.focusMoved();    // new picks under the focused card
    }

    private void markLiked() {
        heroKey = "";   // the title is laid out again, with or without the heart
    }

    private static int indexOf(List<Recs.Pick> list, Recs.Pick p) {
        for (int i = 0; i < list.size(); i++) if (Recs.key(list.get(i)).equals(Recs.key(p))) return i;
        return -1;
    }

    /** The shown pick's photo as the background; its neighbors preloaded, so ← → is instant. */
    private void showCurrentPick() {
        if (cards.isEmpty()) {
            showBackdrop(null);
            heroDirty = true;
            return;
        }
        cardIndex = Math.max(0, Math.min(cardIndex, cards.size() - 1));
        shownAt = SystemClock.uptimeMillis();
        Backdrop b = recs.backdrop(cards.get(cardIndex));
        if (cardIndex + 1 < cards.size()) recs.backdrop(cards.get(cardIndex + 1));
        if (cardIndex > 0) recs.backdrop(cards.get(cardIndex - 1));
        if (b != null) showBackdrop(b);
        else if (cards.get(cardIndex).backdrop == null) showBackdrop(null);   // no picture (a news story): not the last one's
        heroDirty = true;
    }

    /** Moving along the dock: an app with its own picks (KINO.WATCH, Kinopoisk) takes over the top, as on Apple TV. */
    private void syncFeed() {
        if (sheetOpen || zone != Z_SHELF || shelf.isEmpty()) return;
        HomeApps.Item it = shelf.get(Math.min(shelfIndex, shelf.size() - 1));
        String want = it.pkg != null && it.pkg.contains("vpn") && recs.hasFeed(Recs.NATURE) ? Recs.NATURE
                : ReelsActivity.SHELF_ID.equals(it.pkg) && recs.hasFeed(Recs.MEMES) ? Recs.MEMES
                : News.SHELF_ID.equals(it.pkg) && News.get(getContext()).unreadCount() > 0 ? News.SHELF_ID
                : it.pkg != null && recs.hasFeed(it.pkg) ? it.pkg : null;
        if (want == null ? feedKey == null : want.equals(feedKey)) return;
        if (!cards.isEmpty()) feedShown.put(String.valueOf(feedKey), Recs.key(cards.get(Math.min(cardIndex, cards.size() - 1))));
        feedKey = want;
        cardIndex = 0;
        onRefresh = false;
        cards = new ArrayList<>();
        updateCards();
        String back = feedShown.get(String.valueOf(feedKey));
        for (int i = 0; back != null && i < cards.size(); i++) {
            if (Recs.key(cards.get(i)).equals(back)) {
                cardIndex = i;
                showCurrentPick();
                break;
            }
        }
    }

    /** Held OK on a pick: liked (or not anymore). The next picks start from what you like. */
    private void toggleLike() {
        okHeld = true;
        Recs.Pick p = cardIndex < cards.size() ? cards.get(cardIndex) : null;
        if (p == null) return;
        if (p.source != null) {   // a feed's pick (KINO.WATCH, YouTube, photos): likes steer only TMDB's picks
            showToast(Ui.tr("Curtidas valem só para as sugestões do TMDB.", "Likes only steer the TMDB picks."));
            wake();
            return;
        }
        boolean liked = Prefs.toggleLike(Recs.key(p));   // the next picks list takes it in (Recs' stamp holds the likes)
        markLiked();
        heroDirty = true;
        click.open();
        showToast(liked ? Ui.tr("Curtido: as sugestões vão partir disso.", "Liked: picks will start from it.")
                : Ui.tr("Removido dos curtidos.", "Removed from liked."));
        wake();
    }

    private void drawLightSky(Canvas c) {
        long up = SystemClock.uptimeMillis();
        float e = bgFadeAt == 0 ? 1 : fadeEase(bgFadeAt, up);
        boolean fading = bgFadeAt != 0;
        // Drawer open: the background lightens (by day) or darkens (at night), as a filter on the drawing itself.
        android.graphics.ColorFilter v = veil(tone(0.32f, 0.42f) * Ui.clamp(drawer.value), blend(0xFFFFFFFF, 0xFF000000, Math.max(night, dark())));
        if (bgTo == null || (fading && bgFrom == null)) {
            if (lightGradient == null) lightGradient = new LinearGradient(0, 0, 0, h, 0xFFF5F5F7, 0xFFE2E2E7, Shader.TileMode.CLAMP);
            if (nightGradient == null) nightGradient = new LinearGradient(0, 0, 0, h, 0xFF1C1C1E, 0xFF0B0B0D, Shader.TileMode.CLAMP);
            float skyDark = Math.max(night, dark());
            fill.setColorFilter(v);
            fill.setColor(0xFF000000);
            if (skyDark < 0.999f) {
                fill.setShader(lightGradient);
                c.drawRect(screen, fill);
            }
            if (skyDark > 0.001f) {
                fill.setShader(nightGradient);
                fill.setAlpha(Math.round(255 * skyDark));
                c.drawRect(screen, fill);
                fill.setAlpha(255);
            }
            fill.setShader(null);
            fill.setColorFilter(null);
        }
        imagePaint.setColorFilter(v);
        if (fading && bgFrom != null) drawLightImage(c, bgFrom, bgTo == null ? 1 - e : 1);
        if (bgTo != null) drawLightImage(c, bgTo, fading ? e : 1);
        imagePaint.setColorFilter(null);
        // The drawer's own background (a dark abstract gradient, Unsplash: Codioful) fades in over the photo as it opens
        float d = Ui.clamp(drawer.value);
        if (drawerBg != null && d > 0.004f) {
            imagePaint.setAlpha(Math.round(255 * d));
            c.drawBitmap(drawerBg, null, screen, imagePaint);
            imagePaint.setAlpha(255);
        }
    }

    private volatile boolean loadingDrawerBg;
    private Bitmap drawerBg;

    /** Loads the drawer's background once, off the UI thread, at the screen's size. */
    private void loadDrawerBg() {
        if (drawerBg != null || loadingDrawerBg || destroyed) return;
        loadingDrawerBg = true;
        final android.content.Context ctx = getContext().getApplicationContext();
        new Thread(() -> {
            Bitmap hw = null;
            try (java.io.InputStream in = ctx.getAssets().open("drawer-bg.jpg")) {
                Bitmap b = android.graphics.BitmapFactory.decodeStream(in);
                if (b != null) hw = Backdrop.gpu(b);   // one texture, nothing held in the process
            } catch (Exception e) {
                AppLog.w("drawer background: " + e.getMessage());
            } finally {
                final Bitmap ready = hw;
                handler.post(() -> {
                    loadingDrawerBg = false;
                    if (destroyed) {
                        if (ready != null && !ready.isRecycled()) ready.recycle();
                        return;
                    }
                    if (ready != null) {
                        drawerBg = ready;
                        sky.invalidate();
                    }
                });
            }
        }, "drawer-bg").start();
    }

    private void drawLightImage(Canvas c, Backdrop b, float alpha) {
        if (b.image != null) {
            drawImage(c, b.image, alpha);
            if (night > 0.001f) {   // after sunset the photo dims
                fill.setShader(null);
                fill.setColor(Ui.alpha(0xFF000000, 0.42f * night * Math.min(1, alpha)));
                c.drawRect(screen, fill);
            }
            return;
        }
        if (night < 0.999f || b.nightImage == null) drawImage(c, b.lightImage, alpha);
        if (night > 0.001f) drawImage(c, b.nightImage, alpha * night);
    }

    private void drawLightTop(Canvas c) {
        applyTone();
        if (!picksOn() || cards.isEmpty()) {
            drawClock(c);
            if (HomeData.coinCount() > 0) drawQuotes(c);
            if (!npText.isEmpty()) drawNowPlaying(c);
            return;
        }
        int index = Math.min(cardIndex, cards.size() - 1);
        Recs.Pick p = cards.get(index);
        // (checked by identity, no string built each frame: heroKey "" means "lay it out again")
        if (heroKey.isEmpty() || p != heroPick || !Ui.language.equals(heroLanguage) || !TextUtils.equals(p.meta, heroPickMeta)) {
            heroKey = "laid out";
            heroPick = p;
            heroLanguage = Ui.language;
            heroPickMeta = p.meta;
            boolean liked = Prefs.likes().contains(Recs.key(p));
            // A long title goes on two lines, a bit smaller (cut with "…" after the second).
            String full = (liked ? "♥ " : "") + p.title;
            hTitle.setTextSize(88 * k);
            float fit = 1120 * k;
            heroTitle2 = null;
            heroShift = 0;
            heroTitleText = full;
            if (hTitle.measureText(full) > fit) {
                hTitle.setTextSize(70 * k);
                hTitleLayoutPaint.set(hTitle);
                heroTitle2 = StaticLayout.Builder.obtain(full, 0, full.length(), hTitleLayoutPaint, Math.round(fit))
                        .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build();
                if (heroTitle2.getLineCount() > 1) heroShift = heroTitle2.getLineBaseline(1) - heroTitle2.getLineBaseline(0);
            }
            fitPaint.set(hEyebrow);
            String rawMeta = p.meta == null ? "" : p.meta.trim().toUpperCase(Ui.locale());
            heroMetaText = p.meta == null ? "" : p.meta;
            heroEyebrowText = rawMeta.isEmpty() ? "" : TextUtils.ellipsize(rawMeta, fitPaint, 900 * k, TextUtils.TruncateAt.END).toString();
            heroPlot = plotLayout(p.plot, heroShift);
            heroPillText = "news".equals(p.source) ? Ui.tr("Ler", "Read") : Ui.tr("Assistir", "Watch");
        }
        float x = MARGIN * k;
        if (Recs.NATURE.equals(p.source) || Recs.MEMES.equals(p.source)) {   // the VPN's and Reels' tiles: only the picture
            if (!npText.isEmpty()) drawNowPlaying(c);
            return;
        }
        float dy = heroShift;
        if (!heroEyebrowText.isEmpty()) {
            float ew = hEyebrow.measureText(heroEyebrowText), eph = H_EYEBROW_H * k;
            tmp.set(x, H_EYEBROW_TOP * k, x + ew + 28 * k, H_EYEBROW_TOP * k + eph);
            fill.setShader(null);
            fill.setColor(0x14FFFFFF);
            c.drawRoundRect(tmp, eph / 2, eph / 2, fill);
            border.setShader(null);
            border.setStrokeWidth(k);
            border.setColor(0x1FFFFFFF);
            c.drawRoundRect(tmp, eph / 2, eph / 2, border);
            c.drawText(heroEyebrowText, tmp.left + 14 * k, tmp.centerY() + Ui.halfCap(hEyebrow), hEyebrow);
        }
        if (heroTitle2 != null) {
            c.save();
            c.translate(x, H_TITLE_BASE * k - heroTitle2.getLineBaseline(0));
            heroTitle2.draw(c);
            c.restore();
        } else {
            c.drawText(heroTitleText, x - Ui.leftBearing(hTitle, heroTitleText), H_TITLE_BASE * k, hTitle);
        }
        if (heroPlot != null) {
            c.save();
            c.translate(x, H_PLOT_TOP * k + dy);
            heroPlot.draw(c);
            c.restore();
        }
        // Island Pill CTA ("Watch" / "Read") with Button-in-Button Play orb.
        float ctaTop = heroPlot == null ? (320 * k + dy) : (H_PLOT_TOP * k + dy + heroPlot.getHeight() + 28 * k);
        float maxCtaTop = (L_PLATTER_TOP - (npText.isEmpty() ? 36 : 112) - H_PILL_H) * k;
        ctaTop = Math.min(ctaTop, maxCtaTop);
        float focus = 0;
        for (Spring s : cardFocus) focus = Math.max(focus, Ui.clamp(s.value));
        boolean news = "news".equals(p.source) && News.SHELF_ID.equals(feedKey);
        float f = news && onRefresh ? 0 : focus;
        float orb = 44 * k, padL = 28 * k, gap = 16 * k, padR = 10 * k, ph = H_PILL_H * k;
        float pw = padL + hPill.measureText(heroPillText) + gap + orb + padR;
        float sc = 1 + 0.04f * f;
        pillRect.set(x, ctaTop, x + pw, ctaTop + ph);
        cell.set(pillRect.left, pillRect.centerY() - ph * sc / 2, pillRect.left + pw * sc, pillRect.centerY() + ph * sc / 2);
        float rr = cell.height() / 2f;
        tmp.set(cell);
        tmp.offset(0, (8 + 6 * f) * k);
        shadow.setColor(Ui.alpha(0xFF000000, 0.28f + 0.14f * f));
        shadows.draw(c, tmp, rr, SHADOW_BLUR * k, shadow);
        scene.liquid(c, cell, rr, SMOKE, 0.54f, 0.01f, 12 * k, 8 * k, 0.45f, 1 - f);
        if (f > 0.01f) {
            fill.setShader(null);
            fill.setColor(Ui.alpha(0xF0F5F5F7, f));
            c.drawRoundRect(cell, rr, rr, fill);
        }
        int ink = blend(WHITE, 0xFF0E0E11, f);
        c.save();
        c.scale(sc, sc, cell.left, cell.centerY());
        float mid = pillRect.centerY() + (pillCap + pillX) / 4;
        hPill.setColor(ink);
        c.drawText(heroPillText, pillRect.left + padL, mid, hPill);
        float ocx = pillRect.right - padR - orb / 2, ocy = pillRect.centerY();
        fill.setShader(null);
        fill.setColor(blend(0x22FFFFFF, 0x1A0E0E11, f));
        c.drawCircle(ocx, ocy, orb / 2, fill);
        Symbols.draw(getContext(), c, "play", ocx + k, ocy, 19 * k, ink);
        c.restore();
        hPill.setColor(WHITE);
        float pagerX = pillRect.right + 24 * k;
        if (news) {
            drawRefresh(c, pillRect.right + 16 * k, pillRect.top, onRefresh ? focus : 0, mid - pillRect.centerY());
            pagerX = refreshRect.right + 24 * k;
        }
        drawPager(c, pagerX, index, pillRect.centerY());
        if (!npText.isEmpty()) drawNowPlaying(c);
    }

    /** The news hero's second button, "Refresh" ("Refreshing…" while it collects), styled as an Island Pill. */
    private void drawRefresh(Canvas c, float left, float top, float f, float midOffset) {
        String label = News.get(getContext()).busy() ? Ui.tr("A atualizar…", "Refreshing…") : Ui.tr("Atualizar", "Refresh");
        float orb = 44 * k, padL = 28 * k, gap = 16 * k, padR = 10 * k, ph = H_PILL_H * k;
        float pw = padL + hPill.measureText(label) + gap + orb + padR;
        float sc = 1 + 0.04f * f;
        refreshRect.set(left, top, left + pw, top + ph);
        cell.set(refreshRect.left, refreshRect.centerY() - ph * sc / 2, refreshRect.left + pw * sc, refreshRect.centerY() + ph * sc / 2);
        float rr = cell.height() / 2f;
        tmp.set(cell);
        tmp.offset(0, (8 + 6 * f) * k);
        shadow.setColor(Ui.alpha(0xFF000000, 0.28f + 0.14f * f));
        shadows.draw(c, tmp, rr, SHADOW_BLUR * k, shadow);
        scene.liquid(c, cell, rr, SMOKE, 0.54f, 0.01f, 12 * k, 8 * k, 0.45f, 1 - f);
        if (f > 0.01f) {
            fill.setShader(null);
            fill.setColor(Ui.alpha(0xF0F5F5F7, f));
            c.drawRoundRect(cell, rr, rr, fill);
        }
        int ink = blend(WHITE, 0xFF0E0E11, f);
        float mid = refreshRect.centerY() + midOffset;
        c.save();
        c.scale(sc, sc, cell.left, cell.centerY());
        hPill.setColor(ink);
        c.drawText(label, refreshRect.left + padL, mid, hPill);
        float ocx = refreshRect.right - padR - orb / 2, ocy = refreshRect.centerY();
        fill.setShader(null);
        fill.setColor(blend(0x22FFFFFF, 0x1A0E0E11, f));
        c.drawCircle(ocx, ocy, orb / 2, fill);
        Symbols.draw(getContext(), c, "sync", ocx, ocy, 20 * k, ink);
        c.restore();
        hPill.setColor(WHITE);
    }

    /** Compact segmented progress track + tabular index (e.g. "01 / 12") next to the CTA pill. */
    private void drawPager(Canvas c, float x, int index, float cy) {
        int n = cards.size();
        if (n < 2) return;
        float tw = 72 * k, th = 3 * k;
        tmp.set(x, cy - th / 2, x + tw, cy + th / 2);
        fill.setShader(null);
        fill.setColor(0x2EFFFFFF);
        c.drawRoundRect(tmp, th / 2, th / 2, fill);
        float frac = (index + 1f) / n;
        float fw = Math.max(8 * k, tw * frac);
        tmp.set(x, cy - th / 2, x + fw, cy + th / 2);
        fill.setColor(0xE6FFFFFF);
        c.drawRoundRect(tmp, th / 2, th / 2, fill);
        if (index != pagerAt || n != pagerOf) {
            pagerAt = index;
            pagerOf = n;
            pagerText = String.format(java.util.Locale.US, "%02d / %02d", index + 1, n);
        }
        c.drawText(pagerText, x + tw + 14 * k, cy + Ui.halfCap(pagerCount), pagerCount);
    }

    /** Plot summary directly below the title (24 down to 19 px, at most 4 lines). */
    private StaticLayout plotLayout(String text, float shift) {
        String plot = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (plot.isEmpty()) return null;
        float room = 132 * k;
        StaticLayout l = null;
        for (float size = 24; size >= 19; size -= 1) {
            hPlot.setTextSize(size * k);
            l = StaticLayout.Builder.obtain(plot, 0, plot.length(), hPlot, Math.round(H_PLOT_W * k))
                    .setLineSpacing(6 * k, 1).setMaxLines(4).setEllipsize(TextUtils.TruncateAt.END).build();
            if (l.getHeight() <= room) return l;
        }
        return l;
    }

    /** No-op: weather hours are now rendered inside the unified top-right status module. */
    private void drawHourPanel(Canvas c) {}

    /** How focused the corner buttons are, together (0 to 1). */
    private float topFocusSum() {
        float sum = 0;
        for (int i = 3; i < TOP_COUNT; i++) sum += Math.max(0, topFocus[i].value);
        return Ui.clamp(sum);
    }

    private void refreshHeaderWeather(HomeData.Weather wx) {
        if (data.weatherAt == headerAt && Prefs.version == headerPrefs) return;
        headerAt = data.weatherAt;
        headerPrefs = Prefs.version;
        headerNow = HomeData.degrees(wx.temp);
        // Three columns three hours apart (the next full hour, +3 h, +6 h), then tomorrow (its high and low).
        headerHours = 0;
        for (int h = 0; h < wx.hours.size() && headerHours < 3; h += 3, headerHours++) {
            headerHour[headerHours] = HomeData.hour(wx.hours.get(h));
            headerHourTemp[headerHours] = HomeData.degrees(wx.hourTemp.get(h));
            headerHourSymbol[headerHours] = Symbols.weather(wx.hourCode.get(h), wx.hourDay.get(h));
        }
        if (!Double.isNaN(wx.tomorrowMax) && wx.tomorrowCode >= 0) {
            headerHour[headerHours] = Ui.tr("Amanhã", "Tomorrow");
            headerHourTemp[headerHours] = HomeData.degrees(wx.tomorrowMax) + "/" + HomeData.degrees(wx.tomorrowMin);
            headerHourSymbol[headerHours] = Symbols.weather(wx.tomorrowCode, true);
            headerHours++;
        }
        for (int i = 0; i < headerHours; i++) {
            float sw = Symbols.width(getContext(), headerHourSymbol[i], 26 * k);
            headerHourW[i] = Math.max(hHourLabel.measureText(headerHour[i]), sw + 6 * k + hHourTemp.measureText(headerHourTemp[i]));
        }
    }

    /** Spotify's current track: a glass capsule above the dock, at the left (like tvOS's Now Playing). */
    private void drawNowPlaying(Canvas c) {
        float size = 44 * k, h = 64 * k, bottom = (L_PLATTER_TOP - 22) * k, left = MARGIN * k;
        float tw = npPaint.measureText(npText), w = 10 * k + size + 16 * k + tw + 26 * k;
        npRect.set(left, bottom - h, left + w, bottom);
        float rr = h / 2;
        tmp.set(npRect);
        tmp.offset(0, 6 * k);
        shadow.setColor(0x4D000000);
        shadows.draw(c, tmp, rr, SHADOW_BLUR * k, shadow);
        scene.liquid(c, npRect, rr, SMOKE, 0.5f, 0.01f, 12 * k, 8 * k, 0.45f, 1);
        npPaint.setColor(0xF2FFFFFF);
        c.drawText(npText, npRect.left + 10 * k + size + 16 * k, npRect.centerY() + Ui.halfCap(npPaint), npPaint);
        tmp.set(npRect.left + 10 * k, npRect.centerY() - size / 2, npRect.left + 10 * k + size, npRect.centerY() + size / 2);
        if (npArt != null) roundImage(c, npArt, tmp, size / 2);
        else Symbols.draw(getContext(), c, "speaker", tmp.centerX(), tmp.centerY(), 28 * k, 0xF2FFFFFF);
    }

    private boolean picksOn() {
        return Recs.hasKey(getContext());
    }

    private void drawClock(Canvas c) {
        float x = MARGIN * k;
        c.drawText(dateText, x - Ui.leftBearing(lDate, dateText), L_DATE_BASE * k, lDate);
        c.drawText(clockText, x - Ui.leftBearing(lClock, clockText), L_CLOCK_BASE * k, lClock);
        HomeData.Weather wx = data.weather;
        if (!Prefs.weather() || Double.isNaN(wx.temp)) return;
        if (data.weatherAt != weatherLineAt || Prefs.version != weatherLinePrefs || !Ui.language.equals(weatherLineLanguage)) {
            weatherLineAt = data.weatherAt;
            weatherLinePrefs = Prefs.version;
            weatherLineLanguage = Ui.language;
            weatherLine = HomeData.degrees(wx.temp) + "  " + HomeData.condition(wx.code, wx.isDay) + "   "
                    + (Ui.ru ? "Макс. " + HomeData.degrees(wx.max) + "  Мин. " + HomeData.degrees(wx.min)
                    : Ui.en ? "H:" + HomeData.degrees(wx.max) + "  L:" + HomeData.degrees(wx.min)
                    : Ui.de ? "H:" + HomeData.degrees(wx.max) + "  T:" + HomeData.degrees(wx.min)
                    : "Máx. " + HomeData.degrees(wx.max) + "  Mín. " + HomeData.degrees(wx.min));
        }
        float size = 40 * k, base = L_WEATHER_BASE * k;
        String symbol = Symbols.weather(wx.code, wx.isDay);
        float sw = Symbols.width(getContext(), symbol, size);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, base - Ui.halfCap(lWeather), size, lWeather.getColor());
        c.drawText(weatherLine, x + sw + 16 * k, base, lWeather);
    }

    /** Unified top-right Double-Bezel glass module: clock, corner buttons, and optional weather strip. */
    private void drawLightButtons(Canvas c) {
        applyTone();
        if (lightButtons.isEmpty()) return;
        HomeData.Weather wx = data.weather;
        boolean hasWx = Prefs.weather() && !Double.isNaN(wx.temp);
        if (hasWx) refreshHeaderWeather(wx);
        hasWx = hasWx && headerHours > 0;
        float top = CAPSULE_TOP * k, rowH = CAPSULE_H * k, right = CONTENT_R * k;
        float weatherPad = 24 * k, weatherGap = 30 * k;
        float weatherW = 0;
        if (hasWx) {
            weatherW = 2 * weatherPad - weatherGap;
            for (int i = 0; i < headerHours; i++) weatherW += headerHourW[i] + weatherGap;
        }
        float clockW = hClock.measureText(clockText);
        float topLeft = topRects[3].left - 24 * k - clockW - 24 * k;
        float cardLeft = hasWx ? Math.min(topLeft, right - weatherW) : topLeft;
        float cardBottom = hasWx ? top + rowH + H_PANEL_H * k : top + rowH;
        topCapsule.set(cardLeft, top, right, cardBottom);
        panelRect.setEmpty();
        float rr = 26 * k, bezel = 6 * k, outerR = rr + bezel;
        tmp.set(topCapsule);
        tmp.inset(-bezel, -bezel);
        tmp.offset(0, 12 * k);
        shadow.setColor(0x52000000);
        shadows.draw(c, tmp, outerR, SHADOW_BLUR * k, shadow);
        // Outer Double-Bezel tray
        tmp.set(topCapsule);
        tmp.inset(-bezel, -bezel);
        fill.setShader(null);
        fill.setColor(0x0AFFFFFF);
        c.drawRoundRect(tmp, outerR, outerR, fill);
        border.setShader(null);
        border.setStrokeWidth(k);
        border.setColor(0x1AFFFFFF);
        c.drawRoundRect(tmp, outerR, outerR, border);
        // Inner glass core
        scene.liquid(c, topCapsule, rr, SMOKE, 0.56f, 0.01f, 12 * k, 8 * k, 0.45f, 1);
        border.setColor(0x22FFFFFF);
        c.drawRoundRect(topCapsule, rr, rr, border);
        float base = top + rowH / 2 + Ui.halfCap(hClock);
        c.drawText(clockText, topCapsule.left + 24 * k, base, hClock);
        float focusedAlpha = topFocusSum();
        String activeLabel = null;
        for (int i = 0; i < lightButtons.size(); i++) {
            RectF r = topRects[3 + i];
            float f = Ui.clamp(topFocus[3 + i].value), s = 1 + 0.12f * f, rad = r.width() / 2 * s;
            if (f > 0.01f) {
                cell.set(r.centerX() - rad, r.centerY() - rad, r.centerX() + rad, r.centerY() + rad);
                tmp.set(cell);
                tmp.offset(0, 6 * k * f);
                shadow.setColor(Ui.alpha(0xFF000000, 0.28f * f));
                shadows.draw(c, tmp, rad, SHADOW_BLUR * k, shadow);
                fill.setShader(null);
                fill.setColor(Ui.alpha(0xF0F5F5F7, f));
                c.drawCircle(r.centerX(), r.centerY(), rad, fill);
                if (activeLabel == null || f > 0.5f) activeLabel = lightButtons.get(i).label;
            }
            if (!Symbols.icon(getContext(), c, lightButtons.get(i).symbol, r.centerX(), r.centerY(), 24 * k * s,
                    blend(0xDCFFFFFF, L_INK, f))) {
                Symbols.draw(getContext(), c, lightButtons.get(i).symbol, r.centerX(), r.centerY(), 22 * k * s, blend(0xDCFFFFFF, L_INK, f));
            }
            if (!hasWx && f > 0.01f) {
                String label = lightButtons.get(i).label;
                float half = lTip.measureText(label) / 2;
                float lx = Math.min(r.centerX(), CONTENT_R * k - half);
                lTip.setAlpha(Math.round(255 * f));
                c.drawText(label, lx, r.bottom + (46 + 4 * f) * k, lTip);
            }
        }
        if (hasWx) {
            float divY = top + rowH;
            fill.setShader(null);
            fill.setColor(0x14FFFFFF);
            c.drawRect(topCapsule.left + 20 * k, divY, topCapsule.right - 20 * k, divY + k, fill);
            float cy = divY + H_PANEL_H * k / 2;
            float wFade = 1 - focusedAlpha;
            if (wFade > 0.01f) {
                float x = topCapsule.left + (topCapsule.width() - weatherW) / 2 + weatherPad;
                int dim = Ui.alpha(0xFFAEAEB2, wFade), ink = Ui.alpha(WHITE, wFade);
                hHourLabel.setColor(dim);
                hHourTemp.setColor(ink);
                for (int i = 0; i < headerHours; i++) {
                    float colW = headerHourW[i];
                    c.drawText(headerHour[i], x + (colW - hHourLabel.measureText(headerHour[i])) / 2, cy - 10 * k, hHourLabel);
                    float sw = Symbols.width(getContext(), headerHourSymbol[i], 20 * k);
                    float rowW = sw + 6 * k + hHourTemp.measureText(headerHourTemp[i]), rx = x + (colW - rowW) / 2, wBase = cy + 22 * k;
                    Symbols.icon(getContext(), c, headerHourSymbol[i], rx + sw / 2, wBase - Ui.halfCap(hHourTemp), 20 * k, dim);
                    c.drawText(headerHourTemp[i], rx + sw + 6 * k, wBase, hHourTemp);
                    x += colW + weatherGap;
                }
            }
            if (focusedAlpha > 0.01f && activeLabel != null) {
                lTip.setAlpha(Math.round(255 * focusedAlpha));
                c.drawText(activeLabel, topCapsule.centerX(), cy + Ui.halfCap(lTip), lTip);
            }
        }
    }

    private boolean moveLight(int dx, int dy) {
        int last = 2 + lightButtons.size();
        switch (zone) {
            case Z_SHELF:
                if (dy >= 0 || shelf.isEmpty()) return false;
                if (!canFocusCards()) {
                    zone = Z_TOP;
                    topIndex = 3;
                } else {
                    zone = Z_CARDS;
                }
                break;
            case Z_CARDS:
                // The news: → from Read goes to Refresh, which then stays focused while → goes through the stories;
                // ← from Refresh goes back to Read, which then goes back through them.
                if (dx != 0 && News.SHELF_ID.equals(feedKey) && (dx > 0) != onRefresh) {
                    onRefresh = dx > 0;
                    heroDirty = true;
                } else if (dx != 0) {
                    int next = Math.max(0, Math.min(cards.size() - 1, cardIndex + dx));
                    if (next == cardIndex) return true;
                    cardIndex = next;
                    heroDirty = true;
                    showCurrentPick();
                } else if (dy < 0) {
                    zone = Z_TOP;
                    topIndex = Math.max(3, Math.min(last, topIndex));
                } else {
                    zone = Z_SHELF;
                }
                break;
            case Z_TOP:
                if (dx != 0) {
                    int next = Math.max(3, Math.min(last, topIndex + dx));
                    if (next == topIndex) return true;
                    topIndex = next;
                } else if (dy > 0) {
                    zone = !canFocusCards() ? Z_SHELF : Z_CARDS;
                } else {
                    return true;
                }
                break;
            default:
                return false;
        }
        retarget(false);
        click.move();
        return true;
    }

    // MARK: - Helpers

    private static float smoothstep(float e0, float e1, float x) {
        float t = Ui.clamp((x - e0) / (e1 - e0));
        return t * t * (3 - 2 * t);
    }

    private static int blend(int a, int b, float f) {
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return (Math.round(aa + (ba - aa) * f) << 24) | (Math.round(ar + (br - ar) * f) << 16)
                | (Math.round(ag + (bg - ag) * f) << 8) | Math.round(ab + (bb - ab) * f);
    }
}
