package com.duelsync.core;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * The head-angle signal: the player looks at one exact angle (A), then another (B), switching after a
 * random {@link #MIN_PHASE_MS}-{@link #MAX_PHASE_MS} each time. A new random code is used for every game. Other clients get a player's angle in the very packet that makes them appear,
 * and again whenever it changes, so seeing A and B from the same player identifies them within
 * about half a second, without needing to watch a whole move.
 *
 * Angles are in the server's units (1/256 of a turn): code "yawA,pitchA,yawB,pitchB".
 */
public final class LookCode {
    public static final long MIN_PHASE_MS = 200, MAX_PHASE_MS = 600;
    /** How long to remember other players' angles (the partner's new code may come late over the relay). */
    public static final long HISTORY_MS = 6000;
    /** Both angles must show up from the same player within this time. */
    public static final long WINDOW_MS = 3000;

    private LookCode() {}

    /** A new random code: two far-apart directions, one looking down, one looking up. */
    public static String random(Random r) {
        int ya = r.nextInt(256);
        int yb = (ya + 96 + r.nextInt(64)) & 255;           // roughly the other way
        int pa = 22 + r.nextInt(20);                         // ~31-59 degrees down
        int pb = -(22 + r.nextInt(20));                      // ~31-59 degrees up
        return ya + "," + pa + "," + yb + "," + pb;
    }

    /** {yawA, pitchA, yawB, pitchB}, or null if not a valid code. */
    public static int[] parse(String code) {
        if (code == null) return null;
        String[] parts = code.split(",");
        if (parts.length != 4) return null;
        try {
            int[] v = new int[4];
            for (int i = 0; i < 4; i++) v[i] = Integer.parseInt(parts[i].trim());
            if (v[0] < 0 || v[0] > 255 || v[2] < 0 || v[2] > 255) return null;
            if (v[1] < 15 || v[1] > 60 || v[3] > -15 || v[3] < -60) return null;
            return v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** How long to hold the current angle before switching. */
    public static long nextPhase(Random r) {
        return MIN_PHASE_MS + (long) (r.nextDouble() * (MAX_PHASE_MS - MIN_PHASE_MS));
    }

    /** Degrees to set so the server reports exactly this angle byte (it rounds down). */
    public static float degrees(int angleByte) {
        return (angleByte + 0.5f) * 360f / 256f;
    }

    /**
     * Watches the angles of other players (by entity id) and finds the one doing the partner's code.
     * Remembers recent angles, so a code that arrives late still matches what was already seen.
     * Not thread-safe; use from one thread (or synchronize).
     */
    public static final class Watcher {
        private java.util.List<int[]> want; // the partner's current and next codes
        private java.util.List<String> wantText;
        /** The code (as sent) that matched last time a match was reported. */
        public String matchedCode;
        private boolean reported;
        private final Map<Integer, java.util.ArrayDeque<long[]>> history = new HashMap<>(); // {yaw, pitch, at}

        /** Set the code to look for. Returns the entity already showing it (from history), or -1. */
        public int setWanted(String codes, long now) {
            java.util.List<int[]> w = new java.util.ArrayList<>();
            java.util.List<String> wt = new java.util.ArrayList<>();
            if (codes != null) for (String c : codes.split(";")) if (parse(c) != null) { w.add(parse(c)); wt.add(c.trim()); }
            if (w.isEmpty()) w = null;
            if (sameCodes(w, want)) return -1;
            want = w;
            wantText = wt;
            reported = false;
            if (w == null) return -1;
            for (Map.Entry<Integer, java.util.ArrayDeque<long[]>> e : history.entrySet()) {
                if (check(e.getValue(), now)) {
                    reported = true;
                    return e.getKey();
                }
            }
            return -1;
        }

        /** This player left our world: forget what they showed. */
        public void forget(int entityId) {
            history.remove(entityId);
        }

        /** New world: entity ids mean other players now. */
        public void clear() {
            history.clear();
            reported = false;
        }

        /**
         * A player's angle as the server sent it (yaw 0-255, pitch as a signed byte).
         * Returns true the first time this player has shown both angles of the code within the window.
         */
        public boolean update(int entityId, int yaw, int pitch, long at) {
            java.util.ArrayDeque<long[]> h = history.get(entityId);
            if (h == null) {
                h = new java.util.ArrayDeque<>();
                history.put(entityId, h);
            }
            long[] last = h.peekLast();
            if (last == null || last[0] != (yaw & 255) || last[1] != pitch) h.addLast(new long[]{yaw & 255, pitch, at});
            while (!h.isEmpty() && (at - h.peekFirst()[2] > HISTORY_MS || h.size() > 64)) h.removeFirst();
            if (want == null || reported) return false;
            if (check(h, at)) {
                reported = true;
                return true;
            }
            return false;
        }

        /** Within one step (spawn packets round towards zero, movement packets round down). */
        private static boolean near(long got, int want, boolean wraps) {
            long d = Math.abs(got - want);
            if (wraps) d = Math.min(d, 256 - d);
            return d <= 1;
        }

        private static boolean sameCodes(java.util.List<int[]> a, java.util.List<int[]> b) {
            if (a == null || b == null) return a == b;
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) if (!java.util.Arrays.equals(a.get(i), b.get(i))) return false;
            return true;
        }

        private boolean check(java.util.ArrayDeque<long[]> h, long now) {
            for (int i = 0; i < want.size(); i++) {
                if (check(h, now, want.get(i))) {
                    matchedCode = wantText.get(i);
                    return true;
                }
            }
            return false;
        }

        private boolean check(java.util.ArrayDeque<long[]> h, long now, int[] w) {
            boolean gotA = false, gotB = false;
            long lastA = 0, lastB = 0;
            for (long[] sample : h) {
                if (now - sample[2] > HISTORY_MS) continue;
                if (near(sample[0], w[0], true) && near(sample[1], w[1], false)) {
                    gotA = true;
                    lastA = sample[2];
                } else if (near(sample[0], w[2], true) && near(sample[1], w[3], false)) {
                    gotB = true;
                    lastB = sample[2];
                } else {
                    continue;
                }
                if (gotA && gotB && Math.abs(lastA - lastB) <= WINDOW_MS) return true;
            }
            return false;
        }
    }
}
