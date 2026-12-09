package com.wesly7719.cometdodge;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowInsets;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.Random;

/**
 * Comet Dodge: drag the comet to dodge falling rocks and collect stars.
 * Everything is drawn on a SurfaceView from a single game thread.
 */
public class GameView extends SurfaceView implements SurfaceHolder.Callback, Runnable {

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

    private enum State { MENU, PLAYING, PAUSED, OVER }

    // ---- game objects ----
    private static final class Rock {
        float x, y, r, vx, vy, rot, spin;
        float[] shape; // radius multipliers around the circle
    }

    private static final class Star {
        float x, y, vy, phase;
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
            BTN_RESUME = 5, BTN_MENU = 6, BTN_AGAIN = 7, BTN_REVIVE = 8, BTN_PRIVACY = 9;

    // comet palettes: head, tail-near, tail-far, glow
    private static final String[] COLOR_NAMES = {"Gold", "Ice", "Plasma", "Lime", "Ruby"};
    private static final int[][] COLORS = {
            {0xFFFFE9A8, 0xFFFFDC3C, 0xFFFF8C3C, 0xFFFFC86E},
            {0xFFD8F4FF, 0xFF7FE0FF, 0xFF3A7BFF, 0xFF8FD8FF},
            {0xFFFFD6F6, 0xFFFF7AE0, 0xFF9B4DFF, 0xFFFF9AF0},
            {0xFFEFFFC8, 0xFFB6FF5A, 0xFF2FCB6B, 0xFFC8FF8C},
            {0xFFFFD0D0, 0xFFFF6B6B, 0xFFC8143C, 0xFFFF8C8C},
    };
    private static final String KEY_COLOR = "color";

    private static final int TRAIL_LEN = 18;
    private static final String PREFS = "comet_dodge";
    private static final String KEY_BEST = "best";

    private final Object lock = new Object();
    private final Random rnd = new Random();
    private final SharedPreferences prefs;

    private Thread thread;
    private volatile boolean running;
    private boolean surfaceReady;

    private int w, h;
    private float u; // 1% of screen width
    private float safeTop;

    private State state = State.MENU;
    private boolean gameInProgress;
    private int colorIdx;
    private Runnable onQuit;
    private AdHost adHost;
    private boolean revivedThisRun, waitingForAd, lastMenuVisible;
    private float shield; // seconds of invulnerability after a revive
    private final ArrayList<Button> buttons = new ArrayList<>();
    private final RectF pauseRect = new RectF();
    private final Paint btnFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint btnEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float time, bonus, spawnTimer, starTimer, overTimer, readyPulse;
    private int score, best;
    private boolean newBest;

    private float px, py, targetX, targetY, dragDX, dragDY;
    private final float[] trailX = new float[TRAIL_LEN];
    private final float[] trailY = new float[TRAIL_LEN];
    private int trailHead;

    private final ArrayList<Rock> rocks = new ArrayList<>();
    private final ArrayList<Star> stars = new ArrayList<>();
    private final ArrayList<Particle> particles = new ArrayList<>();
    private final ArrayList<BgStar> bgStars = new ArrayList<>();

    // ---- paints ----
    private final Paint bgPaint = new Paint();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rockEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    public GameView(Context context) {
        super(context);
        getHolder().addCallback(this);
        setFocusable(true);
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        best = prefs.getInt(KEY_BEST, 0);
        colorIdx = Math.max(0, Math.min(COLORS.length - 1, prefs.getInt(KEY_COLOR, 0)));
        btnFill.setColor(Color.argb(150, 30, 36, 80));
        btnEdge.setStyle(Paint.Style.STROKE);
        btnEdge.setColor(Color.argb(200, 159, 180, 255));

        rockPaint.setColor(Color.rgb(122, 104, 140));
        rockEdge.setColor(Color.rgb(176, 158, 196));
        rockEdge.setStyle(Paint.Style.STROKE);
        text.setColor(Color.WHITE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
    }

    // ---------------------------------------------------------------- lifecycle

    public void resume() {
        running = true;
        startThreadIfReady();
    }

    public void pause() {
        running = false;
        synchronized (lock) {
            if (state == State.PLAYING) state = State.PAUSED;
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
            boolean first = w == 0;
            w = width;
            h = height;
            u = Math.min(width, height * 0.6f) / 100f; // works in portrait and landscape
            rockEdge.setStrokeWidth(0.5f * u);
            btnEdge.setStrokeWidth(0.5f * u);
            bgPaint.setShader(new LinearGradient(0, 0, 0, h,
                    Color.rgb(11, 16, 38), Color.rgb(36, 20, 64), Shader.TileMode.CLAMP));
            buildBackground();
            if (first || !gameInProgress) placePlayerAtStart();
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
        safeTop = top;
        return super.onApplyWindowInsets(insets);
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
            float dt = Math.min((now - last) / 1_000_000_000f, 0.05f);
            last = now;

            SurfaceHolder holder = getHolder();
            Canvas c = null;
            try {
                c = holder.lockHardwareCanvas();
                if (c == null) continue;
                synchronized (lock) {
                    if (w > 0) {
                        update(dt);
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
        for (int i = 0; i < 90; i++) {
            BgStar s = new BgStar();
            s.x = rnd.nextFloat() * w;
            s.y = rnd.nextFloat() * h;
            int layer = i % 3;
            s.speed = (4 + layer * 7) * u;
            s.size = (0.25f + layer * 0.2f) * u;
            s.alpha = 90 + layer * 55;
            bgStars.add(s);
        }
    }

    private void placePlayerAtStart() {
        px = targetX = w / 2f;
        py = targetY = h * 0.78f;
        for (int i = 0; i < TRAIL_LEN; i++) {
            trailX[i] = px;
            trailY[i] = py;
        }
    }

    private void startGame() {
        rocks.clear();
        stars.clear();
        particles.clear();
        time = bonus = 0;
        spawnTimer = 0.6f;
        starTimer = 2f;
        score = 0;
        newBest = false;
        revivedThisRun = false;
        shield = 0;
        placePlayerAtStart();
        gameInProgress = true;
        state = State.PLAYING;
    }

    public void setAdHost(AdHost host) {
        adHost = host;
    }

    /** The rewarded ad closed. earned is true if the player watched it to the end. */
    public void onRewardResult(boolean earned) {
        synchronized (lock) {
            waitingForAd = false;
            if (!earned || state != State.OVER) return;
            // second life: clear the nearby rocks, keep the score, wait for a tap
            revivedThisRun = true;
            rocks.clear();
            particles.clear();
            spawnTimer = 1.2f;
            shield = 2.5f;
            gameInProgress = true;
            state = State.PAUSED;
        }
    }

    /** Called from the activity when the user quits. */
    public void setOnQuit(Runnable r) {
        onQuit = r;
    }

    /** Back button: returns false when the app should close. */
    public boolean onBack() {
        synchronized (lock) {
            switch (state) {
                case PLAYING:
                    state = State.PAUSED;
                    return true;
                case PAUSED:
                case OVER:
                    state = State.MENU;
                    return true;
                default:
                    return false;
            }
        }
    }

    private float playerRadius() {
        return 3.2f * u;
    }

    // ---------------------------------------------------------------- update

    private void update(float dt) {
        readyPulse += dt;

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

        if (state == State.OVER) {
            overTimer += dt;
            return;
        }
        if (state != State.PLAYING) return;

        time += dt;
        if (shield > 0) shield -= dt;

        // player eases toward the finger
        float k = 1f - (float) Math.exp(-18f * dt);
        px += (targetX - px) * k;
        py += (targetY - py) * k;
        trailHead = (trailHead + 1) % TRAIL_LEN;
        trailX[trailHead] = px;
        trailY[trailHead] = py;

        // difficulty ramps with time
        spawnTimer -= dt;
        if (spawnTimer <= 0) {
            spawnRock();
            spawnTimer = Math.max(0.22f, 0.85f - time * 0.012f) * (0.7f + rnd.nextFloat() * 0.6f);
        }
        starTimer -= dt;
        if (starTimer <= 0) {
            spawnStar();
            starTimer = 2.2f + rnd.nextFloat() * 1.6f;
        }

        float pr = playerRadius();

        for (Iterator<Rock> it = rocks.iterator(); it.hasNext(); ) {
            Rock r = it.next();
            r.x += r.vx * dt;
            r.y += r.vy * dt;
            r.rot += r.spin * dt;
            if (r.y - r.r > h) {
                it.remove();
                continue;
            }
            float dx = r.x - px, dy = r.y - py;
            float hit = r.r * 0.82f + pr * 0.8f; // a little forgiving
            if (shield <= 0 && dx * dx + dy * dy < hit * hit) {
                crash();
                return;
            }
        }

        for (Iterator<Star> it = stars.iterator(); it.hasNext(); ) {
            Star s = it.next();
            s.y += s.vy * dt;
            s.phase += dt * 4f;
            if (s.y > h + 5 * u) {
                it.remove();
                continue;
            }
            float dx = s.x - px, dy = s.y - py;
            float reach = pr + 3.5f * u;
            if (dx * dx + dy * dy < reach * reach) {
                bonus += 25;
                burst(s.x, s.y, 14, Color.rgb(255, 214, 90), 30 * u);
                it.remove();
            }
        }

        score = (int) (time * 10) + (int) bonus;
    }

    private void spawnRock() {
        Rock r = new Rock();
        r.r = (3.5f + rnd.nextFloat() * 5.5f) * u;
        r.x = r.r + rnd.nextFloat() * (w - 2 * r.r);
        r.y = -r.r - 2 * u;
        float speed = Math.min(30f + time * 1.4f, 95f) * u;
        r.vy = speed * (0.75f + rnd.nextFloat() * 0.5f);
        r.vx = (rnd.nextFloat() - 0.5f) * 12f * u;
        r.spin = (rnd.nextFloat() - 0.5f) * 3f;
        int n = 9;
        r.shape = new float[n];
        for (int i = 0; i < n; i++) r.shape[i] = 0.8f + rnd.nextFloat() * 0.3f;
        rocks.add(r);
    }

    private void spawnStar() {
        Star s = new Star();
        s.x = 6 * u + rnd.nextFloat() * (w - 12 * u);
        s.y = -4 * u;
        s.vy = (22f + Math.min(time, 60f) * 0.5f) * u;
        stars.add(s);
    }

    private void crash() {
        state = State.OVER;
        gameInProgress = false;
        overTimer = 0;
        burst(px, py, 40, Color.rgb(255, 150, 70), 55 * u);
        burst(px, py, 20, Color.WHITE, 35 * u);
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
            p.size = (0.4f + rnd.nextFloat() * 0.8f) * u;
            p.color = color;
            particles.add(p);
        }
    }

    private void updateParticles(float dt) {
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

    // ---------------------------------------------------------------- draw

    private void render(Canvas c) {
        c.drawRect(0, 0, w, h, bgPaint);

        fill.setShader(null);
        fill.setColor(Color.WHITE);
        for (BgStar s : bgStars) {
            fill.setAlpha(s.alpha);
            c.drawCircle(s.x, s.y, s.size, fill);
        }
        fill.setAlpha(255);

        for (Star s : stars) drawStar(c, s);
        for (Rock r : rocks) drawRock(c, r);
        boolean blink = shield > 0 && ((int) (shield * 8)) % 2 == 0;
        if ((state == State.PLAYING || state == State.PAUSED) && !blink) drawComet(c);
        else if (state == State.MENU) drawCometPreview(c, w / 2f + 12 * u, h * 0.34f - 22 * u);

        for (Particle p : particles) {
            fill.setColor(p.color);
            fill.setAlpha((int) (255 * (p.life / p.maxLife)));
            c.drawCircle(p.x, p.y, p.size, fill);
        }
        fill.setAlpha(255);

        drawHud(c);
    }

    private static int lerpColor(int a, int b, float t) {
        int r = (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t);
        int g = (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t);
        int bl = (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t);
        return Color.rgb(r, g, bl);
    }

    private void drawComet(Canvas c) {
        int[] pal = COLORS[colorIdx];
        float pr = playerRadius();
        // tail: older trail points are smaller and fainter
        for (int i = TRAIL_LEN - 1; i >= 1; i--) {
            int idx = (trailHead - i + TRAIL_LEN) % TRAIL_LEN;
            float t = 1f - i / (float) TRAIL_LEN;
            fill.setColor(lerpColor(pal[2], pal[1], t));
            fill.setAlpha((int) (170 * t));
            c.drawCircle(trailX[idx], trailY[idx] + i * 0.9f * u, pr * (0.35f + 0.6f * t), fill);
        }
        drawCometHead(c, px, py, pr, pal);
    }

    private void drawCometHead(Canvas c, float x, float y, float pr, int[] pal) {
        int g = pal[3];
        glow.setShader(new RadialGradient(x, y, pr * 2.6f,
                Color.argb(150, Color.red(g), Color.green(g), Color.blue(g)),
                Color.argb(0, Color.red(g), Color.green(g), Color.blue(g)), Shader.TileMode.CLAMP));
        c.drawCircle(x, y, pr * 2.6f, glow);
        fill.setColor(pal[0]);
        fill.setAlpha(255);
        c.drawCircle(x, y, pr, fill);
        fill.setColor(Color.WHITE);
        c.drawCircle(x - pr * 0.25f, y - pr * 0.25f, pr * 0.45f, fill);
    }

    /** A comet flying up-right, used on the menu to show the chosen color. */
    private void drawCometPreview(Canvas c, float x, float y) {
        int[] pal = COLORS[colorIdx];
        float pr = 4.5f * u;
        y += (float) Math.sin(readyPulse * 2f) * 1.5f * u;
        for (int i = 16; i >= 1; i--) {
            float t = 1f - i / 17f;
            fill.setColor(lerpColor(pal[2], pal[1], t));
            fill.setAlpha((int) (170 * t));
            c.drawCircle(x - i * 1.6f * u, y + i * 1.6f * u, pr * (0.35f + 0.6f * t), fill);
        }
        drawCometHead(c, x, y, pr, pal);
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
        float outer = 3f * u * (1f + 0.12f * (float) Math.sin(s.phase));
        float inner = outer * 0.45f;
        path.reset();
        for (int i = 0; i < 10; i++) {
            double a = -Math.PI / 2 + i * Math.PI / 5;
            float rr = (i % 2 == 0) ? outer : inner;
            float x = s.x + (float) Math.cos(a) * rr;
            float y = s.y + (float) Math.sin(a) * rr;
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        path.close();
        fill.setColor(Color.rgb(255, 214, 90));
        c.drawPath(path, fill);
    }

    private void drawHud(Canvas c) {
        buttons.clear();
        float top = safeTop + 9 * u;
        if (state == State.PLAYING || state == State.PAUSED) {
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(7 * u);
            text.setAlpha(255);
            c.drawText(String.valueOf(score), 5 * u, top, text);
            text.setTextSize(3.6f * u);
            text.setAlpha(170);
            c.drawText("BEST " + best, 5 * u, top + 5 * u, text);
            text.setTextAlign(Paint.Align.CENTER);
            text.setAlpha(255);
        }
        if (state == State.PLAYING) {
            // pause button, top right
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
        }

        float cy = h * 0.4f;
        switch (state) {
            case MENU: {
                cy = h * 0.34f;
                text.setTextSize(11 * u);
                c.drawText("COMET DODGE", w / 2f, cy, text);
                text.setTextSize(4 * u);
                text.setAlpha(190);
                c.drawText("Drag to steer. Dodge rocks. Grab stars.", w / 2f, cy + 7 * u, text);
                if (best > 0) c.drawText("Best: " + best, w / 2f, cy + 12.5f * u, text);
                text.setAlpha(255);
                float y = cy + 20 * u;
                if (gameInProgress) {
                    y = layoutButton(BTN_CONTINUE, "CONTINUE", y);
                }
                y = layoutButton(BTN_NEW, "NEW GAME", y);
                y = layoutButton(BTN_COLOR, "COMET: " + COLOR_NAMES[colorIdx].toUpperCase(), y);
                if (adHost != null && adHost.isPrivacyOptionsRequired()) {
                    y = layoutButton(BTN_PRIVACY, "PRIVACY OPTIONS", y);
                }
                layoutButton(BTN_QUIT, "QUIT", y);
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
                break;
            }
            default:
                break;
        }
        for (Button b : buttons) drawButton(c, b);

        // banner ads only on menu screens, never during play (avoids accidental taps)
        boolean menuVisible = state != State.PLAYING;
        if (menuVisible != lastMenuVisible) {
            lastMenuVisible = menuVisible;
            final AdHost host = adHost;
            if (host != null) post(() -> host.onMenuVisible(menuVisible));
        }
    }

    /** Adds a centered button whose top is at y; returns the y for the next one. */
    private float layoutButton(int id, String label, float y) {
        Button b = new Button(id, label);
        float bw = 62 * u, bh = 12 * u;
        b.rect.set((w - bw) / 2f, y, (w + bw) / 2f, y + bh);
        buttons.add(b);
        return y + bh + 3.5f * u;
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
                startGame();
                break;
            case BTN_CONTINUE:
            case BTN_RESUME:
                state = State.PLAYING;
                break;
            case BTN_COLOR:
                colorIdx = (colorIdx + 1) % COLORS.length;
                prefs.edit().putInt(KEY_COLOR, colorIdx).apply();
                break;
            case BTN_MENU:
                state = State.MENU;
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
            float x = e.getX(), y = e.getY();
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
                    if (state == State.PLAYING) {
                        float pr = playerRadius();
                        targetX = clamp(x + dragDX, pr, w - pr);
                        targetY = clamp(y + dragDY, h * 0.25f, h - pr - 2 * u);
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
