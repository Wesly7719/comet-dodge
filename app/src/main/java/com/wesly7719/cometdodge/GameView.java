package com.wesly7719.cometdodge;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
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

    private enum State { READY, PLAYING, PAUSED, OVER }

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

    private State state = State.READY;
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
            u = width / 100f;
            rockEdge.setStrokeWidth(0.5f * u);
            bgPaint.setShader(new LinearGradient(0, 0, 0, h,
                    Color.rgb(11, 16, 38), Color.rgb(36, 20, 64), Shader.TileMode.CLAMP));
            buildBackground();
            if (first || state == State.READY) placePlayerAtStart();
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
        placePlayerAtStart();
        state = State.PLAYING;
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
            if (dx * dx + dy * dy < hit * hit) {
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
        if (state != State.OVER) drawComet(c);

        for (Particle p : particles) {
            fill.setColor(p.color);
            fill.setAlpha((int) (255 * (p.life / p.maxLife)));
            c.drawCircle(p.x, p.y, p.size, fill);
        }
        fill.setAlpha(255);

        drawHud(c);
    }

    private void drawComet(Canvas c) {
        float pr = playerRadius();
        // tail: older trail points are smaller and fainter
        for (int i = TRAIL_LEN - 1; i >= 1; i--) {
            int idx = (trailHead - i + TRAIL_LEN) % TRAIL_LEN;
            float t = 1f - i / (float) TRAIL_LEN;
            fill.setColor(Color.rgb(255, 140 + (int) (80 * t), 60));
            fill.setAlpha((int) (170 * t));
            c.drawCircle(trailX[idx], trailY[idx] + i * 0.9f * u, pr * (0.35f + 0.6f * t), fill);
        }
        // glow
        glow.setShader(new RadialGradient(px, py, pr * 2.6f,
                Color.argb(150, 255, 200, 110), Color.argb(0, 255, 140, 60), Shader.TileMode.CLAMP));
        c.drawCircle(px, py, pr * 2.6f, glow);
        fill.setColor(Color.rgb(255, 233, 168));
        fill.setAlpha(255);
        c.drawCircle(px, py, pr, fill);
        fill.setColor(Color.WHITE);
        c.drawCircle(px - pr * 0.25f, py - pr * 0.25f, pr * 0.45f, fill);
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
        float top = safeTop + 9 * u;
        if (state == State.PLAYING || state == State.PAUSED) {
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(7 * u);
            text.setAlpha(255);
            c.drawText(String.valueOf(score), 5 * u, top, text);
            text.setTextAlign(Paint.Align.RIGHT);
            text.setTextSize(4 * u);
            text.setAlpha(170);
            c.drawText("BEST " + best, w - 5 * u, top - 1.5f * u, text);
            text.setTextAlign(Paint.Align.CENTER);
            text.setAlpha(255);
        }

        float cy = h * 0.4f;
        switch (state) {
            case READY:
                text.setTextSize(11 * u);
                c.drawText("COMET DODGE", w / 2f, cy, text);
                text.setTextSize(4.5f * u);
                text.setAlpha(200);
                c.drawText("Drag to steer. Dodge the rocks.", w / 2f, cy + 9 * u, text);
                c.drawText("Grab stars for bonus points.", w / 2f, cy + 15 * u, text);
                text.setAlpha((int) (155 + 100 * Math.abs(Math.sin(readyPulse * 2.5))));
                text.setTextSize(6 * u);
                c.drawText("TAP TO START", w / 2f, cy + 30 * u, text);
                if (best > 0) {
                    text.setAlpha(170);
                    text.setTextSize(4.5f * u);
                    c.drawText("Best: " + best, w / 2f, cy + 40 * u, text);
                }
                text.setAlpha(255);
                break;
            case PAUSED:
                text.setTextSize(9 * u);
                c.drawText("PAUSED", w / 2f, cy, text);
                text.setTextSize(5 * u);
                c.drawText("Tap to resume", w / 2f, cy + 10 * u, text);
                break;
            case OVER:
                text.setTextSize(10 * u);
                c.drawText("GAME OVER", w / 2f, cy, text);
                text.setTextSize(16 * u);
                c.drawText(String.valueOf(score), w / 2f, cy + 20 * u, text);
                text.setTextSize(5 * u);
                text.setAlpha(200);
                c.drawText(newBest ? "New best!" : "Best: " + best, w / 2f, cy + 30 * u, text);
                if (overTimer > 0.8f) {
                    text.setAlpha((int) (155 + 100 * Math.abs(Math.sin(readyPulse * 2.5))));
                    text.setTextSize(6 * u);
                    c.drawText("TAP TO PLAY AGAIN", w / 2f, cy + 45 * u, text);
                }
                text.setAlpha(255);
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
                    if (state == State.READY) {
                        startGame();
                    } else if (state == State.PAUSED) {
                        state = State.PLAYING;
                    } else if (state == State.OVER) {
                        if (overTimer > 0.8f) startGame();
                        else return true;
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
