package com.duelsync.core;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The handshake move: one quick burst of jump + 2-3 shift taps + 1-2 arm swings.
 * The code ("N,M") is random per duel and shared only with the opponent's mod,
 * so seeing a player do exactly that burst means it really is the opponent,
 * even when the server hides names before the match.
 */
public final class Handshake {
    // ---- performing (ms from the start of a burst)
    public static final long JUMP_HOLD = 100;
    public static final long TAP_START = 100, TAP_EVERY = 300, TAP_HOLD = 150;
    public static final long SWING_START = 150, SWING_EVERY = 350;
    public static final long CYCLE = 1_500;

    // ---- reading
    static final long BURST_END_QUIET = 400; // no events for this long = burst finished
    static final long MAX_TAP = 450;         // a longer sneak isn't a tap

    private Handshake() {}

    public static String code(int taps, int swings) {
        return taps + "," + swings;
    }

    public static boolean isValidCode(String c) {
        return c != null && c.matches("[2-3],[1-2]");
    }

    public static int taps(String code) {
        return code.charAt(0) - '0';
    }

    public static int swings(String code) {
        return code.charAt(2) - '0';
    }

    /** What to press at this moment of the (repeating) burst. */
    public static final class Action {
        public boolean jump, sneak, swingNow;
    }

    /**
     * @param elapsed  ms since we started signalling
     * @param lastElapsed elapsed at the previous call (to fire each swing exactly once)
     */
    public static Action at(String code, long elapsed, long lastElapsed) {
        Action a = new Action();
        long t = elapsed % CYCLE;
        a.jump = t < JUMP_HOLD;
        int taps = taps(code), swings = swings(code);
        for (int i = 0; i < taps; i++) {
            long on = TAP_START + i * TAP_EVERY;
            if (t >= on && t < on + TAP_HOLD) a.sneak = true;
        }
        for (int j = 0; j < swings; j++) {
            long at = SWING_START + j * SWING_EVERY;
            long cycleStart = elapsed - t;
            long abs = cycleStart + at;
            if (lastElapsed < abs && elapsed >= abs) a.swingNow = true;
        }
        return a;
    }

    /** How long a burst with this code lasts, from its first to its last visible event. */
    static long expectedSpan(int taps, int swings) {
        long first = Math.min(TAP_START, SWING_START);
        long lastTap = TAP_START + (taps - 1) * TAP_EVERY + TAP_HOLD;
        long lastSwing = SWING_START + (swings - 1) * SWING_EVERY;
        return Math.max(lastTap, lastSwing) - first;
    }

    static final long SPAN_SLACK = 250;

    /** Reads one other player's movements and recognises finished bursts. */
    public static final class Reader {
        private boolean started, sneaking, ruined, inBurst, cleanStart;
        private long sneakSince, lastActivity, burstStart, burstLast;
        private int taps, swings;
        private final Deque<long[]> recent = new ArrayDeque<>(); // {taps, swings, span, endedAt}
        /** When this player last did something move-like (a quick shift tap or an arm swing). */
        public long lastActivityAt = Long.MIN_VALUE;
        /** For the debug log. */
        public int bursts;
        public String lastBurst = "";

        /**
         * @param sneak    is the player sneaking now
         * @param swungNow did the player start an arm swing since the last update
         */
        public void update(boolean sneak, boolean swungNow, long now) {
            if (!started) {
                started = true;
                sneaking = sneak;
                sneakSince = now;
                lastActivity = now; // we haven't seen any quiet before this moment yet
                return;
            }
            boolean sneakChanged = sneak != sneaking;
            if (sneakChanged || swungNow) {
                if (!inBurst) {
                    inBurst = true;
                    // Only trust bursts we saw from the very start (quiet just before).
                    cleanStart = now - lastActivity > BURST_END_QUIET && !sneaking;
                    taps = 0;
                    swings = 0;
                    ruined = false;
                    burstStart = now;
                }
                if (swungNow) lastActivityAt = now;
                if (sneakChanged) {
                    if (!sneak) {
                        if (now - sneakSince <= MAX_TAP) {
                            taps++;
                            lastActivityAt = now;
                        }
                        else ruined = true; // held shift, not a tap
                    }
                    sneaking = sneak;
                    sneakSince = now;
                }
                if (swungNow) swings++;
                burstLast = now;
                lastActivity = now;
            }

            if (inBurst && !sneaking && now - burstLast > BURST_END_QUIET) {
                if (cleanStart && !ruined) {
                    recent.addLast(new long[]{taps, swings, burstLast - burstStart, burstLast});
                    while (recent.size() > 4) recent.removeFirst();
                }
                bursts++;
                lastBurst = taps + " taps, " + swings + " swings, " + (burstLast - burstStart) + "ms"
                        + (cleanStart ? "" : " (joined mid-burst)") + (ruined ? " (held shift)" : "");
                inBurst = false;
            }
            if (sneaking) lastActivity = now; // holding shift isn't quiet
        }

        /** Did this player do exactly this burst: right counts AND the right rhythm/length? */
        public boolean saw(String code) {
            return saw(code, Long.MIN_VALUE);
        }

        /** Same, but only bursts that started after {@code since} (not left over from a previous game). */
        public boolean saw(String code, long since) {
            if (!isValidCode(code)) return false;
            int t = taps(code), w = swings(code);
            long span = expectedSpan(t, w);
            for (long[] b : recent) {
                if (b[3] - b[2] < since) continue;
                if (b[0] == t && b[1] == w && Math.abs(b[2] - span) <= SPAN_SLACK) return true;
            }
            return false;
        }
    }
}
