package com.wesly7719.cometdodge;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowInsets;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Random;

/**
 * Comet Dodge: drag the comet to dodge falling rocks and collect stars.
 *
 * Everything runs in "world units": the world is 100 units wide. Solo games stretch
 * the world's height to fit the screen. Online games use a fixed 100 x 180 world so
 * both players see exactly the same rocks; the rocks come from a shared random seed
 * and a fixed 60 Hz simulation clocked from the server's time.
 */
public class GameView extends SurfaceView implements SurfaceHolder.Callback, Runnable,
        OnlineSession.Listener {

    /** Ads live in the activity; the game only asks through this interface. */
    public interface AdHost {
        /** Called on the UI thread when banner-friendly screens (menus) appear or go away. */
        void onMenuVisible(boolean visible);

        boolean isRewardedReady();

        /** Show the rewarded ad; call {@link #onRewardResult(boolean)} when it closes. */
        void showRewarded();

        boolean isPrivacyOptionsRequired();

        void showPrivacyOptions();
    }

    private enum State { MENU, PLAYING, PAUSED, OVER, SEARCHING, COUNTDOWN }

    private enum Result { NONE, PENDING, WIN, LOSE, DRAW }

    // ---- game objects ----
    private static final class Rock {
        float x, y, r, vx, vy, rot, spin;
        float[] shape; // radius multipliers around the circle
    }

    private static final class Star {
        int id; // spawn order, the same on both phones in an online game
        float x, y, vy, phase;
    }

    /** Floating "+25" text. */
    private static final class Popup {
        float x, y, life;
        String text;
        int color;
    }

    private static final class Particle {
        float x, y, vx, vy, life, maxLife, size;
        int color;
    }

    private static final class BgStar {
        float x, y, speed, size;
        int alpha;
    }

    private static final class Button {
        final int id;
        final String label;
        final RectF rect = new RectF();

        Button(int id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    private static final int BTN_NEW = 1, BTN_CONTINUE = 2, BTN_COLOR = 3, BTN_QUIT = 4,
            BTN_RESUME = 5, BTN_MENU = 6, BTN_AGAIN = 7, BTN_REVIVE = 8, BTN_PRIVACY = 9,
            BTN_ONLINE = 10, BTN_CANCEL = 11, BTN_ONLINE_AGAIN = 12;

    // comet palettes: head, tail-near, tail-far, glow
    private static final String[] COLOR_NAMES = {"Gold", "Ice", "Plasma", "Lime", "Ruby"};
    private static final int[][] COLORS = {
            {0xFFFFE9A8, 0xFFFFDC3C, 0xFFFF8C3C, 0xFFFFC86E},
            {0xFFD8F4FF, 0xFF7FE0FF, 0xFF3A7BFF, 0xFF8FD8FF},
            {0xFFFFD6F6, 0xFFFF7AE0, 0xFF9B4DFF, 0xFFFF9AF0},
            {0xFFEFFFC8, 0xFFB6FF5A, 0xFF2FCB6B, 0xFFC8FF8C},
            {0xFFFFD0D0, 0xFFFF6B6B, 0xFFC8143C, 0xFFFF8C8C},
    };
    private static final String PREFS = "comet_dodge";
    private static final String KEY_BEST = "best";
    private static final String KEY_COLOR = "color";

    private static final int TRAIL_LEN = 18;
    private static final float STEP = 1f / 60f;          // fixed simulation step, seconds
    private static final float ONLINE_W = 100f, ONLINE_H = 180f;
    private static final float SEND_INTERVAL = 1f / 15f; // online position updates per second
    private static final float u = 1f;
    private static final int GOLD = Color.rgb(255, 214, 90);                   // one world unit

    private final Object lock = new Object();
    private final Random rnd = new Random();   // visual effects only
    private Random simRnd = new Random();      // rocks and stars: seeded for online games
    private final SharedPreferences prefs;

    private Thread thread;
    private volatile boolean running;
    private boolean surfaceReady;

    // screen size in pixels, world size in units, and the mapping between them
    private int sw, sh;
    private float w, h, scale = 1, offX, offY;
    private float safeTopPx, safeTop;

    private State state = State.MENU;
    private boolean online;
    private boolean gameInProgress;
    private long simStep;
    private float time, bonus, spawnTimer, starTimer, overTimer, readyPulse, accumulator;
    private int score, best;
    private boolean newBest;

    private int colorIdx;
    private Runnable onQuit;
    private AdHost adHost;
    private boolean revivedThisRun, waitingForAd, lastMenuVisible;
    private float shield; // seconds of invulnerability after a revive
    private String statusMsg;
    private float statusTimer;

    // online match
    private OnlineSession session;
    private long matchStartAt;
    private float searchTimer, sendTimer, resultWait;
    private long myDeathStep = -1, oppDeathStep = -1;
    private float oppX, oppY, oppShownX, oppShownY;
    private int oppScore;
    private boolean oppSeen, oppLeft, amHost;
    // stars: each one can only be taken once per match, by whoever reaches it first
    private int nextStarId, myStars, oppStars;
    private final HashMap<Integer, Long> myTaken = new HashMap<>();   // star id -> step we took it
    private final HashSet<Integer> oppTaken = new HashSet<>();        // star ids the rival took
    private Result result = Result.NONE;

    private float px, py, targetX, targetY, dragDX, dragDY;
    private final float[] trailX = new float[TRAIL_LEN];
    private final float[] trailY = new float[TRAIL_LEN];
    private int trailHead;
    private final float[] oppTrailX = new float[TRAIL_LEN];
    private final float[] oppTrailY = new float[TRAIL_LEN];
    private int oppTrailHead;

    private final ArrayList<Rock> rocks = new ArrayList<>();
    private final ArrayList<Star> stars = new ArrayList<>();
    private final ArrayList<Particle> particles = new ArrayList<>();
    private final ArrayList<Popup> popups = new ArrayList<>();
    private final ArrayList<BgStar> bgStars = new ArrayList<>();
    private final ArrayList<Button> buttons = new ArrayList<>();
    private final RectF pauseRect = new RectF();

    // ---- paints ----
    private final Paint bgPaint = new Paint();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rockEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint btnFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint btnEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    public GameView(Context context) {
        super(context);
        getHolder().addCallback(this);
        setFocusable(true);
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        best = prefs.getInt(KEY_BEST, 0);
        colorIdx = Math.max(0, Math.min(COLORS.length - 1, prefs.getInt(KEY_COLOR, 0)));

        rockPaint.setColor(Color.rgb(122, 104, 140));
        rockEdge.setColor(Color.rgb(176, 158, 196));
        rockEdge.setStyle(Paint.Style.STROKE);
        rockEdge.setStrokeWidth(0.5f);
        btnFill.setColor(Color.argb(150, 30, 36, 80));
        btnEdge.setStyle(Paint.Style.STROKE);
        btnEdge.setColor(Color.argb(200, 159, 180, 255));
        btnEdge.setStrokeWidth(0.5f);
        frame.setStyle(Paint.Style.STROKE);
        frame.setColor(Color.argb(90, 159, 180, 255));
        frame.setStrokeWidth(0.4f);
        text.setColor(Color.WHITE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
    }

    // ---------------------------------------------------------------- wiring

    public void setAdHost(AdHost host) {
        adHost = host;
    }

    /** Null when online play is not configured in this build. */
    public void setOnlineSession(OnlineSession s) {
        session = s;
    }

    /** Called from the activity when the user quits. */
    public void setOnQuit(Runnable r) {
        onQuit = r;
    }

    // ---------------------------------------------------------------- lifecycle

    public void resume() {
        running = true;
        startThreadIfReady();
    }

    public void pause() {
        running = false;
        synchronized (lock) {
            // online games keep going on the server clock; solo games pause
            if (state == State.PLAYING && !online) state = State.PAUSED;
        }
        stopThread();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startThreadIfReady();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        synchronized (lock) {
            boolean first = sw == 0;
            sw = width;
            sh = height;
            computeWorld();
            if (first || !gameInProgress) placePlayerAtStart(w / 2f);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopThread();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        float top = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) top = cutout.getSafeInsetTop();
        }
        synchronized (lock) {
            safeTopPx = top;
            if (sw > 0) computeWorld();
        }
        return super.onApplyWindowInsets(insets);
    }

    /** Maps the screen to world units for the current mode. */
    private void computeWorld() {
        if (sw == 0) return;
        float oldW = w, oldH = h;
        if (online) {
            scale = Math.min(sw / ONLINE_W, sh / ONLINE_H);
            w = ONLINE_W;
            h = ONLINE_H;
            offX = (sw - w * scale) / 2f;
            offY = (sh - h * scale) / 2f;
        } else {
            scale = Math.min(sw, sh * 0.6f) / 100f; // works in portrait and landscape
            w = sw / scale;
            h = sh / scale;
            offX = offY = 0;
        }
        safeTop = Math.max(0, safeTopPx - offY) / scale;
        bgPaint.setShader(new LinearGradient(0, 0, 0, sh,
                Color.rgb(11, 16, 38), Color.rgb(36, 20, 64), Shader.TileMode.CLAMP));
        if (oldW != w || oldH != h) buildBackground();
    }

    private void startThreadIfReady() {
        if (running && surfaceReady && thread == null) {
            thread = new Thread(this, "game");
            thread.start();
        }
    }

    private void stopThread() {
        Thread t = thread;
        thread = null;
        if (t != null) {
            boolean wasRunning = running;
            running = false;
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            running = wasRunning;
        }
    }

    @Override
    public void run() {
        long last = System.nanoTime();
        Thread me = Thread.currentThread();
        while (running && thread == me) {
            long now = System.nanoTime();
            float dt = Math.min((now - last) / 1_000_000_000f, 0.1f);
            last = now;

            SurfaceHolder holder = getHolder();
            Canvas c = null;
            try {
                c = holder.lockHardwareCanvas();
                if (c == null) continue;
                synchronized (lock) {
                    if (sw > 0) {
                        tick(dt);
                        render(c);
                    }
                }
            } catch (IllegalStateException | IllegalArgumentException e) {
                // surface went away mid-frame; loop will exit
            } finally {
                if (c != null) {
                    try {
                        holder.unlockCanvasAndPost(c);
                    } catch (IllegalStateException | IllegalArgumentException ignored) {
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- setup

    private void buildBackground() {
        bgStars.clear();
        int count = (int) (90 * (w * h) / (100f * 210f));
        for (int i = 0; i < count; i++) {
            BgStar s = new BgStar();
            s.x = rnd.nextFloat() * w;
            s.y = rnd.nextFloat() * h;
            int layer = i % 3;
            s.speed = 4 + layer * 7;
            s.size = 0.25f + layer * 0.2f;
            s.alpha = 90 + layer * 55;
            bgStars.add(s);
        }
    }

    private void placePlayerAtStart(float x) {
        px = targetX = x;
        py = targetY = h * 0.78f;
        for (int i = 0; i < TRAIL_LEN; i++) {
            trailX[i] = px;
            trailY[i] = py;
        }
    }

    private void resetRun(long seed) {
        rocks.clear();
        stars.clear();
        particles.clear();
        popups.clear();
        nextStarId = myStars = oppStars = 0;
        myTaken.clear();
        oppTaken.clear();
        simRnd = new Random(seed);
        simStep = 0;
        time = bonus = accumulator = 0;
        spawnTimer = 0.6f;
        starTimer = 2f;
        score = 0;
        newBest = false;
        revivedThisRun = false;
        shield = 0;
    }

    private void startSoloGame() {
        setOnline(false);
        resetRun(rnd.nextLong());
        placePlayerAtStart(w / 2f);
        gameInProgress = true;
        state = State.PLAYING;
    }

    private void setOnline(boolean on) {
        if (online != on) {
            online = on;
            computeWorld();
        }
    }

    /** The rewarded ad closed. earned is true if the player watched it to the end. */
    public void onRewardResult(boolean earned) {
        synchronized (lock) {
            waitingForAd = false;
            if (!earned || state != State.OVER || online) return;
            // second life: clear the rocks, keep the score, wait for a tap
            revivedThisRun = true;
            rocks.clear();
            particles.clear();
            spawnTimer = 1.2f;
            shield = 2.5f;
            gameInProgress = true;
            state = State.PAUSED;
        }
    }

    /** Back button: returns false when the app should close. */
    public boolean onBack() {
        synchronized (lock) {
            switch (state) {
                case PLAYING:
                    if (online) {
                        forfeit();
                    } else {
                        state = State.PAUSED;
                    }
                    return true;
                case COUNTDOWN:
                    forfeit();
                    return true;
                case SEARCHING:
                    cancelSearch();
                    return true;
                case PAUSED:
                case OVER:
                    leaveOnline();
                    state = State.MENU;
                    return true;
                default:
                    return false;
            }
        }
    }

    private float playerRadius() {
        return 3.2f;
    }

    // ---------------------------------------------------------------- update

    private void tick(float dt) {
        readyPulse += dt;
        if (statusTimer > 0) statusTimer -= dt;

        // background drifts in every state
        float bgBoost = state == State.PLAYING ? 1f + Math.min(time / 40f, 1.5f) : 1f;
        for (BgStar s : bgStars) {
            s.y += s.speed * bgBoost * dt;
            if (s.y > h) {
                s.y -= h;
                s.x = rnd.nextFloat() * w;
            }
        }
        updateParticles(dt);

        switch (state) {
            case OVER:
                overTimer += dt;
                if (online && result == Result.PENDING) {
                    resultWait -= dt;
                    if (resultWait <= 0) finishResult(Result.LOSE);
                }
                return;
            case SEARCHING:
                searchTimer += dt;
                return;
            case COUNTDOWN:
                if (session != null && session.serverNow() >= matchStartAt) state = State.PLAYING;
                updateOpponent(dt);
                return;
            case PLAYING:
                break;
            default:
                return;
        }

        if (online) {
            // run exactly as many steps as the shared clock says, so both phones agree
            long target = (long) ((session.serverNow() - matchStartAt) / (STEP * 1000f));
            int n = 0;
            while (simStep < target && n < 240 && state == State.PLAYING) {
                simulate();
                n++;
            }
            if (state == State.PLAYING) {
                updateOpponent(dt);
                sendTimer -= dt;
                if (sendTimer <= 0) {
                    sendTimer = SEND_INTERVAL;
                    session.sendState(px, py, true, score, -1, false);
                }
            }
        } else {
            accumulator += dt;
            while (accumulator >= STEP && state == State.PLAYING) {
                accumulator -= STEP;
                simulate();
            }
        }
    }

    /** One fixed 1/60 s step of gameplay. Rock and star spawning only use simRnd. */
    private void simulate() {
        simStep++;
        time = simStep * STEP;
        if (shield > 0) shield -= STEP;

        // player eases toward the finger
        float k = 0.26f; // = 1 - e^(-18/60)
        px += (targetX - px) * k;
        py += (targetY - py) * k;
        trailHead = (trailHead + 1) % TRAIL_LEN;
        trailX[trailHead] = px;
        trailY[trailHead] = py;

        // difficulty ramps with time
        spawnTimer -= STEP;
        if (spawnTimer <= 0) {
            spawnRock();
            spawnTimer = Math.max(0.22f, 0.85f - time * 0.012f) * (0.7f + simRnd.nextFloat() * 0.6f);
        }
        starTimer -= STEP;
        if (starTimer <= 0) {
            spawnStar();
            starTimer = 2.2f + simRnd.nextFloat() * 1.6f;
        }

        float pr = playerRadius();
        boolean hitSomething = false;
        for (Iterator<Rock> it = rocks.iterator(); it.hasNext(); ) {
            Rock r = it.next();
            r.x += r.vx * STEP;
            r.y += r.vy * STEP;
            r.rot += r.spin * STEP;
            if (r.y - r.r > h) {
                it.remove();
                continue;
            }
            float dx = r.x - px, dy = r.y - py;
            float hit = r.r * 0.82f + pr * 0.8f; // a little forgiving
            if (shield <= 0 && dx * dx + dy * dy < hit * hit) hitSomething = true;
        }

        for (Iterator<Star> it = stars.iterator(); it.hasNext(); ) {
            Star s = it.next();
            s.y += s.vy * STEP;
            s.phase += STEP * 4f;
            if (s.y > h + 5) {
                it.remove();
                continue;
            }
            float dx = s.x - px, dy = s.y - py;
            float reach = pr + 3.5f;
            if (dx * dx + dy * dy < reach * reach) {
                bonus += 25;
                myStars++;
                burst(s.x, s.y, 14, GOLD, 30);
                popup(s.x, s.y - 4, "+25", GOLD);
                it.remove();
                if (online) {
                    myTaken.put(s.id, simStep);
                    session.sendStarTaken(s.id, simStep);
                }
            }
        }

        score = (int) (time * 10) + (int) bonus;
        if (hitSomething) crash();
    }

    private void spawnRock() {
        Rock r = new Rock();
        r.r = 3.5f + simRnd.nextFloat() * 5.5f;
        r.x = r.r + simRnd.nextFloat() * (w - 2 * r.r);
        r.y = -r.r - 2;
        float speed = Math.min(30f + time * 1.4f, 95f);
        r.vy = speed * (0.75f + simRnd.nextFloat() * 0.5f);
        r.vx = (simRnd.nextFloat() - 0.5f) * 12f;
        r.spin = (simRnd.nextFloat() - 0.5f) * 3f;
        int n = 9;
        r.shape = new float[n];
        for (int i = 0; i < n; i++) r.shape[i] = 0.8f + simRnd.nextFloat() * 0.3f;
        rocks.add(r);
    }

    private void spawnStar() {
        Star s = new Star();
        s.id = nextStarId++;
        s.x = 6 + simRnd.nextFloat() * (w - 12);
        s.y = -4;
        s.vy = 22f + Math.min(time, 60f) * 0.5f;
        // the rival's phone may already have run this far and taken it
        if (online && oppTaken.contains(s.id)) return;
        stars.add(s);
    }

    private void crash() {
        state = State.OVER;
        gameInProgress = false;
        overTimer = 0;
        burst(px, py, 40, Color.rgb(255, 150, 70), 55);
        burst(px, py, 20, Color.WHITE, 35);
        if (online) {
            myDeathStep = simStep;
            session.sendState(px, py, false, score, myDeathStep, false);
            if (oppDeathStep >= 0) {
                decideResult();
            } else {
                // the rival is still flying: they win once they hear about our crash
                result = Result.PENDING;
                resultWait = 5f;
            }
            return;
        }
        if (score > best) {
            best = score;
            newBest = true;
            prefs.edit().putInt(KEY_BEST, best).apply();
        }
    }

    private void burst(float x, float y, int count, int color, float speed) {
        for (int i = 0; i < count; i++) {
            Particle p = new Particle();
            double a = rnd.nextDouble() * Math.PI * 2;
            float v = speed * (0.3f + rnd.nextFloat() * 0.7f);
            p.x = x;
            p.y = y;
            p.vx = (float) Math.cos(a) * v;
            p.vy = (float) Math.sin(a) * v;
            p.maxLife = p.life = 0.5f + rnd.nextFloat() * 0.6f;
            p.size = 0.4f + rnd.nextFloat() * 0.8f;
            p.color = color;
            particles.add(p);
        }
    }

    private void popup(float x, float y, String msg, int color) {
        Popup p = new Popup();
        p.x = x;
        p.y = y;
        p.life = 1f;
        p.text = msg;
        p.color = color;
        popups.add(p);
    }

    private void updateParticles(float dt) {
        for (Iterator<Popup> it = popups.iterator(); it.hasNext(); ) {
            Popup p = it.next();
            p.life -= dt;
            p.y -= 9f * dt;
            if (p.life <= 0) it.remove();
        }
        for (Iterator<Particle> it = particles.iterator(); it.hasNext(); ) {
            Particle p = it.next();
            p.life -= dt;
            if (p.life <= 0) {
                it.remove();
                continue;
            }
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.vx *= 0.97f;
            p.vy *= 0.97f;
        }
    }

    // ---------------------------------------------------------------- online

    private void startOnline() {
        if (session == null) {
            showStatus("Online play isn't set up in this version yet");
            return;
        }
        setOnline(true);
        rocks.clear();
        stars.clear();
        particles.clear();
        result = Result.NONE;
        searchTimer = 0;
        state = State.SEARCHING;
        session.findMatch();
    }

    private void cancelSearch() {
        if (session != null) session.leave(false);
        setOnline(false);
        state = State.MENU;
    }

    private void forfeit() {
        if (session != null) session.leave(true);
        myDeathStep = simStep;
        gameInProgress = false;
        overTimer = 0;
        result = Result.LOSE;
        state = State.OVER;
    }

    /** Leave any online match and go back to solo layout. */
    private void leaveOnline() {
        if (online) {
            if (session != null) session.leave(state == State.PLAYING || state == State.COUNTDOWN);
            setOnline(false);
            placePlayerAtStart(w / 2f);
            rocks.clear();
            stars.clear();
        }
    }

    private void decideResult() {
        if (myDeathStep > oppDeathStep) finishResult(Result.WIN);
        else if (myDeathStep < oppDeathStep) finishResult(Result.LOSE);
        else if (score > oppScore) finishResult(Result.WIN);
        else if (score < oppScore) finishResult(Result.LOSE);
        else finishResult(Result.DRAW);
    }

    private void finishResult(Result r) {
        result = r;
        if (session != null) session.leave(false);
    }

    private void updateOpponent(float dt) {
        float k = 1f - (float) Math.exp(-12f * dt);
        oppShownX += (oppX - oppShownX) * k;
        oppShownY += (oppY - oppShownY) * k;
        oppTrailHead = (oppTrailHead + 1) % TRAIL_LEN;
        oppTrailX[oppTrailHead] = oppShownX;
        oppTrailY[oppTrailHead] = oppShownY;
    }

    private void showStatus(String msg) {
        statusMsg = msg;
        statusTimer = 3f;
    }

    // OnlineSession.Listener: called on the main thread

    @Override
    public void onMatchFound(long seed, long startAtServerMs, boolean host) {
        synchronized (lock) {
            if (state != State.SEARCHING) return;
            resetRun(seed);
            matchStartAt = startAtServerMs;
            myDeathStep = oppDeathStep = -1;
            oppScore = 0;
            oppSeen = oppLeft = false;
            amHost = host;
            result = Result.NONE;
            sendTimer = 0;
            float myX = host ? w * 0.35f : w * 0.65f;
            placePlayerAtStart(myX);
            oppX = oppShownX = host ? w * 0.65f : w * 0.35f;
            oppY = oppShownY = py;
            for (int i = 0; i < TRAIL_LEN; i++) {
                oppTrailX[i] = oppX;
                oppTrailY[i] = oppY;
            }
            gameInProgress = true;
            state = State.COUNTDOWN;
        }
    }

    @Override
    public void onOpponentUpdate(float x, float y, boolean alive, int oScore, long deathStep, boolean left) {
        synchronized (lock) {
            if (!online || result != Result.NONE && result != Result.PENDING) return;
            if (state != State.PLAYING && state != State.COUNTDOWN && state != State.OVER) return;
            oppSeen = true;
            oppX = x;
            oppY = y;
            oppScore = oScore;
            if (alive && !left) return;

            oppLeft = left;
            oppDeathStep = deathStep >= 0 ? deathStep : simStep;
            if (state == State.PLAYING || state == State.COUNTDOWN) {
                // we outlasted them: stop here and report our final step
                burst(oppShownX, oppShownY, 30, COLORS[rivalColor()][1], 45);
                myDeathStep = Math.max(simStep, oppDeathStep + 1);
                session.sendState(px, py, false, score, myDeathStep, false);
                gameInProgress = false;
                overTimer = 0;
                state = State.OVER;
                finishResult(Result.WIN);
            } else if (result == Result.PENDING) {
                decideResult();
            }
        }
    }

    @Override
    public void onOpponentStars(Map<Integer, Long> taken) {
        synchronized (lock) {
            if (!online || state == State.MENU || state == State.SEARCHING) return;
            for (Map.Entry<Integer, Long> e : taken.entrySet()) {
                int id = e.getKey();
                if (!oppTaken.add(id)) continue; // already handled
                Long mine = myTaken.get(id);
                if (mine != null) {
                    // we both grabbed it before hearing about each other: earlier step keeps it,
                    // and on an exact tie the host keeps it. Both phones reach the same answer.
                    long theirs = e.getValue();
                    boolean theyWin = theirs < mine || (theirs == mine && !amHost);
                    if (theyWin) {
                        myTaken.remove(id);
                        bonus -= 25;
                        myStars--;
                        score = (int) (time * 10) + (int) bonus;
                        popup(px, py - 6, "-25 rival was first", COLORS[rivalColor()][1]);
                        oppStars++;
                    }
                    continue;
                }
                oppStars++;
                for (Iterator<Star> it = stars.iterator(); it.hasNext(); ) {
                    Star s = it.next();
                    if (s.id == id) {
                        burst(s.x, s.y, 14, GOLD, 30);
                        burst(s.x, s.y, 8, COLORS[rivalColor()][1], 25);
                        popup(s.x, s.y - 4, "RIVAL +25", COLORS[rivalColor()][1]);
                        it.remove();
                        break;
                    }
                }
            }
        }
    }

    @Override
    public void onOnlineError(String message) {
        synchronized (lock) {
            if (state == State.SEARCHING || state == State.COUNTDOWN) {
                setOnline(false);
                state = State.MENU;
                showStatus(message);
            }
        }
    }

    private int rivalColor() {
        return (colorIdx + 2) % COLORS.length;
    }

    // ---------------------------------------------------------------- draw

    private void render(Canvas c) {
        c.drawRect(0, 0, sw, sh, bgPaint);
        c.save();
        c.translate(offX, offY);
        c.scale(scale, scale);
        if (online) c.drawRect(0, 0, w, h, frame);

        fill.setShader(null);
        fill.setColor(Color.WHITE);
        for (BgStar s : bgStars) {
            fill.setAlpha(s.alpha);
            c.drawCircle(s.x, s.y, s.size, fill);
        }
        fill.setAlpha(255);

        for (Star s : stars) drawStar(c, s);
        for (Rock r : rocks) drawRock(c, r);

        if (online && (state == State.PLAYING || state == State.COUNTDOWN
                || (state == State.OVER && oppDeathStep < 0))) {
            drawComet(c, oppShownX, oppShownY, oppTrailX, oppTrailY, oppTrailHead,
                    COLORS[rivalColor()], 140);
        }
        boolean blink = shield > 0 && ((int) (shield * 8)) % 2 == 0;
        if ((state == State.PLAYING || state == State.PAUSED || state == State.COUNTDOWN) && !blink) {
            drawComet(c, px, py, trailX, trailY, trailHead, COLORS[colorIdx], 255);
        } else if (state == State.MENU) {
            drawCometPreview(c, w / 2f + 12, h * 0.3f - 22);
        }

        for (Particle p : particles) {
            fill.setColor(p.color);
            fill.setAlpha((int) (255 * (p.life / p.maxLife)));
            c.drawCircle(p.x, p.y, p.size, fill);
        }
        fill.setAlpha(255);

        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(4f * u);
        for (Popup p : popups) {
            text.setColor(p.color);
            text.setAlpha((int) (255 * Math.min(1f, p.life * 2f)));
            c.drawText(p.text, p.x, p.y, text);
        }
        text.setColor(Color.WHITE);
        text.setAlpha(255);

        drawHud(c);
        c.restore();
    }

    private static int lerpColor(int a, int b, float t) {
        int r = (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t);
        int g = (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t);
        int bl = (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t);
        return Color.rgb(r, g, bl);
    }

    private void drawComet(Canvas c, float x, float y, float[] tx, float[] ty, int head,
                           int[] pal, int alpha) {
        float pr = playerRadius();
        // tail: older trail points are smaller and fainter
        for (int i = TRAIL_LEN - 1; i >= 1; i--) {
            int idx = (head - i + TRAIL_LEN) % TRAIL_LEN;
            float t = 1f - i / (float) TRAIL_LEN;
            fill.setColor(lerpColor(pal[2], pal[1], t));
            fill.setAlpha((int) (170 * t * alpha / 255f));
            c.drawCircle(tx[idx], ty[idx] + i * 0.9f, pr * (0.35f + 0.6f * t), fill);
        }
        drawCometHead(c, x, y, pr, pal, alpha);
    }

    private void drawCometHead(Canvas c, float x, float y, float pr, int[] pal, int alpha) {
        int g = pal[3];
        glow.setShader(new RadialGradient(x, y, pr * 2.6f,
                Color.argb(150 * alpha / 255, Color.red(g), Color.green(g), Color.blue(g)),
                Color.argb(0, Color.red(g), Color.green(g), Color.blue(g)), Shader.TileMode.CLAMP));
        c.drawCircle(x, y, pr * 2.6f, glow);
        fill.setColor(pal[0]);
        fill.setAlpha(alpha);
        c.drawCircle(x, y, pr, fill);
        fill.setColor(Color.WHITE);
        fill.setAlpha(alpha);
        c.drawCircle(x - pr * 0.25f, y - pr * 0.25f, pr * 0.45f, fill);
        fill.setAlpha(255);
    }

    /** A comet flying up-right, used on the menu to show the chosen color. */
    private void drawCometPreview(Canvas c, float x, float y) {
        int[] pal = COLORS[colorIdx];
        float pr = 4.5f;
        y += (float) Math.sin(readyPulse * 2f) * 1.5f;
        for (int i = 16; i >= 1; i--) {
            float t = 1f - i / 17f;
            fill.setColor(lerpColor(pal[2], pal[1], t));
            fill.setAlpha((int) (170 * t));
            c.drawCircle(x - i * 1.6f, y + i * 1.6f, pr * (0.35f + 0.6f * t), fill);
        }
        drawCometHead(c, x, y, pr, pal, 255);
    }

    private void drawRock(Canvas c, Rock r) {
        path.reset();
        int n = r.shape.length;
        for (int i = 0; i < n; i++) {
            double a = r.rot + i * Math.PI * 2 / n;
            float rr = r.r * r.shape[i];
            float x = r.x + (float) Math.cos(a) * rr;
            float y = r.y + (float) Math.sin(a) * rr;
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        path.close();
        c.drawPath(path, rockPaint);
        c.drawPath(path, rockEdge);
        fill.setColor(Color.rgb(95, 80, 112));
        c.drawCircle(r.x + r.r * 0.25f, r.y - r.r * 0.2f, r.r * 0.22f, fill);
    }

    private void drawStar(Canvas c, Star s) {
        drawStarShape(c, s.x, s.y, 3f * (1f + 0.12f * (float) Math.sin(s.phase)));
    }

    private void drawStarShape(Canvas c, float sx, float sy, float outer) {
        float inner = outer * 0.45f;
        path.reset();
        for (int i = 0; i < 10; i++) {
            double a = -Math.PI / 2 + i * Math.PI / 5;
            float rr = (i % 2 == 0) ? outer : inner;
            float x = sx + (float) Math.cos(a) * rr;
            float y = sy + (float) Math.sin(a) * rr;
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        path.close();
        fill.setColor(GOLD);
        c.drawPath(path, fill);
    }

    private void drawHud(Canvas c) {
        buttons.clear();
        float top = safeTop + 9 * u;
        boolean inRun = state == State.PLAYING || state == State.PAUSED || state == State.COUNTDOWN;
        if (inRun) {
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(7 * u);
            text.setAlpha(255);
            c.drawText(String.valueOf(score), 5 * u, top, text);
            text.setTextSize(3.6f * u);
            text.setAlpha(170);
            c.drawText(online ? "YOU" : "BEST " + best, 5 * u, top + 5 * u, text);
            if (online) {
                // gold stars each player has collected
                text.setTextSize(4f * u);
                text.setColor(GOLD);
                text.setAlpha(255);
                drawStarShape(c, 7 * u, top + 10 * u, 2f * u);
                c.drawText(String.valueOf(myStars), 10.5f * u, top + 11.4f * u, text);
                text.setTextAlign(Paint.Align.RIGHT);
                drawStarShape(c, w - 7 * u, top + 10 * u, 2f * u);
                c.drawText(String.valueOf(oppStars), w - 10.5f * u, top + 11.4f * u, text);
                text.setColor(Color.WHITE);
            }
            if (online) {
                text.setTextAlign(Paint.Align.RIGHT);
                text.setTextSize(7 * u);
                text.setColor(COLORS[rivalColor()][1]);
                text.setAlpha(255);
                c.drawText(String.valueOf(oppScore), w - 5 * u, top, text);
                text.setTextSize(3.6f * u);
                text.setAlpha(170);
                c.drawText(oppSeen ? "RIVAL" : "RIVAL (connecting)", w - 5 * u, top + 5 * u, text);
                text.setColor(Color.WHITE);
            }
            text.setTextAlign(Paint.Align.CENTER);
            text.setAlpha(255);
        }
        if (state == State.PLAYING && !online) {
            // pause button, top right (online games can't be paused)
            float r = 5 * u;
            float cx = w - 9 * u, cy = top - 2.5f * u;
            pauseRect.set(cx - r * 1.6f, cy - r * 1.6f, cx + r * 1.6f, cy + r * 1.6f);
            c.drawCircle(cx, cy, r, btnFill);
            c.drawCircle(cx, cy, r, btnEdge);
            fill.setColor(Color.WHITE);
            fill.setAlpha(230);
            c.drawRect(cx - 1.8f * u, cy - 2.2f * u, cx - 0.7f * u, cy + 2.2f * u, fill);
            c.drawRect(cx + 0.7f * u, cy - 2.2f * u, cx + 1.8f * u, cy + 2.2f * u, fill);
            fill.setAlpha(255);
        } else {
            pauseRect.setEmpty();
        }

        float cy = h * 0.4f;
        switch (state) {
            case MENU: {
                cy = h * 0.3f;
                text.setTextSize(11 * u);
                c.drawText("COMET DODGE", w / 2f, cy, text);
                text.setTextSize(4 * u);
                text.setAlpha(190);
                c.drawText("Drag to steer. Dodge rocks. Grab stars.", w / 2f, cy + 7 * u, text);
                if (best > 0) c.drawText("Best: " + best, w / 2f, cy + 12.5f * u, text);
                text.setAlpha(255);
                float y = cy + 18 * u;
                if (gameInProgress) {
                    y = layoutButton(BTN_CONTINUE, "CONTINUE", y);
                }
                y = layoutButton(BTN_NEW, "NEW GAME", y);
                y = layoutButton(BTN_ONLINE, "ONLINE VERSUS", y);
                y = layoutButton(BTN_COLOR, "COMET: " + COLOR_NAMES[colorIdx].toUpperCase(), y);
                if (adHost != null && adHost.isPrivacyOptionsRequired()) {
                    y = layoutButton(BTN_PRIVACY, "PRIVACY OPTIONS", y);
                }
                layoutButton(BTN_QUIT, "QUIT", y);
                break;
            }
            case SEARCHING: {
                text.setTextSize(7 * u);
                c.drawText("FINDING A RIVAL", w / 2f, cy, text);
                int dots = (int) (searchTimer * 2) % 4;
                text.setTextSize(5 * u);
                text.setAlpha(200);
                c.drawText("Searching" + "...".substring(0, dots) + "   " + (int) searchTimer + "s",
                        w / 2f, cy + 9 * u, text);
                c.drawText("Both players dodge the same rocks.", w / 2f, cy + 18 * u, text);
                c.drawText("Last comet flying wins!", w / 2f, cy + 24 * u, text);
                text.setAlpha(255);
                layoutButton(BTN_CANCEL, "CANCEL", cy + 32 * u);
                break;
            }
            case COUNTDOWN: {
                long ms = session == null ? 0 : matchStartAt - session.serverNow();
                int n = (int) Math.max(1, Math.ceil(ms / 1000.0));
                text.setTextSize(6 * u);
                c.drawText("RIVAL FOUND!", w / 2f, cy - 14 * u, text);
                text.setTextSize(22 * u);
                c.drawText(String.valueOf(n), w / 2f, cy + 8 * u, text);
                break;
            }
            case PAUSED: {
                text.setTextSize(9 * u);
                c.drawText("PAUSED", w / 2f, cy, text);
                float y = cy + 10 * u;
                y = layoutButton(BTN_RESUME, "RESUME", y);
                y = layoutButton(BTN_NEW, "RESTART", y);
                layoutButton(BTN_MENU, "MAIN MENU", y);
                break;
            }
            case OVER: {
                if (online) drawOnlineOver(c, cy);
                else drawSoloOver(c, cy);
                break;
            }
            default:
                break;
        }
        for (Button b : buttons) drawButton(c, b);

        if (statusTimer > 0 && statusMsg != null) {
            text.setTextSize(4 * u);
            text.setAlpha((int) (255 * Math.min(1f, statusTimer)));
            c.drawText(statusMsg, w / 2f, h * 0.12f + safeTop, text);
            text.setAlpha(255);
        }

        // banner ads only on menu screens, never during play (avoids accidental taps)
        boolean menuVisible = state != State.PLAYING && state != State.COUNTDOWN;
        if (menuVisible != lastMenuVisible) {
            lastMenuVisible = menuVisible;
            final AdHost host = adHost;
            if (host != null) post(() -> host.onMenuVisible(menuVisible));
        }
    }

    private void drawSoloOver(Canvas c, float cy) {
        text.setTextSize(10 * u);
        c.drawText("GAME OVER", w / 2f, cy - 8 * u, text);
        text.setTextSize(16 * u);
        c.drawText(String.valueOf(score), w / 2f, cy + 10 * u, text);
        text.setTextSize(5 * u);
        text.setAlpha(200);
        c.drawText(newBest ? "New best!" : "Best: " + best, w / 2f, cy + 18 * u, text);
        text.setAlpha(255);
        if (overTimer > 0.8f && !waitingForAd) {
            float y = cy + 26 * u;
            if (!revivedThisRun && adHost != null && adHost.isRewardedReady()) {
                y = layoutButton(BTN_REVIVE, "WATCH AD: 2ND LIFE", y);
            }
            y = layoutButton(BTN_AGAIN, "PLAY AGAIN", y);
            layoutButton(BTN_MENU, "MAIN MENU", y);
        }
    }

    private void drawOnlineOver(Canvas c, float cy) {
        String title;
        switch (result) {
            case WIN:
                title = "YOU WIN!";
                break;
            case LOSE:
                title = "YOU LOSE";
                break;
            case DRAW:
                title = "DRAW";
                break;
            default:
                title = "CRASHED!";
                break;
        }
        text.setTextSize(11 * u);
        c.drawText(title, w / 2f, cy - 8 * u, text);
        text.setTextSize(5 * u);
        text.setAlpha(210);
        if (result == Result.PENDING) {
            c.drawText("Waiting for your rival...", w / 2f, cy + 4 * u, text);
        } else if (result == Result.WIN && oppLeft) {
            c.drawText("Your rival left the match.", w / 2f, cy + 4 * u, text);
        } else {
            c.drawText("You " + score + "   Rival " + oppScore, w / 2f, cy + 4 * u, text);
        }
        text.setAlpha(255);
        if (overTimer > 0.8f && result != Result.PENDING) {
            float y = cy + 14 * u;
            y = layoutButton(BTN_ONLINE_AGAIN, "FIND NEW RIVAL", y);
            layoutButton(BTN_MENU, "MAIN MENU", y);
        }
    }

    /** Adds a centered button whose top is at y; returns the y for the next one. */
    private float layoutButton(int id, String label, float y) {
        Button b = new Button(id, label);
        float bw = 62 * u, bh = 10.5f * u;
        b.rect.set((w - bw) / 2f, y, (w + bw) / 2f, y + bh);
        buttons.add(b);
        return y + bh + 3f * u;
    }

    private void drawButton(Canvas c, Button b) {
        float r = 3 * u;
        c.drawRoundRect(b.rect, r, r, btnFill);
        c.drawRoundRect(b.rect, r, r, btnEdge);
        if (b.id == BTN_COLOR) {
            int[] pal = COLORS[colorIdx];
            fill.setColor(pal[1]);
            c.drawCircle(b.rect.left + 6 * u, b.rect.centerY(), 2.2f * u, fill);
        }
        text.setTextSize(5 * u);
        text.setAlpha(255);
        c.drawText(b.label, b.rect.centerX(), b.rect.centerY() + 1.8f * u, text);
    }

    private void onButton(int id) {
        switch (id) {
            case BTN_NEW:
            case BTN_AGAIN:
                startSoloGame();
                break;
            case BTN_CONTINUE:
            case BTN_RESUME:
                state = State.PLAYING;
                break;
            case BTN_ONLINE:
            case BTN_ONLINE_AGAIN:
                startOnline();
                break;
            case BTN_CANCEL:
                cancelSearch();
                break;
            case BTN_REVIVE:
                if (adHost != null && !waitingForAd) {
                    waitingForAd = true;
                    final AdHost host = adHost;
                    post(host::showRewarded);
                }
                break;
            case BTN_PRIVACY:
                if (adHost != null) post(adHost::showPrivacyOptions);
                break;
            case BTN_COLOR:
                colorIdx = (colorIdx + 1) % COLORS.length;
                prefs.edit().putInt(KEY_COLOR, colorIdx).apply();
                break;
            case BTN_MENU:
                leaveOnline();
                state = State.MENU;
                break;
            case BTN_QUIT:
                if (onQuit != null) post(onQuit);
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- input

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        synchronized (lock) {
            float x = (e.getX() - offX) / scale, y = (e.getY() - offY) / scale;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (state == State.PLAYING) {
                        if (pauseRect.contains(x, y)) {
                            state = State.PAUSED;
                            return true;
                        }
                    } else {
                        for (Button b : buttons) {
                            if (b.rect.contains(x, y)) {
                                onButton(b.id);
                                break;
                            }
                        }
                    }
                    // relative drag: the comet keeps its distance from the finger,
                    // so the finger never hides it
                    dragDX = px - x;
                    dragDY = py - y;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (state == State.PLAYING || state == State.COUNTDOWN) {
                        float pr = playerRadius();
                        targetX = clamp(x + dragDX, pr, w - pr);
                        targetY = clamp(y + dragDY, h * 0.25f, h - pr - 2);
                        if (state == State.COUNTDOWN) {
                            // keep everyone on the start line until the countdown ends
                            targetX = px;
                            targetY = py;
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    performClick();
                    return true;
                default:
                    return true;
            }
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
