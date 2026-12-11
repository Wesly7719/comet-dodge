package com.wesly7719.cometdodge;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.MutableData;
import com.google.firebase.database.Transaction;
import com.google.firebase.database.ValueEventListener;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Online versus over Firebase Realtime Database. No game server: the two phones
 * meet in a one-slot lobby, share a random seed and a start time, and then only
 * send their comet position and whether they are still alive.
 *
 * Database layout:
 *   lobby                 {uid, matchId, ts}      one waiting player at a time
 *   matches/{id}/host     {uid, x, y, alive, score, deathStep, left, stars: {s<id>: step}}
 *   matches/{id}/guest    same as host
 *   matches/{id}/start    {seed, at}              written by the host
 *
 * All Listener callbacks arrive on the main thread.
 */
public final class OnlineSession {

    public interface Listener {
        void onMatchFound(long seed, long startAtServerMs, boolean host);

        void onOpponentUpdate(float x, float y, boolean alive, int score, long deathStep, boolean left);

        /** Every star the rival has taken so far: star id -> simulation step. */
        void onOpponentStars(Map<Integer, Long> taken);

        void onOnlineError(String message);
    }

    private static final long LOBBY_STALE_MS = 30_000;
    private static final long LOBBY_REFRESH_MS = 12_000;
    private static final long GUEST_START_TIMEOUT_MS = 8_000;
    private static final long COUNTDOWN_MS = 3_500;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Random random = new Random();
    private final FirebaseAuth auth;
    private final FirebaseDatabase db;
    private Listener listener;

    private volatile long serverOffset;
    private String uid;

    // current attempt; a new findMatch() or leave() bumps the generation so stale callbacks are ignored
    private int generation;
    private String matchId;
    private boolean isHost;
    private boolean started;
    private boolean inLobby;
    private DatabaseReference myRef;
    private DatabaseReference oppRef;
    private DatabaseReference startRef;
    private ValueEventListener oppListener;
    private ValueEventListener startListener;
    private Runnable pendingTimer;

    /** Returns null when this build has no Firebase settings, so online play is off. */
    public static OnlineSession createIfConfigured(Context context) {
        String apiKey = context.getString(R.string.firebase_api_key);
        String appId = context.getString(R.string.firebase_app_id);
        String projectId = context.getString(R.string.firebase_project_id);
        String dbUrl = context.getString(R.string.firebase_database_url);
        if (TextUtils.isEmpty(apiKey) || TextUtils.isEmpty(appId)
                || TextUtils.isEmpty(projectId) || TextUtils.isEmpty(dbUrl)) {
            return null;
        }
        try {
            FirebaseOptions options = new FirebaseOptions.Builder()
                    .setApiKey(apiKey)
                    .setApplicationId(appId)
                    .setProjectId(projectId)
                    .setDatabaseUrl(dbUrl)
                    .build();
            FirebaseApp app;
            try {
                app = FirebaseApp.getInstance("comet");
            } catch (IllegalStateException notYet) {
                app = FirebaseApp.initializeApp(context.getApplicationContext(), options, "comet");
            }
            return new OnlineSession(app, dbUrl);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private OnlineSession(FirebaseApp app, String dbUrl) {
        auth = FirebaseAuth.getInstance(app);
        db = FirebaseDatabase.getInstance(app, dbUrl);
        db.getReference(".info/serverTimeOffset").addValueEventListener(new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                Object v = snapshot.getValue();
                if (v instanceof Number) serverOffset = ((Number) v).longValue();
            }

            @Override
            public void onCancelled(DatabaseError error) {
            }
        });
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** The current time on the database server, in milliseconds. */
    public long serverNow() {
        return System.currentTimeMillis() + serverOffset;
    }

    // ---------------------------------------------------------------- matchmaking

    /** Look for a rival. Safe to call from any thread. */
    public void findMatch() {
        main.post(() -> {
            cleanup(false);
            final int gen = ++generation;
            FirebaseUser user = auth.getCurrentUser();
            if (user != null) {
                uid = user.getUid();
                db.goOnline();
                joinLobby(gen);
                return;
            }
            auth.signInAnonymously().addOnCompleteListener(task -> {
                if (gen != generation) return;
                if (!task.isSuccessful() || auth.getCurrentUser() == null) {
                    fail(gen, "Can't connect. Check your internet and try again.");
                    return;
                }
                uid = auth.getCurrentUser().getUid();
                db.goOnline();
                joinLobby(gen);
            });
        });
    }

    private void joinLobby(final int gen) {
        final String newMatchId = db.getReference("matches").push().getKey();
        final String[] taken = {null};
        db.getReference("lobby").runTransaction(new Transaction.Handler() {
            @Override
            public Transaction.Result doTransaction(MutableData data) {
                taken[0] = null;
                Object v = data.getValue();
                if (v instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) v;
                    Object otherUid = m.get("uid");
                    Object otherMatch = m.get("matchId");
                    Object ts = m.get("ts");
                    long t = ts instanceof Number ? ((Number) ts).longValue() : 0;
                    boolean fresh = serverNow() - t < LOBBY_STALE_MS;
                    if (fresh && otherMatch != null && otherUid != null && !otherUid.equals(uid)) {
                        // someone is waiting: take their slot and join their match
                        taken[0] = otherMatch.toString();
                        data.setValue(null);
                        return Transaction.success(data);
                    }
                }
                data.setValue(lobbyEntry(newMatchId));
                return Transaction.success(data);
            }

            @Override
            public void onComplete(DatabaseError error, boolean committed, DataSnapshot snapshot) {
                main.post(() -> {
                    if (gen != generation) return;
                    if (error != null || !committed) {
                        fail(gen, "Can't reach the game server. Try again.");
                        return;
                    }
                    if (taken[0] != null) {
                        joinAsGuest(gen, taken[0]);
                    } else {
                        inLobby = true;
                        hostMatch(gen, newMatchId);
                    }
                });
            }
        });
    }

    private Map<String, Object> lobbyEntry(String id) {
        Map<String, Object> m = new HashMap<>();
        m.put("uid", uid);
        m.put("matchId", id);
        m.put("ts", serverNow());
        return m;
    }

    private void hostMatch(final int gen, final String id) {
        matchId = id;
        isHost = true;
        started = false;
        DatabaseReference match = db.getReference("matches").child(id);
        myRef = match.child("host");
        oppRef = match.child("guest");
        startRef = match.child("start");
        writeJoin();
        listenForStart(gen);
        oppListener = oppRef.addValueEventListener(new OpponentListener(gen) {
            @Override
            void onFirstSeen() {
                // a guest arrived: leave the lobby and pick the seed and start time
                if (started) return;
                started = true;
                inLobby = false;
                Map<String, Object> start = new HashMap<>();
                start.put("seed", random.nextLong());
                start.put("at", serverNow() + COUNTDOWN_MS);
                startRef.setValue(start);
            }
        });
        scheduleLobbyRefresh(gen);
    }

    /** Keep our lobby entry fresh while we wait, so others don't treat it as stale. */
    private void scheduleLobbyRefresh(final int gen) {
        setTimer(() -> {
            if (gen != generation || started || !inLobby) return;
            db.getReference("lobby").runTransaction(new Transaction.Handler() {
                @Override
                public Transaction.Result doTransaction(MutableData data) {
                    Object v = data.getValue();
                    if (v instanceof Map && uid.equals(((Map<?, ?>) v).get("uid"))) {
                        data.setValue(lobbyEntry(matchId));
                    } else if (v == null && !started) {
                        // our entry was cleared without a guest arriving: put it back
                        data.setValue(lobbyEntry(matchId));
                    }
                    return Transaction.success(data);
                }

                @Override
                public void onComplete(DatabaseError error, boolean committed, DataSnapshot snapshot) {
                }
            });
            scheduleLobbyRefresh(gen);
        }, LOBBY_REFRESH_MS);
    }

    private void joinAsGuest(final int gen, String id) {
        matchId = id;
        isHost = false;
        started = false;
        DatabaseReference match = db.getReference("matches").child(id);
        myRef = match.child("guest");
        oppRef = match.child("host");
        startRef = match.child("start");
        writeJoin();
        listenForStart(gen);
        oppListener = oppRef.addValueEventListener(new OpponentListener(gen));
        // if the host vanished, try again with a fresh search
        setTimer(() -> {
            if (gen != generation || started) return;
            findMatch();
        }, GUEST_START_TIMEOUT_MS);
    }

    private void writeJoin() {
        Map<String, Object> me = new HashMap<>();
        me.put("uid", uid);
        me.put("x", 50);
        me.put("y", 140);
        me.put("alive", true);
        me.put("score", 0);
        me.put("deathStep", -1);
        me.put("left", false);
        myRef.setValue(me);
        // if we drop off the network, the rival is told we left
        Map<String, Object> gone = new HashMap<>();
        gone.put("alive", false);
        gone.put("left", true);
        myRef.onDisconnect().updateChildren(gone);
    }

    private void listenForStart(final int gen) {
        startListener = startRef.addValueEventListener(new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                if (gen != generation || !snapshot.exists()) return;
                Object seed = snapshot.child("seed").getValue();
                Object at = snapshot.child("at").getValue();
                if (!(seed instanceof Number) || !(at instanceof Number)) return;
                started = true;
                cancelTimer();
                if (listener != null) {
                    listener.onMatchFound(((Number) seed).longValue(), ((Number) at).longValue(), isHost);
                }
            }

            @Override
            public void onCancelled(DatabaseError error) {
                fail(gen, "Lost connection to the match.");
            }
        });
    }

    private class OpponentListener implements ValueEventListener {
        private final int gen;
        private boolean seen;

        OpponentListener(int gen) {
            this.gen = gen;
        }

        void onFirstSeen() {
        }

        @Override
        public void onDataChange(DataSnapshot s) {
            if (gen != generation || !s.exists() || !s.hasChild("uid")) return;
            if (!seen) {
                seen = true;
                onFirstSeen();
            }
            if (!started || listener == null) return;
            listener.onOpponentUpdate(
                    num(s, "x", 50f), num(s, "y", 140f),
                    !Boolean.FALSE.equals(s.child("alive").getValue()),
                    (int) num(s, "score", 0f),
                    (long) num(s, "deathStep", -1f),
                    Boolean.TRUE.equals(s.child("left").getValue()));
            DataSnapshot st = s.child("stars");
            if (st.exists()) {
                Map<Integer, Long> taken = new HashMap<>();
                for (DataSnapshot c : st.getChildren()) {
                    String k = c.getKey();
                    Object v = c.getValue();
                    if (k == null || !k.startsWith("s") || !(v instanceof Number)) continue;
                    try {
                        taken.put(Integer.parseInt(k.substring(1)), ((Number) v).longValue());
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (!taken.isEmpty()) listener.onOpponentStars(taken);
            }
        }

        @Override
        public void onCancelled(DatabaseError error) {
            fail(gen, "Lost connection to the match.");
        }
    }

    private static float num(DataSnapshot s, String key, float fallback) {
        Object v = s.child(key).getValue();
        return v instanceof Number ? ((Number) v).floatValue() : fallback;
    }

    // ---------------------------------------------------------------- during a match

    /** Send our comet's state. Safe to call from the game thread. */
    public void sendState(float x, float y, boolean alive, int score, long deathStep, boolean left) {
        DatabaseReference ref = myRef;
        if (ref == null) return;
        Map<String, Object> m = new HashMap<>();
        m.put("x", Math.round(x * 10f) / 10f);
        m.put("y", Math.round(y * 10f) / 10f);
        m.put("alive", alive);
        m.put("score", score);
        m.put("deathStep", deathStep);
        if (left) m.put("left", true);
        ref.updateChildren(m);
    }

    /** Tell the rival we took a star, so it disappears on their screen too. Safe from any thread. */
    public void sendStarTaken(int starId, long step) {
        DatabaseReference ref = myRef;
        if (ref == null) return;
        ref.child("stars").child("s" + starId).setValue(step);
    }

    /** Stop searching or playing. forfeit tells the rival we gave up. Safe from any thread. */
    public void leave(final boolean forfeit) {
        main.post(() -> cleanup(forfeit));
    }

    private void cleanup(boolean forfeit) {
        generation++;
        cancelTimer();
        if (oppRef != null && oppListener != null) oppRef.removeEventListener(oppListener);
        if (startRef != null && startListener != null) startRef.removeEventListener(startListener);
        if (myRef != null) {
            if (forfeit) {
                Map<String, Object> m = new HashMap<>();
                m.put("alive", false);
                m.put("left", true);
                myRef.updateChildren(m);
            }
            myRef.onDisconnect().cancel();
        }
        if (inLobby && uid != null) {
            final String myUid = uid;
            db.getReference("lobby").runTransaction(new Transaction.Handler() {
                @Override
                public Transaction.Result doTransaction(MutableData data) {
                    Object v = data.getValue();
                    if (v instanceof Map && myUid.equals(((Map<?, ?>) v).get("uid"))) {
                        data.setValue(null);
                    }
                    return Transaction.success(data);
                }

                @Override
                public void onComplete(DatabaseError error, boolean committed, DataSnapshot snapshot) {
                }
            });
        }
        inLobby = false;
        oppListener = null;
        startListener = null;
        myRef = oppRef = startRef = null;
        matchId = null;
        started = false;
    }

    private void fail(int gen, String message) {
        main.post(() -> {
            if (gen != generation) return;
            cleanup(false);
            if (listener != null) listener.onOnlineError(message);
        });
    }

    private void setTimer(Runnable r, long delayMs) {
        cancelTimer();
        pendingTimer = r;
        main.postDelayed(r, delayMs);
    }

    private void cancelTimer() {
        if (pendingTimer != null) {
            main.removeCallbacks(pendingTimer);
            pendingTimer = null;
        }
    }
}
