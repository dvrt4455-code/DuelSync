package com.duelsync.core;

/** Timing for the sneak handshake: how to sneak a pattern, and how to read one from another player. */
public final class SneakPattern {
    // Server updates arrive every 50ms, so these leave plenty of margin.
    // The pattern repeats with no pause, so a watcher can recognise it starting from any point.
    public static final long SHORT = 150, LONG = 450, GAP = 150, PAUSE = 0;
    static final long SHORT_MAX = 300;     // seen pulse shorter than this = S, else L
    static final long PULSE_MAX = 1_000;   // longer = someone just holding shift, not a signal
    static final long SEQUENCE_GAP = 500;  // a longer gap starts a new sequence

    private SneakPattern() {}

    /** Should we be sneaking at this point of the (repeating) pattern? */
    public static boolean shouldSneak(String pat, long elapsed) {
        long cycle = PAUSE;
        for (int i = 0; i < pat.length(); i++) cycle += (pat.charAt(i) == 'L' ? LONG : SHORT) + GAP;
        long t = elapsed % cycle;
        for (int i = 0; i < pat.length(); i++) {
            long on = pat.charAt(i) == 'L' ? LONG : SHORT;
            if (t < on) return true;
            t -= on;
            if (t < GAP) return false;
            t -= GAP;
        }
        return false;
    }

    /** Watches one other player's sneak state and records the S/L pulses they make. */
    public static final class Decoder {
        private boolean sneaking;
        private boolean started;
        private long changedAt;
        private long lastPulseEnd;
        private final StringBuilder seen = new StringBuilder();

        public void update(boolean sneak, long now) {
            if (!started) {
                started = true;
                sneaking = sneak;
                changedAt = now;
                return;
            }
            if (sneak == sneaking) return;
            if (sneak) {
                if (now - lastPulseEnd > SEQUENCE_GAP) seen.setLength(0);
            } else {
                long dur = now - changedAt;
                if (dur > PULSE_MAX) {
                    seen.setLength(0);
                } else {
                    seen.append(dur < SHORT_MAX ? 'S' : 'L');
                    if (seen.length() > 24) seen.delete(0, seen.length() - 24);
                }
                lastPulseEnd = now;
            }
            sneaking = sneak;
            changedAt = now;
        }

        public boolean saw(String pattern) {
            return pattern != null && !pattern.isEmpty() && seen.indexOf(pattern) >= 0;
        }
    }
}
