package com.duelsync.core;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * All the duel logic, with no Minecraft code in it (so it can be tested on its own).
 *
 * Players talk through a public MQTT relay: each player listens on "<prefix>/<their name>".
 * The challenger's mod is the "host" for that duel: it compares the servers and the countdowns
 * and tells both players when to requeue. The other player's mod just reports what it sees.
 *
 * Everything runs on one thread: call {@link #tick()} every client tick. Network messages are
 * queued by {@link #receive(String)} (any thread) and handled inside tick().
 */
public final class DuelCore {

    /** What the core needs from the game. */
    public interface Platform {
        /** Run a queue command (e.g. /play duels_op_duel). Return false if not on a server. */
        boolean runQueueCommand(String command);
        /** Is this player in our current game (scoreboard team or loaded in the world)? */
        boolean opponentPresent(String name);
        /** Perform the handshake move with this code ("taps,swings"), repeating; null = stop. */
        void setSignal(String code);
        /** Has some other player in our world just done the handshake move with this code? */
        boolean sawSignal(String code);
        /** The map name shown in our game (scoreboard sidebar), or null if not known. */
        String currentMap();
        void info(String text);
        void note(String text);   // less important, shown gray
        void error(String text);
        void invite(String id, String from, String mode, boolean repeat);
        void matched(String opponent, String server);
        void log(String text);
        /** Leave the Minecraft server (remember which one). Return false if not on a server. */
        boolean disconnect();
        /** Connect again to the server we just left. */
        void reconnect();
    }

    /** How messages reach other players. */
    public interface Transport {
        boolean isConnected();
        void send(String toName, String payload);
    }

    public static final class Settings {
        /** mode name -> queue command, e.g. "op" -> "/play duels_op_duel" */
        public Map<String, String> modes = new LinkedHashMap<>();
        public String defaultMode = "op";
        /** Line that means the game is over (end-of-game stats or "won the duel!"). */
        public Pattern gameEndPattern;
        public long repeatDelayMs = 3_000;
        /** Wait this long after landing before trusting the scoreboard/world (old server's data is cleared). */
        public long presenceDelayMs = 1_500;
        /** Handshake move: works even when the server hides real names before the match. */
        public boolean sneakSignal = true;
        public long signalStartDelayMs = 0;
        /** Countdown started but the opponent hasn't landed anywhere within this long = not in our game. */
        public long landGraceMs = 1_200;
        /** Extra margin when scheduling both /play commands for the same moment. */
        public long syncLeadMs = 250;
        /** Compare map names: different maps = different matches. */
        public boolean mapCheck = true;
        public Pattern sendingPattern;
        public Pattern countdownPattern;
        public int leaveAtSeconds = 2;
        public long leaveFallbackMs = 10_000;
        public int maxAttempts = 15;
        public long requeueDelayMs = 2_500;
        public long reportWindowMs = 10_000;
        public long attemptTimeoutMs = 60_000;
        public long verifyTimeoutMs = 20_000;
        public long syncToleranceMs = 800;
        public long inviteTimeoutMs = 60_000;
        public long deliveryTimeoutMs = 8_000;
        public long peerTimeoutMs = 45_000;
        public long heartbeatMs = 15_000;
        /** "Slow down" style server message. Player chat lines are ignored. */
        public Pattern rateLimitPattern;
        public long reconnectDelayMs = 3_000;
        public long rejoinQueueDelayMs = 3_000;
        public long rejoinTimeoutMs = 30_000;
        public int maxReconnectTries = 3;
    }

    private enum State { IDLE, OUTGOING, QUEUEING, PLAYING }
    private enum Phase { QUEUE, VERIFY }
    private enum Reconnect { NONE, DISCONNECT_NEXT_TICK, WAITING, CONNECTING }

    private final Platform p;
    private final Transport net;
    private final Settings s;
    private String me;      // our name as shown
    private String meKey;   // lowercase
    private final ConcurrentLinkedQueue<String> inbox = new ConcurrentLinkedQueue<>();
    private final SecureRandom random = new SecureRandom();

    // ---- duel (both roles)
    private State state = State.IDLE;
    private boolean host;
    private String duelId;
    private String opponent;
    private long lastHeard;
    private long nextHeartbeat;
    private String mode;
    private boolean repeat;
    private int round;
    private String myPattern;
    private String opponentPattern;
    private boolean mapReported;
    private final Map<String, String> maps = new HashMap<>();

    // ---- outgoing challenge (host, before accept)
    private boolean delivered;
    private long deliveryDeadline;
    private long inviteDeadline;

    // ---- player side
    private int attempt;
    private boolean awaitingReport;
    private boolean inServer;
    private boolean pendingLeave;
    private int lastTickSent = -1;
    private int lastCountdownSec = -1;
    private long lastCountdownAt;
    private long landedAt;
    private String landedServer;
    private boolean seenReported;
    private final List<long[]> taskTimes = new ArrayList<>();
    private final List<Runnable> tasks = new ArrayList<>();

    // ---- referee (host only)
    private int refAttempt;
    private Phase phase;
    private String refServer;
    private final Map<String, String> reports = new HashMap<>();
    private final Map<String, Map<Integer, Long>> ticks = new HashMap<>();
    private long refDeadline;
    private Runnable refDeadlineAction;
    private long rttMs = -1;
    private int roundFirstAttempt = 1;
    private boolean startPending;
    /** The next "queue" should make an in-game player leave right away (partner already left). */
    private boolean leaveNowFlag;
    private long startPendingUntil;
    private boolean nextRoundScheduled;
    private int pingsLeft;
    private long nextPingAt;

    // ---- reconnect after "slow down"
    private Reconnect reconnect = Reconnect.NONE;
    private long reconnectAt;
    private int reconnectTries;
    private boolean queueAfterRejoin;
    /** The last queue command was us leaving (dodging) a wrong match. */
    private boolean dodging;

    // ---- /ds ping
    private String probeTarget;
    private long probeSentAt;

    /** Incoming invites: id -> challenger name. */
    private final Map<String, String> invites = new LinkedHashMap<>();
    private final Map<String, Long> inviteTimes = new HashMap<>();
    private final Map<String, String> inviteModes = new HashMap<>();
    private final Map<String, Boolean> inviteRepeat = new HashMap<>();

    public DuelCore(String myName, Platform platform, Transport transport, Settings settings) {
        this.me = myName;
        this.meKey = myName.toLowerCase();
        this.p = platform;
        this.net = transport;
        this.s = settings;
    }

    public String name() {
        return me;
    }

    /**
     * The player switched Minecraft accounts. Any duel or invite belongs to the old account,
     * so it's cancelled. (The caller moves the relay subscription to the new name.)
     */
    public void setName(String newName) {
        if (newName == null || newName.equals(me)) return;
        if (state != State.IDLE) endLocal("You switched accounts, so the duel was cancelled.", true);
        invites.clear();
        inviteTimes.clear();
        inviteModes.clear();
        inviteRepeat.clear();
        probeTarget = null;
        me = newName;
        meKey = newName.toLowerCase();
    }

    public static String topicFor(String prefix, String name) {
        return prefix + "/" + name.toLowerCase();
    }

    /** Message ids seen recently (the same message can arrive through more than one relay). */
    private final java.util.LinkedHashSet<String> seenIds = new java.util.LinkedHashSet<>();

    /** Called from the network thread. */
    public void receive(String payload) {
        if (payload != null && payload.length() < 4096) inbox.add(payload);
    }

    // =====================================================================================
    // main loop
    // =====================================================================================

    public void tick() {
        long now = now();

        String raw;
        while ((raw = inbox.poll()) != null) {
            try {
                Msg msg = Msg.decode(raw);
                String mid = msg.str("mid");
                if (!mid.isEmpty()) {
                    if (!seenIds.add(mid)) continue; // duplicate from another relay
                    if (seenIds.size() > 500) {
                        Iterator<String> it = seenIds.iterator();
                        it.next();
                        it.remove();
                    }
                }
                handle(msg, now);
            } catch (Exception e) {
                p.log("Bad message: " + raw + " (" + e + ")");
            }
        }

        // player-side scheduled actions
        if (!tasks.isEmpty()) {
            List<Runnable> due = new ArrayList<>();
            Iterator<long[]> ti = taskTimes.iterator();
            Iterator<Runnable> ri = tasks.iterator();
            while (ti.hasNext()) {
                long[] t = ti.next();
                Runnable r = ri.next();
                if (t[0] <= now) {
                    due.add(r);
                    ti.remove();
                    ri.remove();
                }
            }
            for (Runnable r : due) r.run();
        }

        tickReconnect(now);

        if (probeTarget != null && now - probeSentAt > 5_000) {
            p.error("No reply from " + probeTarget + ". They're offline, don't have DuelSync running, "
                    + "or are on a different DuelSync build/channel.");
            probeTarget = null;
        }

        if (state == State.OUTGOING) {
            if (!delivered && now >= deliveryDeadline) {
                endLocal(opponent + " didn't respond. They're offline, don't have DuelSync running, or are on a different build. "
                        + "Try /ds ping " + opponent + ".", true);
                return;
            }
            if (now >= inviteDeadline) {
                endLocal("Your challenge to " + opponent + " expired.", true);
                return;
            }
        }

        // Opponent visible in our game = definitely the right match.
        boolean signalWanted = s.sneakSignal && myPattern != null && state == State.QUEUEING && inServer
                && now - landedAt >= s.signalStartDelayMs;
        p.setSignal(signalWanted ? myPattern : null);

        if (s.mapCheck && state == State.QUEUEING && inServer && !mapReported && now - landedAt >= s.presenceDelayMs) {
            String map = p.currentMap();
            if (map != null && !map.isEmpty()) {
                mapReported = true;
                p.log("Map: " + map);
                if (host) refMap(meKey, attempt, map);
                else send(Msg.of("map").put("attempt", attempt).put("map", map));
                if (state == State.IDLE) return;
            }
        }

        if (state == State.QUEUEING && inServer && !seenReported && now - landedAt >= s.signalStartDelayMs
                && opponentConfirmed(now)) {
            reportSeen();
            if (state == State.IDLE) return;
        }

        if (state == State.QUEUEING || state == State.PLAYING) {
            if (now - lastHeard > s.peerTimeoutMs) {
                endLocal("Lost contact with " + opponent + ". Duel cancelled.", true);
                return;
            }
            if (now >= nextHeartbeat) {
                nextHeartbeat = now + s.heartbeatMs;
                send(Msg.of("hb"));
            }
            if (host) {
                if (pingsLeft > 0 && now >= nextPingAt) {
                    pingsLeft--;
                    nextPingAt = now + (pingsLeft > 0 ? 1_000 : 0);
                    send(Msg.of("ping").put("ts", now));
                } else if (now >= nextPingAt) {
                    nextPingAt = now + 10_000; // keep measuring: relay delay changes
                    send(Msg.of("ping").put("ts", now));
                }
                if (startPending && now >= startPendingUntil) {
                    startPending = false;
                    startAttempt(1, 0, "");
                }
                if (refDeadlineAction != null && now >= refDeadline && state != State.IDLE) {
                    Runnable r = refDeadlineAction;
                    refDeadlineAction = null;
                    r.run();
                }
            }
        }

        // forget stale invites
        for (Iterator<Map.Entry<String, Long>> it = inviteTimes.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() > s.inviteTimeoutMs) {
                invites.remove(e.getKey());
                it.remove();
            }
        }
    }

    // =====================================================================================
    // incoming messages
    // =====================================================================================

    private void handle(Msg m, long now) {
        String from = m.str("from");
        String fromKey = from.toLowerCase();
        String id = m.str("id");
        if (from.isEmpty() || fromKey.equals(meKey)) return;

        boolean fromOpponent = state != State.IDLE && id.equals(duelId) && fromKey.equalsIgnoreCase(opponent);
        if (fromOpponent) lastHeard = now;

        switch (m.type()) {
            case "probe":
                sendTo(from, Msg.of("probe_ack").put("ts", m.str("ts")));
                return;

            case "probe_ack":
                if (probeTarget != null && probeTarget.equalsIgnoreCase(from)) {
                    long rtt = now - m.lng("ts", now);
                    p.info(from + " is online with DuelSync (round trip " + rtt + "ms). Challenges will reach them.");
                    probeTarget = null;
                }
                return;

            case "challenge":
                if (state != State.IDLE) {
                    sendTo(from, Msg.of("busy").put("id", id));
                    return;
                }
                if (!invites.containsKey(id)) {
                    String md = m.str("mode").toLowerCase();
                    if (!s.modes.containsKey(md)) {
                        sendTo(from, Msg.of("ended").put("id", id).put("reason",
                                me + " doesn't have the '" + md + "' mode set up in their DuelSync config."));
                        return;
                    }
                    invites.put(id, from);
                    inviteTimes.put(id, now);
                    inviteModes.put(id, md);
                    inviteRepeat.put(id, "1".equals(m.str("repeat")));
                    p.invite(id, from, md, "1".equals(m.str("repeat")));
                }
                sendTo(from, Msg.of("delivered").put("id", id));
                return;

            case "delivered":
                if (fromOpponent && state == State.OUTGOING && !delivered) {
                    delivered = true;
                    p.info("Challenge sent to " + opponent + ". Waiting for them to accept...");
                }
                return;

            case "busy":
                if (fromOpponent && state == State.OUTGOING) endLocal(opponent + " is already in a duel.", false);
                return;

            case "accept":
                if (fromOpponent && state == State.OUTGOING) {
                    opponent = from; // use their exact capitalisation
                    state = State.QUEUEING;
                    lastHeard = now;
                    nextHeartbeat = now + s.heartbeatMs;
                    pingsLeft = 3;
                    nextPingAt = now;
                    rttMs = -1;
                    round = 1;
                    roundFirstAttempt = 1;
                    shareSignal();
                    // Measure the relay delay first so both /play commands can go out at the same moment.
                    startPending = true;
                    startPendingUntil = now + 1_500;
                } else if (!fromOpponent) {
                    // Accepted a challenge we no longer have.
                    sendTo(from, Msg.of("ended").put("id", id).put("reason", "That challenge is no longer valid."));
                }
                return;

            case "decline":
                if (fromOpponent && state == State.OUTGOING) endLocal(opponent + " declined your challenge.", false);
                return;

            case "cancel":
                invites.remove(id);
                inviteTimes.remove(id);
                if (fromOpponent) endLocal(opponent + " cancelled the duel.", false);
                return;

            case "ended":
                invites.remove(id);
                inviteTimes.remove(id);
                if (fromOpponent) endLocal(m.str("reason"), false);
                return;

            case "ping":
                if (fromOpponent) send(Msg.of("pong").put("ts", m.str("ts")));
                return;

            case "pong":
                if (fromOpponent && host) {
                    long rtt = now - m.lng("ts", now);
                    if (rtt >= 0 && (rttMs < 0 || rtt < rttMs)) rttMs = rtt;
                    if (startPending) {
                        startPending = false;
                        startAttempt(1, 0, "");
                    }
                }
                return;

            case "hb":
                return;

            // ---- host -> player
            case "queue":
                if (fromOpponent && !host) {
                    round = m.integer("round", round);
                    onQueue(m.integer("attempt", 1), m.integer("max", s.maxAttempts), m.lng("delay", 0), m.str("reason"),
                            "1".equals(m.str("now")));
                }
                return;
            case "same_server":
                if (fromOpponent && !host) p.note("Same server (" + m.str("server") + "). Checking the countdown...");
                return;
            case "matched":
                if (fromOpponent && !host) onMatched(m.str("server"));
                return;

            // ---- either -> host
            case "seen":
                if (fromOpponent && host) refSeen();
                return;
            case "leave_now":
                if (fromOpponent && pendingLeave && m.integer("attempt", -1) == attempt && state == State.QUEUEING) {
                    leaveNow();
                }
                return;
            case "map":
                if (fromOpponent && host) refMap(fromKey, m.integer("attempt", -1), m.str("map"));
                return;
            case "signal":
                if (fromOpponent) {
                    String pat = m.str("pattern");
                    if (Handshake.isValidCode(pat)) opponentPattern = pat;
                }
                return;
            case "game_over":
                if (fromOpponent && host) refGameOver();
                return;

            // ---- player -> host
            case "report":
                if (fromOpponent && host) refReport(fromKey, m.integer("attempt", -1), m.str("server"));
                return;
            case "tick":
                if (fromOpponent && host) {
                    long seen = now - (rttMs > 0 ? rttMs / 2 : 0); // remove the relay delay
                    refTick(fromKey, m.integer("attempt", -1), m.integer("sec", -1), seen);
                }
                return;
            case "left":
                if (fromOpponent && host) refLeft(m.integer("attempt", -1));
                return;

            default:
        }
    }

    // =====================================================================================
    // commands
    // =====================================================================================

    public void challenge(String target) {
        challenge(target, s.defaultMode, false);
    }

    public void challenge(String target, String duelMode, boolean repeatMode) {
        if (!checkConnected()) return;
        duelMode = duelMode == null ? s.defaultMode : duelMode.toLowerCase();
        if (!s.modes.containsKey(duelMode)) {
            p.error("Unknown mode '" + duelMode + "'. Modes: " + String.join(", ", s.modes.keySet()));
            return;
        }
        if (state != State.IDLE) {
            p.error("You already have a duel in progress. Use /ds cancel first.");
            return;
        }
        if (!target.matches("[A-Za-z0-9_]{1,16}")) {
            p.error("That isn't a valid player name.");
            return;
        }
        if (target.equalsIgnoreCase(me)) {
            p.error("You can't challenge yourself.");
            return;
        }
        long now = now();
        state = State.OUTGOING;
        host = true;
        duelId = newId();
        opponent = target;
        mode = duelMode;
        repeat = repeatMode;
        delivered = false;
        deliveryDeadline = now + s.deliveryTimeoutMs;
        inviteDeadline = now + s.inviteTimeoutMs;
        send(Msg.of("challenge").put("mode", duelMode).put("repeat", repeatMode ? "1" : "0"));
        p.note("Sending " + duelMode + (repeatMode ? " (repeat)" : "") + " challenge to " + target + "...");
    }

    public void accept(String idOrName) {
        if (!checkConnected()) return;
        String id = resolveInvite(idOrName);
        if (id == null) return;
        if (state != State.IDLE) {
            p.error("You already have a duel in progress. Use /ds cancel first.");
            return;
        }
        String from = invites.remove(id);
        inviteTimes.remove(id);
        String md = inviteModes.remove(id);
        Boolean rp = inviteRepeat.remove(id);
        long now = now();
        state = State.QUEUEING;
        host = false;
        mode = md == null ? s.defaultMode : md;
        repeat = rp != null && rp;
        round = 1;
        duelId = id;
        opponent = from;
        attempt = 0;
        lastHeard = now;
        nextHeartbeat = now + s.heartbeatMs;
        send(Msg.of("accept"));
        shareSignal();
        p.note("Accepted. Waiting for " + from + "...");
    }

    public void decline(String idOrName) {
        String id = resolveInvite(idOrName);
        if (id == null) return;
        String from = invites.remove(id);
        inviteTimes.remove(id);
        sendTo(from, Msg.of("decline").put("id", id));
        p.info("Declined " + from + "'s challenge.");
    }

    /** Check whether another player's mod can be reached. */
    public void ping(String target) {
        if (!checkConnected()) return;
        if (!target.matches("[A-Za-z0-9_]{1,16}")) {
            p.error("That isn't a valid player name.");
            return;
        }
        probeTarget = target;
        probeSentAt = now();
        sendTo(target, Msg.of("probe").put("ts", probeSentAt));
        p.note("Pinging " + target + "...");
    }

    public void cancel() {
        if (state == State.IDLE) {
            p.error("You don't have a duel in progress.");
            return;
        }
        send(Msg.of("cancel"));
        endLocal(repeat && round > 1 ? "Stopped after " + round + " rounds." : "Duel cancelled.", false);
    }

    public List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("Relay: " + (net.isConnected() ? "connected" : "NOT connected"));
        switch (state) {
            case IDLE: out.add("No duel in progress."); break;
            case OUTGOING: out.add("Waiting for " + opponent + " to accept."); break;
            case QUEUEING: out.add("Queueing " + mode + " with " + opponent + " (attempt " + attempt + ")"
                    + (host && rttMs >= 0 ? ", relay delay " + rttMs / 2 + "ms" : "") + "."); break;
            case PLAYING: out.add("Playing " + mode + " against " + opponent + " (round " + round + ")."); break;
        }
        if (repeat && state != State.IDLE) out.add("Repeat is on. /ds cancel to stop.");
        if (!invites.isEmpty()) out.add("Invites from: " + String.join(", ", invites.values()));
        return out;
    }

    public boolean isIdle() {
        return state == State.IDLE;
    }

    // =====================================================================================
    // game text
    // =====================================================================================

    /** Every chat / action bar / title line, with formatting codes already removed. */
    public void onGameText(String text) {
        if (text == null) return;
        text = text.trim();

        if (state == State.PLAYING) {
            if (inServer && s.gameEndPattern != null && !isPlayerChat(text) && s.gameEndPattern.matcher(text).find()) {
                inServer = false;
                p.note("Game over." + (repeat ? " Next round in a few seconds... (/ds cancel to stop)" : ""));
                if (host) refGameOver();
                else send(Msg.of("game_over"));
            }
            return;
        }
        if (state != State.QUEUEING) return;

        // Only while dodging a wrong match: the server refused to let us leave that fast.
        if (awaitingReport && dodging && reconnect == Reconnect.NONE && s.rateLimitPattern != null
                && !isPlayerChat(text) && s.rateLimitPattern.matcher(text).find()) {
            p.note("Server won't let us leave yet. Reconnecting to dodge, then continuing...");
            dodging = false;
            awaitingReport = false;
            queueAfterRejoin = true;
            reconnectTries = 0;
            reconnect = Reconnect.DISCONNECT_NEXT_TICK; // not inside the chat packet handler
            return;
        }

        if (awaitingReport) {
            Matcher m = s.sendingPattern.matcher(text);
            if (m.find()) {
                String server = m.group(1);
                awaitingReport = false;
                inServer = true;
                landedAt = now();
                landedServer = server;
                seenReported = false;
                mapReported = false;
                shareSignal(); // again, in case the first one got lost
                p.log("Landed on " + server + " (attempt " + attempt + ")");
                if (host) refReport(meKey, attempt, server);
                else send(Msg.of("report").put("attempt", attempt).put("server", server));
                return;
            }
        }

        if (!inServer) return;
        Matcher m = s.countdownPattern.matcher(text);
        if (!m.find()) return;
        int sec;
        try {
            sec = Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return;
        }
        long now = now();
        lastCountdownSec = sec;
        lastCountdownAt = now;

        if (sec != lastTickSent) {
            lastTickSent = sec;
            if (host) refTick(meKey, attempt, sec, now);
            else send(Msg.of("tick").put("attempt", attempt).put("sec", sec));
            if (state != State.QUEUEING) return; // that tick confirmed the match
        }

        int leaveAt = s.leaveAtSeconds;
        if (leaveAt >= 0 && sec <= leaveAt) {
            if (opponentConfirmed(now)) {
                // They're in this game with us: never dodge.
                pendingLeave = false;
                if (!seenReported) reportSeen();
                return;
            }
            if (pendingLeave) {
                leaveNow();
            } else {
                // Not confirmed by the 2s mark: assume it's the wrong match.
                int old = attempt;
                attempt++;
                p.note("Couldn't confirm " + opponent + " by the " + leaveAt + "s mark. Leaving and requeueing...");
                leaveNow();
                if (host) refLeft(old);
                else send(Msg.of("left").put("attempt", old));
            }
        }
    }

    // =====================================================================================
    // player side
    // =====================================================================================

    private void onQueue(int n, int max, long delay, String reason) {
        onQueue(n, max, delay, reason, false);
    }

    private void onQueue(int n, int max, long delay, String reason, boolean leaveImmediately) {
        if (n <= attempt) return; // we already left on our own and moved to this attempt
        boolean newRound = state == State.PLAYING;
        if (newRound) {
            state = State.QUEUEING;
            inServer = false; // the game is over; just queue
            p.info("Round " + round + " vs " + opponent + ": queueing together...");
        }
        attempt = n;
        awaitingReport = false;
        lastTickSent = -1;
        clearTasks();

        final int att = n;
        if (inServer && s.leaveAtSeconds >= 0) {
            pendingLeave = true;
            p.note(reason + " Leaving at the " + s.leaveAtSeconds + "s mark (attempt " + n + "/" + max + ")...");
            if (leaveImmediately
                    || (lastCountdownSec >= 0 && now() - lastCountdownAt < 1_500 && lastCountdownSec <= s.leaveAtSeconds)) {
                leaveNow();
            } else {
                schedule(s.leaveFallbackMs, () -> {
                    if (pendingLeave && att == attempt && state == State.QUEUEING) leaveNow();
                });
            }
        } else {
            if (n == 1) p.info("Duel with " + opponent + " (" + mode + (repeat ? ", repeat" : "") + ") started! Queueing together...");
            else if (!newRound) p.note(reason + " Requeueing...");
            schedule(delay, () -> {
                if (att == attempt && state == State.QUEUEING) queueNow();
            });
        }
    }

    private void leaveNow() {
        pendingLeave = false;
        if (inServer && opponentConfirmed(now())) {
            // Turns out they ARE in this game with us: stay.
            if (!seenReported) reportSeen();
            return;
        }
        queueNow(true);
        send(Msg.of("leave_now").put("attempt", attempt)); // so we both get back in the queue together
    }

    /** Is the opponent in our game? Their name is here, or someone here did their secret sneak pattern. */
    private boolean opponentConfirmed(long now) {
        if (p.opponentPresent(opponent)) return true;
        return s.sneakSignal && opponentPattern != null && p.sawSignal(opponentPattern);
    }

    private void shareSignal() {
        if (!s.sneakSignal) return;
        if (myPattern == null) {
            myPattern = Handshake.code(2 + random.nextInt(2), 1 + random.nextInt(2)); // 2-3 shift taps, 1-2 swings
        }
        send(Msg.of("signal").put("pattern", myPattern));
    }

    /** We can see the opponent in our game. */
    private void reportSeen() {
        seenReported = true;
        p.log("Opponent " + opponent + " found in our game");
        if (host) refSeen();
        else send(Msg.of("seen").put("attempt", attempt).put("server", landedServer == null ? "" : landedServer));
    }

    private void queueNow() {
        queueNow(false);
    }

    private void queueNow(boolean dodge) {
        inServer = false;
        lastTickSent = -1;
        lastCountdownSec = -1;
        if (reconnect != Reconnect.NONE) {
            queueAfterRejoin = true; // queue once we're back on the server
            return;
        }
        awaitingReport = true;
        dodging = dodge;
        if (!p.runQueueCommand(s.modes.getOrDefault(mode, s.modes.get(s.defaultMode)))) {
            p.error("You need to be on the server to queue.");
            cancel();
        }
    }

    private void onMatched(String server) {
        if (state != State.QUEUEING) return;
        String opp = opponent;
        if (repeat) {
            state = State.PLAYING;
            pendingLeave = false;
            awaitingReport = false;
            clearTasks();
            refDeadlineAction = null;
            nextRoundScheduled = false;
            inServer = true;
            p.matched(opp, server + " (round " + round + ")");
        } else {
            resetDuel();
            p.matched(opp, server);
        }
    }

    private void schedule(long delayMs, Runnable r) {
        taskTimes.add(new long[]{now() + Math.max(0, delayMs)});
        tasks.add(r);
    }

    private void clearTasks() {
        taskTimes.clear();
        tasks.clear();
    }

    // =====================================================================================
    // referee (host only)
    // =====================================================================================

    private void startAttempt(int n, long delay, String reason) {
        if (state == State.IDLE) return;
        refAttempt = n;
        phase = Phase.QUEUE;
        refServer = null;
        reports.clear();
        ticks.clear();
        maps.clear();
        startPending = false;
        setDeadline(s.attemptTimeoutMs + delay, () -> nextAttempt("Nobody got into a match."));
        // Fire both /play commands at the same moment: we wait a bit longer, by the relay delay.
        long oneWay = rttMs > 0 ? rttMs / 2 : 150;
        long hostDelay = delay + oneWay + s.syncLeadMs;
        long guestDelay = Math.max(0, hostDelay - oneWay);
        send(Msg.of("queue").put("attempt", n).put("max", s.maxAttempts).put("delay", guestDelay).put("reason", reason)
                .put("round", round).put("now", leaveNowFlag ? "1" : "0"));
        onQueue(n, s.maxAttempts, hostDelay, reason, leaveNowFlag);
        leaveNowFlag = false;
    }

    private void nextAttempt(String reason) {
        if (state != State.QUEUEING || !host) return;
        p.log("Attempt " + refAttempt + " failed: " + reason);
        if (refAttempt - roundFirstAttempt + 1 >= s.maxAttempts) {
            endLocal("Couldn't get into the same match after " + s.maxAttempts + " tries.", true);
            return;
        }
        startAttempt(refAttempt + 1, s.requeueDelayMs, reason);
    }

    private void refReport(String key, int att, String server) {
        if (att != refAttempt || phase != Phase.QUEUE) return;
        reports.put(key, server);
        String a = reports.get(meKey);
        String b = reports.get(opponent.toLowerCase());
        if (a != null && b != null) {
            if (a.equals(b)) startVerify(a);
            else nextAttempt("Different servers.");
        } else {
            setDeadline(s.reportWindowMs, () -> nextAttempt("Not on the same server."));
        }
    }

    private void startVerify(String server) {
        phase = Phase.VERIFY;
        refServer = server;
        send(Msg.of("same_server").put("server", server));
        p.note("Same server (" + server + "). Checking the countdown...");
        setDeadline(s.verifyTimeoutMs, () -> {
            boolean anyTicks = !ticks.isEmpty();
            if (!anyTicks) {
                p.log("No countdown seen by either player; accepting on server name only");
                refMatched();
            } else {
                nextAttempt("Only one player saw a countdown.");
            }
        });
    }

    private void refTick(String key, int att, int sec, long seenAt) {
        if (att != refAttempt || sec < 0) return;
        Map<Integer, Long> mine = ticks.computeIfAbsent(key, k -> new HashMap<>());
        if (mine.containsKey(sec)) return;
        mine.put(sec, seenAt);

        if (phase == Phase.QUEUE) {
            // The countdown only starts once both players of a match are in. If the opponent hasn't
            // even landed anywhere by now (plus a little relay delay), they're not in this game.
            String otherKey = key.equals(meKey) ? opponent.toLowerCase() : meKey;
            if (!reports.containsKey(otherKey) && mine.size() == 1) {
                setDeadline(s.landGraceMs, () -> nextAttempt("The countdown started without " +
                        (otherKey.equals(meKey) ? me : opponent) + ": wrong match."));
            }
            return;
        }
        if (phase != Phase.VERIFY) return;

        String otherKey = key.equals(meKey) ? opponent.toLowerCase() : meKey;
        Map<Integer, Long> other = ticks.get(otherKey);
        if (other != null && other.containsKey(sec)) {
            long gap = Math.abs(seenAt - other.get(sec));
            p.log("Countdown " + sec + ": gap " + gap + "ms (relay delay est. " + (rttMs >= 0 ? rttMs / 2 : -1) + "ms)");
            if (gap <= s.syncToleranceMs) refMatched();
            else nextAttempt("Same server but a different match (countdowns out of sync).");
        }
    }

    /** Different map names can't be the same match. */
    private void refMap(String key, int att, String map) {
        if (att != refAttempt || state != State.QUEUEING) return;
        maps.put(key, map);
        String a = maps.get(meKey), b = maps.get(opponent.toLowerCase());
        if (a != null && b != null && !a.equalsIgnoreCase(b)) {
            nextAttempt("Different maps (" + a + " / " + b + ").");
        }
    }

    /** Either player saw the other in their game: that's the match. Any attempt counts. */
    private void refSeen() {
        if (state != State.QUEUEING) return;
        if (refServer == null) {
            String r = reports.get(meKey);
            if (r == null) r = reports.get(opponent.toLowerCase());
            refServer = r != null ? r : (landedServer != null ? landedServer : "?");
        }
        p.log("Opponent seen in game -> matched");
        refMatched();
    }

    /** The game ended (either player noticed). In repeat mode, start the next round. */
    private void refGameOver() {
        if (state != State.PLAYING || !repeat || nextRoundScheduled) return;
        nextRoundScheduled = true;
        inServer = false;
        setDeadline(s.repeatDelayMs, () -> {
            if (state != State.PLAYING) return;
            round++;
            roundFirstAttempt = refAttempt + 1;
            startAttempt(refAttempt + 1, 0, "");
        });
    }

    private void refLeft(int att) {
        if (att != refAttempt) return;
        leaveNowFlag = true; // they already left: the other player should leave right away too
        nextAttempt(opponent + " couldn't confirm the match in time.");
    }

    private void refMatched() {
        String server = refServer;
        send(Msg.of("matched").put("server", server));
        onMatched(server);
    }

    private void setDeadline(long inMs, Runnable action) {
        refDeadline = now() + inMs;
        refDeadlineAction = action;
    }

    // =====================================================================================
    // reconnect after "slow down"
    // =====================================================================================

    private void tickReconnect(long now) {
        switch (reconnect) {
            case DISCONNECT_NEXT_TICK:
                if (p.disconnect()) {
                    reconnect = Reconnect.WAITING;
                    reconnectAt = now + s.reconnectDelayMs;
                } else {
                    reconnect = Reconnect.NONE; // wasn't on a server; nothing to do
                    if (queueAfterRejoin && state == State.QUEUEING) {
                        queueAfterRejoin = false;
                        schedule(s.rejoinQueueDelayMs, this::queueIfActive);
                    }
                }
                break;
            case WAITING:
                if (now >= reconnectAt) {
                    reconnectTries++;
                    reconnect = Reconnect.CONNECTING;
                    reconnectAt = now + s.rejoinTimeoutMs;
                    p.reconnect();
                }
                break;
            case CONNECTING:
                if (now >= reconnectAt) {
                    if (reconnectTries >= s.maxReconnectTries) {
                        reconnect = Reconnect.NONE;
                        queueAfterRejoin = false;
                        if (state != State.IDLE) endLocal("Couldn't reconnect to the server.", true);
                    } else {
                        reconnect = Reconnect.WAITING;
                        reconnectAt = now + s.reconnectDelayMs;
                    }
                }
                break;
            default:
        }
    }

    /** Call when the player has (re)joined a server and is in the world. */
    public void onJoinedServer() {
        if (reconnect != Reconnect.CONNECTING) return;
        reconnect = Reconnect.NONE;
        reconnectTries = 0;
        if (queueAfterRejoin && state == State.QUEUEING) {
            queueAfterRejoin = false;
            p.note("Back on the server. Queueing again...");
            schedule(s.rejoinQueueDelayMs, this::queueIfActive);
        }
        queueAfterRejoin = false;
    }

    private void queueIfActive() {
        if (state == State.QUEUEING) queueNow();
    }

    public boolean isReconnecting() {
        return reconnect != Reconnect.NONE;
    }

    // =====================================================================================
    // helpers
    // =====================================================================================

    private void endLocal(String reason, boolean tellOpponent) {
        if (state == State.IDLE) return;
        if (tellOpponent) send(Msg.of("ended").put("reason", reason));
        resetDuel();
        p.error(reason);
    }

    private void resetDuel() {
        state = State.IDLE;
        host = false;
        duelId = null;
        opponent = null;
        attempt = 0;
        awaitingReport = false;
        inServer = false;
        pendingLeave = false;
        lastTickSent = -1;
        lastCountdownSec = -1;
        refAttempt = 0;
        phase = null;
        refServer = null;
        reports.clear();
        ticks.clear();
        refDeadlineAction = null;
        pingsLeft = 0;
        queueAfterRejoin = false;
        dodging = false;
        mode = null;
        repeat = false;
        round = 0;
        seenReported = false;
        landedServer = null;
        nextRoundScheduled = false;
        myPattern = null;
        opponentPattern = null;
        startPending = false;
        leaveNowFlag = false;
        mapReported = false;
        maps.clear();
        roundFirstAttempt = 1;
        clearTasks();
    }

    /** Send to the current opponent, tagged with the current duel id. */
    private void send(Msg m) {
        if (opponent == null) return;
        sendTo(opponent, m.put("id", duelId));
    }

    private void sendTo(String name, Msg m) {
        m.put("from", me);
        m.put("mid", newId());
        net.send(name, m.encode());
    }

    private String resolveInvite(String idOrName) {
        if (idOrName != null && !idOrName.isEmpty()) {
            if (invites.containsKey(idOrName)) return idOrName;
            for (Map.Entry<String, String> e : invites.entrySet()) {
                if (e.getValue().equalsIgnoreCase(idOrName)) return e.getKey();
            }
            p.error("No invite found from '" + idOrName + "'.");
            return null;
        }
        if (invites.isEmpty()) {
            p.error("You have no pending invites.");
            return null;
        }
        String last = null;
        for (String k : invites.keySet()) last = k;
        return last;
    }

    private boolean checkConnected() {
        if (net.isConnected()) return true;
        p.error("Not connected to the DuelSync relay yet. Try again in a few seconds.");
        return false;
    }

    private String newId() {
        byte[] b = new byte[6];
        random.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static final Pattern PLAYER_CHAT = Pattern.compile("^(?:\\[[^\\]]{1,20}\\] ?){0,3}[A-Za-z0-9_]{1,16}: ");

    /** "[MVP+] Name: hello" style lines typed by players. */
    static boolean isPlayerChat(String text) {
        return PLAYER_CHAT.matcher(text).find();
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}
