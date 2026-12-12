package com.duelsync.core;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * All the duel logic, with no Minecraft code in it (so it can be tested on its own).
 *
 * Players talk through public MQTT relays: each player listens on "<channel>/<their name>".
 * The challenger's mod is the "host" (referee) of the duel. Both mods report what they see
 * (where they landed, the countdown, the handshake move, the map); the host decides who
 * should stay, who should dodge, and when it's a match.
 *
 * Strategy ("hybrid", the default):
 *   - The host queues first and tries to land alone in an empty game, then holds it open.
 *   - The other player queues once someone holds an open game, to join it.
 *   - Whoever is in a random player's game (countdown started without the partner) dodges.
 *   - Whoever is alone in an empty game stays; if both are alone in different empty games,
 *     the one who landed later leaves to look for the other.
 *   - With followerWait=hub/reconnect, the follower waits outside the queue after a dodge,
 *     so only one player is ever searching.
 *
 * Everything runs on one thread: call {@link #tick()} every client tick. Network messages are
 * queued by {@link #receive(String)} (any thread) and handled inside tick().
 */
public final class DuelCore {

    /** What the core needs from the game. */
    public interface Platform {
        /** Send a chat command (e.g. /play duels_op_duel or /hub). Return false if not on a server. */
        boolean runQueueCommand(String command);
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
        /** Is this player in our current game (scoreboard team or loaded in the world)? */
        boolean opponentPresent(String name);
        /** Perform the handshake move with this code ("taps,swings"), repeating; null = stop. */
        void setSignal(String code);
        /** Has some other player in our world done the handshake move with this code since this time? */
        boolean sawSignal(String code, long sinceMillis);
        /** Has any other player in our world done a quick shift tap or arm swing since this time? */
        boolean sawActivity(long sinceMillis);
        /** The map name shown in our game (scoreboard sidebar), or null if not known. */
        String currentMap();
        /**
         * Send this command at exactly this time (wall clock ms), from a timer that doesn't wait for the
         * game's main thread, then call {@link DuelCore#onLeaveFired}. Re-arming replaces the old timer.
         */
        void armLeave(int seq, long atMillis, String command, boolean toLobby);
        /** Cancel the leave timer (we're staying). */
        void disarmLeave();
        /** Show the head-angle signal with this code (see {@link LookCode}); null = stop. */
        default void setLook(String lookCode) {}
        /** The partner's head-angle code, to look for in other players' angles; null = stop. */
        default void setPartnerLook(String lookCode) {}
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
        /**
         * How a round starts: "hybrid" (both queue at the same moment, then whoever is alone in an empty
         * game holds it and the other comes to it) or "opener" (the host queues first and the other
         * player only queues once the host holds an open game).
         */
        public String strategy = "hybrid";
        /** Where the follower waits after a dodge: "none" (requeue right away), "hub", or "reconnect". */
        public String followerWait = "hub";
        public String hubCommand = "/hub";
        public Pattern hubConfirmPattern;
        /** Landed with no countdown for this long = alone in an empty game. */
        public long openCheckMs = 600;
        /** Countdown started but the opponent isn't with us within this long = wrong game. */
        public long landGraceMs = 2_200;
        public long syncLeadMs = 250;

        public Pattern gameEndPattern;
        public long repeatDelayMs = 3_000;
        public long presenceDelayMs = 1_500;
        public boolean sneakSignal = true;
        /** Head-angle signal (see LookCode): faster than the move, read from packets. */
        public boolean lookSignal = true;
        public boolean mapCheck = true;
        public Pattern sendingPattern;
        public Pattern countdownPattern;
        /** Dodge this many seconds before the game starts (precise timer). */
        public int leaveAtSeconds = 2;
        /** Send the leave a little earlier than that, for the trip to the server. */
        public long leaveSafetyMs = 250;
        /** Host says "probably the same game" but nothing seen yet (e.g. one side still loading): wait until this close to the start. */
        /** "Last chance" (host thinks it's our game, not seen yet) leaves this long before the start: same as a normal dodge. */
        public long lastChanceMs = 2250;
        /** The server refuses /play ("slow down") if the last one was this recent: leave via the hub instead. */
        public long playCooldownMs = 4_500;
        public long leaveFallbackMs = 10_000;
        /** Give up after this many dodges in one round (0 = never give up). */
        public int maxAttempts = 0;
        public long syncToleranceMs = 500;
        public long inviteTimeoutMs = 60_000;
        public long deliveryTimeoutMs = 8_000;
        public long peerTimeoutMs = 45_000;
        public long heartbeatMs = 15_000;
        /** "Slow down" style server message. Player chat lines are ignored. */
        public Pattern rateLimitPattern;
        /** The server couldn't send us where it wanted (e.g. back to our old game after a reconnect) and put us in a lobby. */
        public Pattern lobbyFallbackPattern = Pattern.compile("(?i)couldn'?t connect you to that server|put in the .*lobby");
        public long reconnectDelayMs = 5_000;
        /** What to do when the server says "slow down" while dodging: "hub" (leave via the hub) or "reconnect". */
        public String slowDownAction = "hub";
        /** After leaving via the hub, wait this long before queueing again. */
        public long hubRequeueDelayMs = 2_500;
        public long rejoinQueueDelayMs = 3_000;
        public long rejoinTimeoutMs = 30_000;
        /** Reconnects in a row before giving up; 0 = never give up (waits double each time, up to 60s). */
        public int maxReconnectTries = 0;
        /** Print every check in chat (/ds debug). */
        public boolean debug = false;
    }

    private enum State { IDLE, OUTGOING, ACTIVE, PLAYING }
    /** Where this player is in the matchmaking loop. */
    private enum Spot { STANDBY, QUEUED, IN_GAME }
    private enum Reconnect { NONE, DISCONNECT_NEXT_TICK, WAITING, CONNECTING }

    private final Platform p;
    private final Transport net;
    private final Settings s;
    private String me;
    private String meKey;
    private final ConcurrentLinkedQueue<String> inbox = new ConcurrentLinkedQueue<>();
    private final SecureRandom random = new SecureRandom();
    private final LinkedHashSet<String> seenIds = new LinkedHashSet<>();

    // ---- duel (both roles)
    private State state = State.IDLE;
    private boolean host;
    private String duelId;
    private String opponent;
    private String mode;
    private boolean repeat;
    private int round;
    private long lastHeard;
    private long nextHeartbeat;
    private String myCode;
    private String opponentCode;
    private String myLook, opponentLook;
    /** The head-angle code for our next game, sent ahead so the partner has it before we land. */
    private String nextLook;
    /** Saw the partner's head-angle signal in this game, for this try. */
    private int lookSeenSeq = -1;
    /** Which of the partner's codes we saw (sent with "seen", so the host knows which of its games it was). */
    private String lookSeenCode;
    /** The partner told us they left this game (this try): nothing seen of them here counts any more. */
    private int partnerLeftSeq = -1;
    /** The packet reader tells us when the server switches us to a new world; until then, lines are the old game's. */
    private boolean switchMarkers;
    private boolean awaitingSwitch;

    // ---- outgoing challenge (host, before accept)
    private boolean delivered;
    private long deliveryDeadline;
    private long inviteDeadline;

    // ---- this player
    private Spot spot = Spot.STANDBY;
    private int seq;                  // how many times we've queued/left this duel
    private long landedAt;
    private String landedServer;
    private boolean worldReady;
    private long worldReadyAt;
    /** When the game will start (wall clock), from the countdown; -1 = unknown. */
    private long countdownZeroAt = -1;
    /** When the previous countdown line arrived (to spot lines that were held back and arrive bunched). */
    private long prevTickArrival = -1;
    private boolean pendingLeave;
    private boolean pendingToLobby;
    private int lastTickSent = -1;
    private int lastCountdownSec = -1;
    private long lastCountdownAt;
    private boolean seenReported;
    private boolean mapReported;
    private boolean dodging;
    private boolean hubPending;
    /** We sent /hub because /play got "slow down"; if /hub gets it too, fall back to reconnecting. */
    private long hubDodgeAt = -1;
    /** We've left the game (the world changed to a hub/lobby) since we last landed: never disconnect then. */
    private boolean outOfGame;
    /** The host says this game is very likely right (same server, map and countdown): don't self-dodge. */
    private int holdSeq = -1;
    private final List<long[]> taskTimes = new ArrayList<>();
    private final List<Runnable> tasks = new ArrayList<>();

    // ---- reconnect after "slow down" (or followerWait=reconnect)
    private Reconnect reconnect = Reconnect.NONE;
    private long reconnectAt;
    private int reconnectTries;
    private boolean queueAfterRejoin;

    // ---- referee (host only)
    private static final class Rec {
        int seq;
        boolean standby = true;
        boolean landed;
        String server;
        long landedAt;
        long countdownAt = -1;
        final Map<Integer, Long> ticks = new HashMap<>();
        /** Only countdown lines that arrived at the normal pace (usable for timing comparisons). */
        final Map<Integer, Long> liveTicks = new HashMap<>();
        String map;
        boolean seen;
        int commandedSeq = -1;
        long commandedAt;
        boolean held;
        long readyAt = -1;

        void reset(int newSeq, boolean nowStandby) {
            seq = newSeq;
            standby = nowStandby;
            landed = false;
            server = null;
            countdownAt = -1;
            ticks.clear();
            liveTicks.clear();
            map = null;
            seen = false;
            commandedSeq = -1;
            held = false;
            readyAt = -1;
        }
    }
    private final Rec mine = new Rec();
    private final Rec theirs = new Rec();
    private int attempts;
    private boolean matchedThisRound;
    private boolean nextRoundScheduled;
    private long nextRoundAt;
    private long rttMs = -1;
    private int pingsLeft;
    private long nextPingAt;
    private boolean startPending;
    private long startPendingUntil;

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

    /** The player switched Minecraft accounts: any duel or invite belonged to the old account. */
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

    /** Called from the network thread. */
    public void receive(String payload) {
        if (payload != null && payload.length() < 4096) inbox.add(payload);
    }

    public void toggleDebug() {
        s.debug = !s.debug;
        p.info("Debug " + (s.debug ? "on: every check is printed in chat." : "off."));
    }

    public boolean isIdle() {
        return state == State.IDLE;
    }

    /**
     * Finding a match or playing one (not just an invite waiting). Stays true for a while after a
     * match is confirmed, until the game has started, so a duels bot doesn't dodge the real match.
     */
    public boolean isBusy() {
        return state == State.ACTIVE || state == State.PLAYING || now() < protectUntil;
    }

    /** After a match: keep "busy" through the countdown, and keep doing the move so the partner can confirm too. */
    private long protectUntil;
    private long lingerUntil;
    private String lingerCode;
    static final long PROTECT_MS = 12_000;
    static final long LINGER_MS = 4_000;

    public boolean isReconnecting() {
        return reconnect != Reconnect.NONE;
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
                    if (!seenIds.add(mid)) continue; // same message through another relay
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

        runDueTasks(now);
        tickReconnect(now);

        if (probeTarget != null && now - probeSentAt > 5_000) {
            p.error("No reply from " + probeTarget + ". They're offline, don't have DuelSync running, "
                    + "or are on a different DuelSync build/channel.");
            probeTarget = null;
        }

        if (state == State.OUTGOING) {
            if (!delivered && now >= deliveryDeadline) {
                endLocal(opponent + " didn't respond. They're offline, don't have DuelSync running, or are on a "
                        + "different build. Try /ds ping " + opponent + ".", true);
                return;
            }
            if (now >= inviteDeadline) {
                endLocal("Your challenge to " + opponent + " expired.", true);
                return;
            }
        }

        updateLeaveTimer(now);

        // handshake move while we're in a game during matchmaking
        boolean signalWanted = s.sneakSignal && myCode != null && state == State.ACTIVE && spot == Spot.IN_GAME;
        if (signalWanted) p.setSignal(myCode);
        else if (s.sneakSignal && lingerCode != null && now < lingerUntil) p.setSignal(lingerCode); // let the partner confirm too
        else p.setSignal(null);
        // Stop turning the head as soon as the match is confirmed (the partner learns it from the relay).
        boolean lookWanted = s.lookSignal && myLook != null && state == State.ACTIVE && spot == Spot.IN_GAME && !seenReported;
        p.setLook(lookWanted ? myLook : null);

        if (state == State.ACTIVE && spot == Spot.IN_GAME) {
            if (!seenReported && opponentConfirmed()) {
                reportSeen();
                if (state != State.ACTIVE) return;
            }
            if (s.mapCheck && !mapReported && now - landedAt >= s.presenceDelayMs) {
                String map = p.currentMap();
                if (map != null && !map.isEmpty()) {
                    mapReported = true;
                    p.log("Map: " + map);
                    if (host) refMap(meKey, seq, map);
                    else send(Msg.of("map").put("seq", seq).put("map", map));
                }
            }
        }

        if (state == State.PLAYING && !repeat && now > protectUntil) {
            resetDuel(); // single duel: matched and the safety window is over
            return;
        }
        if (state == State.ACTIVE || state == State.PLAYING) {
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
                    nextPingAt = now + (pingsLeft > 0 ? 1_000 : 10_000);
                    send(Msg.of("ping").put("ts", now));
                } else if (now >= nextPingAt) {
                    nextPingAt = now + 10_000;
                    send(Msg.of("ping").put("ts", now));
                }
                if (startPending && now >= startPendingUntil) {
                    startPending = false;
                    startRound();
                }
                if (nextRoundScheduled && now >= nextRoundAt && state == State.PLAYING) {
                    nextRoundScheduled = false;
                    round++;
                    startRound();
                }
                if (state == State.ACTIVE && !startPending) evaluate(now);
            }
        }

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
        String t0 = m.type();
        if (!t0.equals("hb") && !t0.equals("ping") && !t0.equals("pong")) dbg("<- " + m.str("from") + " " + summary(m));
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
                    p.info(from + " is online with DuelSync (round trip " + (now - m.lng("ts", now))
                            + "ms). Challenges will reach them.");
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
                    boolean rp = "1".equals(m.str("repeat"));
                    invites.put(id, from);
                    inviteTimes.put(id, now);
                    inviteModes.put(id, md);
                    inviteRepeat.put(id, rp);
                    p.invite(id, from, md, rp);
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
                    opponent = from;
                    beginActive(now);
                    shareCode();
                    // measure the relay delay first (used to time commands)
                    pingsLeft = 3;
                    nextPingAt = now;
                    rttMs = -1;
                    startPending = true;
                    startPendingUntil = now + 1_500;
                } else if (!fromOpponent) {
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
                    if (rtt > 1_500 && now - lastSlowWarning > 60_000) {
                        lastSlowWarning = now;
                        p.note("The relay is slow right now (" + rtt / 2 + "ms each way), so checks may come late.");
                        tellGuest("The relay is slow right now (" + rtt / 2 + "ms each way), so checks may come late.");
                    }
                    if (s.debug) dbg("Relay round trip " + rtt + "ms");
                    if (startPending) {
                        startPending = false;
                        startRound();
                    }
                }
                return;

            case "hb":
                return;

            case "code":
                if (fromOpponent && Handshake.isValidCode(m.str("code"))) opponentCode = m.str("code");
                if (fromOpponent && LookCode.parse(m.str("look")) != null) {
                    // watch for both their current code and the one they'll use in their next game
                    String want = m.str("look") + (LookCode.parse(m.str("next")) != null ? ";" + m.str("next") : "");
                    if (!want.equals(opponentLook)) {
                        opponentLook = want;
                        p.setPartnerLook(opponentLook);
                    }
                }
                return;

            // ---- host -> player
            case "go":
                if (fromOpponent && !host) {
                    int r = m.integer("round", round);
                    if (r == round && state == State.PLAYING && spot == Spot.IN_GAME) {
                        // Same round, yet the host is still matchmaking: it doesn't see this as our match
                        // (e.g. we confirmed a sighting from before it left). Not matched; follow its order.
                        dbg("Host is still matchmaking this round: our match didn't count");
                        state = State.ACTIVE;
                        seenReported = false;
                        lookSeenSeq = -1;
                        protectUntil = 0;
                        lingerUntil = 0;
                    } else if (r > round || state == State.PLAYING) {
                        newRoundLocal(r);
                    }
                    onGo(m.integer("based", -1), m.str("when"), m.str("then"), m.lng("delay", 0), m.str("reason"));
                }
                return;
            case "matched":
                if (fromOpponent && !host) {
                    if (spot == Spot.IN_GAME && m.str("server").equals(landedServer)) onMatched(m.str("server"));
                    else dbg("Ignored 'matched' for " + m.str("server") + ": we're not in that game");
                }
                return;
            case "note":
                if (fromOpponent && !host) p.note(m.str("text"));
                return;
            case "hold":
                if (fromOpponent && !host && m.integer("seq", -1) == seq) {
                    holdSeq = seq;
                    if (pendingLeave) dbg("Hold: cancelling the earlier dodge order");
                    pendingLeave = false;
                }
                return;
            case "partner_left": {
                // "server" = the game they left (empty: the one we're in). With a slow relay this can be about
                // an older game, so only act on it if it's about the server we're on now.
                String left = m.str("server");
                boolean aboutOurs = spot == Spot.IN_GAME && (left.isEmpty() || left.equals(landedServer));
                if (!fromOpponent || host || !aboutOurs) return;
                if (state == State.PLAYING && now <= protectUntil) {
                    partnerGoneAfterMatch();
                    return;
                }
                if (state == State.ACTIVE) partnerLeftThisGame();
                return;
            }

            // ---- player -> host
            case "queued":
                if (fromOpponent && host) {
                    unmatchIfPartnerLeft(m.integer("seq", -1));
                    refQueued(fromKey, m.integer("seq", -1), false);
                }
                return;
            case "standby":
                if (fromOpponent && host) {
                    unmatchIfPartnerLeft(m.integer("seq", -1));
                    refQueued(fromKey, m.integer("seq", -1), true);
                }
                return;
            case "report":
                if (fromOpponent && host) refReport(fromKey, m.integer("seq", -1), m.str("server"));
                return;
            case "tick":
                if (fromOpponent && host) {
                    // remove the relay delay, and how long their game sat on the line before reading it
                    long seenAt = now - (rttMs > 0 ? rttMs / 2 : 0) - Math.max(0, m.lng("late", 0));
                    refTick(fromKey, m.integer("seq", -1), m.integer("sec", -1), seenAt, m.integer("live", 0) == 1);
                }
                return;
            case "map":
                if (fromOpponent && host) refMap(fromKey, m.integer("seq", -1), m.str("map"));
                return;
            case "seen":
                if (fromOpponent && host && seenIsForThisGame(m.str("look"))) refSeen(fromKey, m.integer("seq", -1));
                return;
            case "ready":
                if (fromOpponent && host) refReady(fromKey, m.integer("seq", -1));
                return;
            case "game_over":
                if (fromOpponent && host) refGameOver();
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
        host = false;
        duelId = id;
        opponent = from;
        mode = md == null ? s.defaultMode : md;
        repeat = rp != null && rp;
        beginActive(now());
        send(Msg.of("accept"));
        shareCode();
        p.info("Duel with " + from + " (" + mode + (repeat ? ", repeat" : "") + ") accepted! "
                + "Waiting for the queue to start...");
    }

    public void decline(String idOrName) {
        String id = resolveInvite(idOrName);
        if (id == null) return;
        String from = invites.remove(id);
        inviteTimes.remove(id);
        sendTo(from, Msg.of("decline").put("id", id));
        p.info("Declined " + from + "'s challenge.");
    }

    public void cancel() {
        if (state == State.IDLE) {
            p.error("You don't have a duel in progress.");
            return;
        }
        send(Msg.of("cancel"));
        protectUntil = 0;
        lingerUntil = 0;
        endLocal(repeat && round > 1 ? "Stopped after " + round + " rounds." : "Duel cancelled.", false);
    }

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

    public List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("Relay: " + (net.isConnected() ? "connected" : "NOT connected"));
        switch (state) {
            case IDLE: out.add("No duel in progress."); break;
            case OUTGOING: out.add("Waiting for " + opponent + " to accept."); break;
            case ACTIVE: out.add("Finding a " + mode + " match with " + opponent + " (" + spotText() + ")"
                    + (host && rttMs >= 0 ? ", relay delay " + rttMs / 2 + "ms" : "") + "."); break;
            case PLAYING: out.add("Playing " + mode + " against " + opponent + " (round " + round + ")."); break;
        }
        if (repeat && state != State.IDLE) out.add("Repeat is on. /ds stop to end.");
        if (!invites.isEmpty()) out.add("Invites from: " + String.join(", ", invites.values()));
        return out;
    }

    private String spotText() {
        switch (spot) {
            case STANDBY: return "waiting";
            case QUEUED: return "in queue";
            default: return "in game " + (landedServer == null ? "" : landedServer);
        }
    }

    // =====================================================================================
    // game text
    // =====================================================================================

    /** Every chat / action bar / title line, with formatting codes already removed. */
    public void onGameText(String text) {
        onGameText(text, now());
    }

    /**
     * @param arrivedAt when the line came off the network (before the game got to it: a game that's
     *                  busy loading a world can process lines late, which would skew countdown timing)
     */
    public void onGameText(String text, long arrivedAt) {
        if (text == null) return;
        text = text.trim();
        if (text.isEmpty()) return;

        if (hubPending && s.hubConfirmPattern != null && !isPlayerChat(text) && s.hubConfirmPattern.matcher(text).find()) {
            hubPending = false;
            if (state == State.ACTIVE) {
                dbg("Hub confirm asked; sending " + s.hubCommand + " again");
                p.runQueueCommand(s.hubCommand); // "Are you sure? Type /hub again"
            }
            return;
        }

        if (state == State.PLAYING && spot == Spot.IN_GAME && !awaitingSwitch) {
            // Keep the countdown timing up to date after a match too: if the match gets undone (the partner
            // had left), the dodge must use the real start time, not the first line we saw.
            Matcher cd = s.countdownPattern.matcher(text);
            if (cd.find() && !isPlayerChat(text)) {
                try {
                    long zero = Math.min(arrivedAt, now()) + Integer.parseInt(cd.group(1)) * 1000L;
                    if (countdownZeroAt < 0 || zero < countdownZeroAt) countdownZeroAt = zero;
                } catch (NumberFormatException ignored) {
                }
            }
        }

        if (state == State.PLAYING) {
            if (spot == Spot.IN_GAME && s.gameEndPattern != null && !isPlayerChat(text)
                    && s.gameEndPattern.matcher(text).find()) {
                spot = Spot.STANDBY;
                p.note("Game over." + (repeat ? " Next round in a few seconds... (/ds stop to end)" : ""));
                if (host) refGameOver();
                else send(Msg.of("game_over"));
            }
            return;
        }
        if (state != State.ACTIVE) return;

        // "Couldn't connect you to that server, so you were put in the Duels lobby!": we're in a lobby, not
        // disconnected and not in a game. Queue again in a moment (a reconnect here would only repeat it).
        if (s.lobbyFallbackPattern != null && !isPlayerChat(text) && s.lobbyFallbackPattern.matcher(text).find()) {
            outOfGame = true;
            hubDodgeAt = -1;
            dodging = false;
            if (spot == Spot.STANDBY) {
                dbg("Put in a lobby by the server; we're waiting there anyway");
                return;
            }
            dbg("Put in a lobby by the server (couldn't connect us): queueing again in 3s");
            p.note("The server put us in the lobby. Queueing again in a few seconds...");
            if (spot == Spot.IN_GAME) queueNow(true, false); // we're not in that game any more
            clearTasks();
            final int at = seq;
            schedule(3_000, () -> {
                if (seq == at && spot == Spot.QUEUED) queueIfActive();
            });
            return;
        }

        // We tried leaving through the hub and the server said "slow down" to that too: disconnect instead.
        // Already out of the game (in the hub/lobby) and told to slow down: just wait and queue again.
        if (outOfGame && state == State.ACTIVE && spot == Spot.QUEUED && reconnect == Reconnect.NONE
                && s.rateLimitPattern != null && !isPlayerChat(text) && s.rateLimitPattern.matcher(text).find()) {
            hubDodgeAt = -1;
            dodging = false;
            dbg("Slow down while already in the hub/lobby: queueing again in 3s (no disconnect)");
            p.note("Server says slow down. Queueing again in a few seconds...");
            clearTasks();
            final int at = seq;
            schedule(3_000, () -> {
                if (seq == at && spot == Spot.QUEUED) queueIfActive();
            });
            return;
        }

        if (hubDodgeAt >= 0 && now() - hubDodgeAt < 4_000 && !outOfGame && state == State.ACTIVE && reconnect == Reconnect.NONE
                && s.rateLimitPattern != null && !isPlayerChat(text) && s.rateLimitPattern.matcher(text).find()) {
            hubDodgeAt = -1;
            hubPending = false;
            clearTasks(); // drop the scheduled requeue; we'll queue after reconnecting
            p.note("The hub was refused too. Disconnecting and reconnecting instead...");
            dbg("Slow down on " + s.hubCommand + " as well: falling back to reconnect");
            queueAfterRejoin = true;
            reconnectTries = 0;
            reconnect = Reconnect.DISCONNECT_NEXT_TICK;
            return;
        }

        if (spot == Spot.QUEUED) {
            // The server refused to let us leave the wrong match that fast.
            if (dodging && reconnect == Reconnect.NONE && s.rateLimitPattern != null
                    && !isPlayerChat(text) && s.rateLimitPattern.matcher(text).find()) {
                dodging = false;
                if ("reconnect".equals(s.slowDownAction)) {
                    p.note("Server won't let us leave yet. Reconnecting to dodge, then continuing...");
                    queueAfterRejoin = true;
                    reconnectTries = 0;
                    reconnect = Reconnect.DISCONNECT_NEXT_TICK; // not inside the chat packet handler
                } else {
                    p.note("Server won't let us leave yet. Leaving through the hub, then queueing again...");
                    dbg("Slow down: sending " + s.hubCommand + ", queueing again in " + s.hubRequeueDelayMs + "ms");
                    hubPending = true;
                    hubDodgeAt = now();
                    p.runQueueCommand(s.hubCommand);
                    final int at = seq;
                    schedule(s.hubRequeueDelayMs, () -> {
                        if (seq == at && spot == Spot.QUEUED) queueIfActive();
                    });
                }
                return;
            }
            Matcher m = s.sendingPattern.matcher(text);
            if (m.find()) landed(m.group(1));
            return;
        }

        if (spot != Spot.IN_GAME) return;
        Matcher sent = s.sendingPattern.matcher(text);
        if (sent.find() && !isPlayerChat(text)) {
            dbg("Sent to a new game (" + sent.group(1) + ") without queueing; tracking it as a new try");
            seq++;
            if (host) refQueued(meKey, seq, false);
            else send(Msg.of("queued").put("seq", seq));
            landed(sent.group(1));
            return;
        }
        Matcher m = s.countdownPattern.matcher(text);
        if (!m.find()) return;
        if (awaitingSwitch) {
            // "Sending you to" comes from the old server, which keeps sending its countdown until we move.
            if (now() - landedAt < 5000) {
                dbg("Ignored countdown line from the game we just left: " + text);
                return;
            }
            awaitingSwitch = false; // never got the world switch; don't ignore forever
        }
        int sec;
        try {
            sec = Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return;
        }
        long now = now();
        long seenAt = Math.min(arrivedAt, now);
        lastCountdownSec = sec;
        lastCountdownAt = seenAt;
        long zero = seenAt + sec * 1000L;
        if (countdownZeroAt < 0 || zero < countdownZeroAt) countdownZeroAt = zero;

        if (sec != lastTickSent) {
            // A line that arrives right after the previous one was held back by the server (e.g. while
            // our world loaded): its timing says nothing about when the countdown really started.
            boolean live = prevTickArrival >= 0 && seenAt - prevTickArrival >= 400;
            prevTickArrival = seenAt;
            if (lastTickSent < 0) dbg("Countdown seen: " + sec + (now - seenAt > 200 ? " (game was busy for " + (now - seenAt) + "ms)" : ""));
            else if (!live) dbg("Countdown " + sec + " arrived bunched with the previous one (held back while loading?) - not used for timing");
            lastTickSent = sec;
            if (host) refTick(meKey, seq, sec, seenAt, live);
            else send(Msg.of("tick").put("seq", seq).put("sec", sec).put("late", now - seenAt).put("live", live ? 1 : 0));
            if (state != State.ACTIVE || spot != Spot.IN_GAME) return; // decided by that tick
        }

        // Leaving is done by the precise timer (see updateLeaveTimer); here we only confirm.
        if (opponentConfirmed() && !seenReported) reportSeen();
    }

    // =====================================================================================
    // player side
    // =====================================================================================

    private int armedSeq = -1;
    private long armedAt;
    private boolean armedToLobby;
    /** Leaving with /hub only because /play would still be on cooldown (we queue again afterwards). */
    private boolean armedViaHub;
    /** When we last sent /play (the server refuses another one too soon). */
    private long lastPlayAt = Long.MIN_VALUE / 2;
    private boolean noteShownForSeq;

    /**
     * Keep a precise leave timer armed while we're in a game whose countdown is running and we haven't
     * confirmed our partner (and the host hasn't said "hold"), or the host told us to dodge.
     * It fires leaveAtSeconds before the game starts, independent of how busy the game is.
     */
    private void updateLeaveTimer(long now) {
        boolean inPlay = state == State.ACTIVE && spot == Spot.IN_GAME;
        boolean confirmed = inPlay && opponentConfirmed();
        // A "hold" (same server + map, countdowns together) only keeps us here if we can also SEE someone in our
        // game doing part of the move: two different games can match on server, map and timing, and if nobody
        // is visible we can't tell, so we dodge rather than risk getting stuck with a random player.
        boolean held = holdSeq == seq && worldReady && p.sawActivity(Math.max(landedAt, worldReadyAt));
        boolean want = inPlay && countdownZeroAt > 0 && !confirmed && (pendingLeave || !held);
        if (!want) {
            if (armedSeq >= 0) {
                if (confirmed) dbg("Leave timer cancelled: " + opponent + " confirmed in this game");
                else if (held) dbg("Leave timer cancelled: host says hold and someone here is doing the move");
                p.disarmLeave();
                armedSeq = -1;
            }
            return;
        }
        boolean toLobby = pendingLeave ? pendingToLobby : (followerWaits() && !host);
        // Same time for /hub and /play: an "Are you sure?" from /hub is answered at once (hubConfirmPattern).
        long at = countdownZeroAt - s.leaveAtSeconds * 1000L - s.leaveSafetyMs;
        boolean lastChance = !pendingLeave && holdSeq == seq;
        if (lastChance) {
            // Host thinks it's probably our game, but we haven't seen the move yet (the partner may still be
            // loading in). Wait until the last moment; any sign of the move cancels the dodge.
            toLobby = false; // /play leaves at once; /hub might need a second try
            at = countdownZeroAt - s.lastChanceMs;
        }
        // /play would be refused ("slow down") if our last one is too recent at that moment: leave via the hub
        // straight away (a second earlier, in case it asks "Are you sure?") and queue again after the cooldown.
        boolean viaHub = !toLobby && at - lastPlayAt < s.playCooldownMs;

        if (armedSeq != seq || armedAt != at || armedToLobby != toLobby || armedViaHub != viaHub) {
            armedSeq = seq;
            armedAt = at;
            armedToLobby = toLobby;
            armedViaHub = viaHub;
            String cmd = toLobby || viaHub ? s.hubCommand : s.modes.getOrDefault(mode, s.modes.get(s.defaultMode));
            if (viaHub) dbg("Last /play was " + (now - lastPlayAt) + "ms ago: leaving via " + s.hubCommand + " to avoid 'slow down'");
            dbg("Leave timer armed: " + cmd + " in " + (at - now) + "ms (game starts in " + (countdownZeroAt - now) + "ms)"
                    + (pendingLeave ? " [told to dodge]" : lastChance ? " [last chance: host says probably our game]" : " [not confirmed yet]"));
            if (toLobby || viaHub) hubPending = true;
            p.armLeave(seq, at, cmd, toLobby || viaHub);
        }
    }

    /** The leave timer fired and already sent the command. Update our state (main thread). */
    public void onLeaveFired(int firedSeq, boolean toLobby, long firedAt) {
        dbg("Leave timer fired (" + (toLobby ? "hub" : "queue") + ", #" + firedSeq + ", game started in "
                + (countdownZeroAt > 0 ? (countdownZeroAt - firedAt) + "ms" : "?") + ")");
        armedSeq = -1;
        if (firedSeq != seq || spot != Spot.IN_GAME || state != State.ACTIVE) return;
        if (!pendingLeave) p.note("Couldn't confirm " + opponent + " before the countdown ended. Dodged.");
        boolean viaHub = armedViaHub;
        armedViaHub = false;
        if (viaHub && !pendingToLobby) {
            // left through the hub only to dodge the /play cooldown: queue again once it's over
            queueNow(true, false);
            hubPending = true;
            final int at = seq;
            long wait = Math.max(500, lastPlayAt + s.playCooldownMs - now());
            dbg("Left via the hub; queueing again in " + wait + "ms (after the /play cooldown)");
            schedule(wait, () -> {
                if (seq == at && spot == Spot.QUEUED) queueIfActive();
            });
        } else if (toLobby) {
            goStandby(false);
        } else {
            lastPlayAt = firedAt;
            queueNow(true, false);
        }
    }

    private void landed(String server) {
        spot = Spot.IN_GAME;
        landedAt = now();
        landedServer = server;
        worldReady = false;
        outOfGame = false;
        worldReadyAt = landedAt;
        countdownZeroAt = -1;
        prevTickArrival = -1;
        hubPending = false;
        seenReported = false;
        mapReported = false;
        lastTickSent = -1;
        lastCountdownSec = -1;
        pendingLeave = false;
        awaitingSwitch = switchMarkers;
        reconnectTries = 0; // we're properly back in the game system
        if (s.lookSignal) {
            // a new head-angle code for every game: the one we already sent as "next", so the partner has it now
            myLook = nextLook != null ? nextLook : LookCode.random(random);
            nextLook = LookCode.random(random);
        }
        dbg("Landed on " + server + " (#" + seq + ")");
        if (host) refReport(meKey, seq, server);
        else send(Msg.of("report").put("seq", seq).put("server", server));
        shareCode(); // again, in case it got lost
    }

    /** A command from the host: leave/queue now or at the 2s mark. */
    private void onGo(int based, String when, String then, long delay, String reason) {
        if (based != seq || state != State.ACTIVE) {
            dbg("Ignored old command (" + when + "/" + then + " for #" + based + ", now #" + seq + ")");
            return; // we already moved on
        }
        dbg("Command: " + then + " " + when + (delay > 0 ? " in " + delay + "ms" : ""));
        boolean toLobby = "lobby".equals(then);
        if (reason != null && !reason.isEmpty()) p.note(reason);
        if (spot == Spot.IN_GAME) {
            pendingToLobby = toLobby;
            if ("at2".equals(when) && s.leaveAtSeconds >= 0) {
                pendingLeave = true; // the leave timer goes off just before the game starts
                final int at = seq;
                schedule(s.leaveFallbackMs, () -> {
                    // no countdown ever showed up (e.g. still waiting for an opponent): leave anyway
                    if (pendingLeave && seq == at && state == State.ACTIVE && countdownZeroAt < 0) doLeave();
                });
            } else {
                doLeave();
            }
        } else if (!toLobby) {
            final int at = seq;
            schedule(delay, () -> {
                if (seq == at && state == State.ACTIVE && spot != Spot.IN_GAME) queueNow(false);
            });
        }
    }

    private void doLeave() {
        pendingLeave = false;
        if (spot == Spot.IN_GAME && opponentConfirmed()) {
            if (!seenReported) reportSeen(); // turns out they ARE here: stay
            return;
        }
        if (pendingToLobby) goStandby();
        else queueNow(true);
    }

    private void queueNow(boolean dodge) {
        queueNow(dodge, true);
    }

    private void queueNow(boolean dodge, boolean sendCommand) {
        seq++;
        spot = Spot.QUEUED;
        landedServer = null;
        lastTickSent = -1;
        lastCountdownSec = -1;
        pendingLeave = false;
        pendingToLobby = false;
        dodging = dodge;
        clearTasks();
        if (host) refQueued(meKey, seq, false);
        else send(Msg.of("queued").put("seq", seq));
        if (!sendCommand) return; // the leave timer already sent it
        if (reconnect != Reconnect.NONE) {
            queueAfterRejoin = true; // queue once we're back on the server
            return;
        }
        dbg("Queue: " + s.modes.getOrDefault(mode, s.modes.get(s.defaultMode)) + " (#" + seq + ")");
        lastPlayAt = now();
        if (!p.runQueueCommand(s.modes.getOrDefault(mode, s.modes.get(s.defaultMode)))) notConnected();
    }

    /** Leave the game without queueing, and wait for an open game to join. */
    private void goStandby() {
        goStandby(true);
    }

    private void goStandby(boolean sendCommand) {
        seq++;
        spot = Spot.STANDBY;
        landedServer = null;
        lastTickSent = -1;
        lastCountdownSec = -1;
        pendingLeave = false;
        pendingToLobby = false;
        dodging = false;
        clearTasks();
        if (host) refQueued(meKey, seq, true);
        else send(Msg.of("standby").put("seq", seq));
        if ("reconnect".equals(s.followerWait)) {
            p.note("Leaving by reconnecting; waiting for " + opponent + " to open a game...");
            queueAfterRejoin = false;
            reconnectTries = 0;
            reconnect = Reconnect.DISCONNECT_NEXT_TICK;
        } else {
            p.note("Going to the hub; waiting for " + opponent + " to open a game...");
            hubPending = true;
            if (sendCommand) p.runQueueCommand(s.hubCommand);
        }
    }

    /**
     * Host: we confirmed the match, but at the same moment the partner's dodge went off and they
     * left (their "matched" came too late). The fight hasn't started, so undo the match and carry on: we keep
     * this game open (re-checked from scratch) and the partner comes back.
     */
    private void unmatchIfPartnerLeft(int theirSeq) {
        if (state != State.PLAYING || spot != Spot.IN_GAME) return;
        long now = now();
        if (now > protectUntil) return;
        if (countdownZeroAt > 0 && now > countdownZeroAt - 1000) return; // too late: the fight is starting
        if (theirs == null || theirSeq <= theirs.seq) return; // nothing new from them
        partnerGoneAfterMatch();
    }

    /**
     * Right after a match: the partner had already left this game (their dodge went off before our
     * "seen"/"matched" reached them). Not a match after all. If the fight hasn't started, keep the game open for
     * them; if it's starting, it's with a random player, so leave instead of playing it.
     */
    private void partnerGoneAfterMatch() {
        long now = now();
        state = State.ACTIVE;
        seenReported = false;
        lookSeenSeq = -1;
        protectUntil = 0;
        lingerUntil = 0;
        matchedThisRound = false;
        boolean starting = countdownZeroAt > 0 && now > countdownZeroAt - 1000;
        if (!starting) {
            dbg(opponent + " left right as the match was confirmed: not matched after all, keeping this game open");
            p.note(opponent + " left just before the match. Keeping this game open for them...");
            updateLeaveTimer(now);
        } else {
            dbg(opponent + " left before the match: this one is with a random player, leaving");
            p.note(opponent + " wasn't in this match after all (they left before it started). Leaving it...");
            goStandby(true);
        }
    }

    private void onMatched(String server) {
        if (state != State.ACTIVE) return;
        long now = now();
        dbg("MATCHED on " + server);
        p.disarmLeave();
        armedSeq = -1;
        hubPending = false;
        if (reconnect == Reconnect.DISCONNECT_NEXT_TICK) reconnect = Reconnect.NONE; // don't leave the real match
        queueAfterRejoin = false;
        protectUntil = now + PROTECT_MS;
        lingerUntil = now + LINGER_MS;
        lingerCode = myCode;
        String opp = opponent;
        // Stay "playing" (also for a single duel) through the countdown, so a match the partner had
        // just left can still be undone (see partnerGoneAfterMatch). A single duel ends after that.
        state = State.PLAYING;
        pendingLeave = false;
        clearTasks();
        p.matched(opp, repeat ? server + " (round " + round + ")" : server);
    }

    /** Guest: the host started a new round. */
    private void newRoundLocal(int r) {
        round = r;
        if (state == State.PLAYING) {
            state = State.ACTIVE;
            if (spot == Spot.IN_GAME) spot = Spot.STANDBY;
            p.info("Round " + round + " vs " + opponent + ": finding a match...");
        }
    }

    private void beginActive(long now) {
        protectUntil = 0;
        lingerUntil = 0;
        lingerCode = null;
        state = State.ACTIVE;
        lastHeard = now;
        nextHeartbeat = now + s.heartbeatMs;
        round = 1;
        seq = 0;
        spot = Spot.STANDBY;
    }

    /** The partner left the game we're in (before any match): whatever we saw of them here is stale now. */
    private void partnerLeftThisGame() {
        if (partnerLeftSeq == seq) return;
        partnerLeftSeq = seq;
        dbg(opponent + " left our game: anything seen of them here no longer counts");
        seenReported = false;
        lookSeenSeq = -1;
    }

    private boolean opponentConfirmed() {
        if (partnerLeftSeq == seq && spot == Spot.IN_GAME) return false; // they're gone from this game
        if (seenReported) return true; // once we've seen them in this game, we never dodge it
        if (lookSeenSeq == seq && spot == Spot.IN_GAME) return true;
        if (worldReady && spot == Spot.IN_GAME && p.opponentPresent(opponent)) return true;
        // Only bursts seen in THIS game: "Sending you to" arrives before the old world is gone.
        long since = Math.max(landedAt, worldReadyAt);
        return s.sneakSignal && opponentCode != null && spot == Spot.IN_GAME && p.sawSignal(opponentCode, since);
    }

    private void reportSeen() {
        seenReported = true;
        dbg("Saw " + opponent + " in this game -> match");
        if (host) {
            refSeen(meKey, seq);
        } else {
            Msg seen = Msg.of("seen").put("seq", seq);
            if (lookSeenSeq == seq && lookSeenCode != null) seen.put("look", lookSeenCode);
            send(seen);
            // Seeing them is proof: lock in the match now instead of waiting for the host's reply.
            onMatched(landedServer == null ? "?" : landedServer);
        }
    }

    private long lastSlowWarning;

    private static String summary(Msg m) {
        String e = m.encode();
        // drop the routing fields
        return e.replaceAll("(^|&)(from|mid|id)=[^&]*", "").replaceFirst("^&", "");
    }

    private void dbg(String text) {
        p.log(text);
        if (s.debug) p.note("[debug " + (now() % 100_000) + "] " + text);
    }

    private void shareCode() {
        if (myCode == null) myCode = Handshake.code(2 + random.nextInt(2), 1 + random.nextInt(2));
        if (myLook == null) myLook = LookCode.random(random);
        if (nextLook == null) nextLook = LookCode.random(random);
        send(Msg.of("code").put("code", myCode).put("look", myLook).put("next", nextLook));
    }

    private boolean followerWaits() {
        return "hub".equals(s.followerWait) || "reconnect".equals(s.followerWait);
    }

    private void schedule(long delayMs, Runnable r) {
        taskTimes.add(new long[]{now() + Math.max(0, delayMs)});
        tasks.add(r);
    }

    private void clearTasks() {
        taskTimes.clear();
        tasks.clear();
    }

    private void runDueTasks(long now) {
        if (tasks.isEmpty()) return;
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

    // =====================================================================================
    // referee (host only)
    // =====================================================================================

    private Rec rec(String key) {
        return key.equals(meKey) ? mine : theirs;
    }

    private void startRound() {
        if (state == State.IDLE) return;
        state = State.ACTIVE;
        attempts = 0;
        matchedThisRound = false;
        if (round > 1) {
            if (spot == Spot.IN_GAME) spot = Spot.STANDBY;
            p.info("Round " + round + " vs " + opponent + ": finding a match...");
        }
        mine.reset(seq, true);
        theirs.reset(theirs.seq, true);
        if (!"opener".equals(s.strategy)) {
            // Fire both /play commands at the same moment.
            long oneWay = rttMs > 0 ? rttMs / 2 : 150;
            long hostDelay = oneWay + s.syncLeadMs;
            String why = round == 1 ? "Duel started! Queueing together..." : "";
            command(theirs, opponent.toLowerCase(), "now", "queue", Math.max(0, hostDelay - oneWay), why);
            command(mine, meKey, "now", "queue", hostDelay, why);
        } else {
            // The host opens a game first; the other player joins once it's open.
            command(mine, meKey, "now", "queue", 0, round == 1 ? "Duel started! Opening a game for " + opponent + "..." : "");
            tellGuest(me + " is opening a game. You'll queue as soon as it's open...");
        }
    }

    /** Tell a player (us or them) to leave / queue. */
    private void command(Rec r, String key, String when, String then, long delay, String reason) {
        r.commandedSeq = r.seq;
        r.commandedAt = now();
        if (key.equals(meKey)) {
            onGo(r.seq, when, then, delay, reason);
        } else {
            send(Msg.of("go").put("based", r.seq).put("when", when).put("then", then).put("delay", delay)
                    .put("reason", reason).put("round", round));
        }
    }

    private boolean countAttempt() {
        attempts++;
        if (s.maxAttempts > 0 && attempts > s.maxAttempts) {
            endLocal("Couldn't get into the same match after " + s.maxAttempts + " tries.", true);
            return false;
        }
        return true;
    }

    /** Re-check the situation and give out commands. Runs every tick on the host. */
    private void evaluate(long now) {
        if (matchedThisRound || state != State.ACTIVE) return;
        String oKey = opponent.toLowerCase();

        // --- match?
        if ((mine.seen || theirs.seen) && mine.landed && theirs.landed && mine.server.equals(theirs.server)) {
            refMatched(mine.server);
            return;
        }
        // Countdown timing can only CONFIRM a match when the handshake move is off: two different games
        // on the same mini server can start their countdowns at almost the same moment.
        if (!s.sneakSignal && mine.landed && theirs.landed && mine.server.equals(theirs.server)
                && (mine.map == null || theirs.map == null || mine.map.equalsIgnoreCase(theirs.map))) {
            Long gap = commonTickGap(mine, theirs);
            if (gap != null && gap <= s.syncToleranceMs) {
                p.log("Countdowns in sync (" + gap + "ms) -> matched");
                refMatched(mine.server);
                return;
            }
        }

        // --- probably the same game (same server + map, countdowns started together): hold, don't dodge
        // A map that hasn't arrived yet (slow loader) doesn't block a hold; only two different known maps do.
        boolean mapsOk = mine.map == null || theirs.map == null || mine.map.equalsIgnoreCase(theirs.map);
        if (mine.landed && theirs.landed && mine.server.equals(theirs.server) && mapsOk && !mine.held
                && mine.countdownAt >= 0 && theirs.countdownAt >= 0) {
            // Countdown timing only counts against a hold when both sides have live (not held-back) numbers.
            Long gap = commonTickGap(mine, theirs);
            if (gap == null || gap <= 250) {
                dbg("Decision: hold (same server and map, both countdowns running"
                        + (gap == null ? "" : ", " + gap + "ms apart") + ")");
                mine.held = true;
                holdSeq = seq;
                if (pendingLeave) dbg("Hold: cancelling the earlier dodge order");
                pendingLeave = false; // better evidence than whatever ordered the dodge
                mine.commandedSeq = -1;
                theirs.commandedSeq = -1;
                send(Msg.of("hold").put("seq", theirs.seq));
            }
        }

        // --- anyone in a game with a countdown but without their partner -> wrong game, dodge
        if (checkWrongGame(mine, meKey, theirs, opponent, now)) return;
        if (checkWrongGame(theirs, oKey, mine, me, now)) return;

        // --- empty games
        boolean aloneMine = isAlone(mine, now);
        boolean aloneTheirs = isAlone(theirs, now);
        if (aloneMine && aloneTheirs) {
            // two different empty games: the one who landed later goes to find the other
            boolean theyLeave = theirs.landedAt >= mine.landedAt;
            Rec seeker = theyLeave ? theirs : mine;
            String seekerKey = theyLeave ? oKey : meKey;
            String anchor = theyLeave ? me : opponent;
            if (notCommanded(seeker, now)) {
                dbg("Decision: both alone in different empty games; " + (theyLeave ? opponent : me) + " goes to find the other");
                if (!countAttempt()) return;
                command(seeker, seekerKey, "now", "queue", 0,
                        "You're both in different empty games. Leaving to join " + anchor + "'s...");
            }
            return;
        }
        if (aloneMine && theirs.standby && notCommanded(theirs, now)) {
            dbg("Decision: " + me + " is alone in an open game; " + opponent + " comes to join");
            command(theirs, oKey, "now", "queue", 0, me + " is holding an open game. Queueing to join it...");
            return;
        }
        if (aloneTheirs && mine.standby && notCommanded(mine, now)) {
            dbg("Decision: " + opponent + " is alone in an open game; " + me + " comes to join");
            command(mine, meKey, "now", "queue", 0, opponent + " is holding an open game. Queueing to join it...");
            return;
        }
        // nobody is searching (both waiting): the host opens a game
        if (mine.standby && theirs.standby && notCommanded(mine, now)) {
            command(mine, meKey, "now", "queue", 0, "");
        }
    }

    private boolean notCommanded(Rec r, long now) {
        // re-send after a while in case the message got lost
        return r.commandedSeq != r.seq || now - r.commandedAt > 8_000;
    }

    private boolean isAlone(Rec r, long now) {
        // Loaded into the game (or a while since being sent, if the load wasn't noticed) and no countdown.
        long since = r.readyAt >= 0 ? r.readyAt : (now - r.landedAt > 6_000 ? r.landedAt + 6_000 : -1);
        return r.landed && r.countdownAt < 0 && since >= 0 && now - since >= s.openCheckMs;
    }

    /** X has a countdown going (someone joined X's game). If it's clearly not the partner, X dodges. */
    private boolean checkWrongGame(Rec x, String xKey, Rec y, String yName, long now) {
        if (!x.landed || x.countdownAt < 0 || x.commandedSeq == x.seq) return false;
        String why = null;
        if (y.landed && !y.server.equals(x.server)) {
            why = "Different servers (" + x.server + " / " + y.server + ").";
        } else if (y.landed && x.map != null && y.map != null && !x.map.equalsIgnoreCase(y.map)) {
            why = "Different maps (" + x.map + " / " + y.map + ").";
        } else if (!y.landed && now - x.countdownAt > s.landGraceMs) {
            why = "The countdown started without " + yName + ": wrong match.";
        } else if (y.landed && y.countdownAt < 0 && now - x.countdownAt > s.landGraceMs
                && y.readyAt >= 0 && now - y.readyAt > 1_500) {
            why = yName + " is in a different game on the same server: wrong match.";
        } else if (y.landed && y.countdownAt >= 0) {
            Long gap = commonTickGap(x, y);
            if (gap != null && gap > s.syncToleranceMs) why = "Same server but a different match (countdowns out of sync).";
        }
        if (why == null) return false;
        dbg("Decision: " + (x == mine ? me : opponent) + " is in the wrong game: " + why);
        if (!countAttempt()) return true;
        // In a random player's game: dodge at the 2s mark. With followerWait, the follower waits outside the queue.
        boolean toLobby = followerWaits() && x == theirs;
        String who = x == mine ? me : opponent;
        command(x, xKey, "at2", toLobby ? "lobby" : "queue", 0, why + " Dodging at the " + s.leaveAtSeconds + "s mark...");
        if (x == mine) tellGuest(why + " " + who + " is dodging.");
        else p.note(why + " " + who + " is dodging.");
        // Nobody is holding an open game, so a waiting partner queues too, timed to arrive in the queue
        // right when X leaves (X's 2s mark), so the two of them are next to each other in the queue.
        if (!toLobby && y.standby && notCommanded(y, now)) {
            long xLeavesAt = x.countdownAt + Math.max(0, 5 - s.leaveAtSeconds) * 1000L;
            long oneWay = rttMs > 0 ? rttMs / 2 : 150;
            long delay = Math.max(0, xLeavesAt - now - (y == theirs ? oneWay : 0));
            command(y, y == mine ? meKey : opponent.toLowerCase(), "now", "queue", delay, "");
        }
        return true;
    }

    private Long commonTickGap(Rec a, Rec b) {
        Long best = null;
        for (Map.Entry<Integer, Long> e : a.liveTicks.entrySet()) {
            Long other = b.liveTicks.get(e.getKey());
            if (other == null) continue;
            long gap = Math.abs(e.getValue() - other);
            if (best == null || gap < best) best = gap;
        }
        return best;
    }

    /*
     * Messages can arrive out of order (two relays), so every update accepts the newest #seq it
     * hears about, and nothing about the current #seq gets thrown away just because it came early.
     */
    private Rec recFor(String key, int seqNo) {
        Rec r = rec(key);
        if (seqNo > r.seq) r.reset(seqNo, false); // a newer try we hadn't heard about yet
        return seqNo == r.seq ? r : null;
    }

    private void refQueued(String key, int seqNo, boolean standby) {
        Rec r = rec(key);
        if (seqNo > r.seq) {
            boolean wasInGame = r.landed;
            String leftServer = r.server;
            r.reset(seqNo, standby);
            if (wasInGame && state == State.ACTIVE) {
                if (r == theirs) {
                    mine.seen = false;
                    if (spot == Spot.IN_GAME && leftServer != null && leftServer.equals(landedServer)) partnerLeftThisGame();
                } else {
                    theirs.seen = false;
                    send(Msg.of("partner_left").put("server", leftServer == null ? "" : leftServer));
                }
            }
        }
        else if (seqNo == r.seq && !r.landed && r.ticks.isEmpty()) r.standby = standby;
    }

    private void refReport(String key, int seqNo, String server) {
        Rec r = recFor(key, seqNo);
        if (r == null) return;
        r.standby = false;
        r.landed = true;
        r.server = server;
        r.landedAt = now();
        if (r.countdownAt >= 0 && r.countdownAt < r.landedAt) r.landedAt = r.countdownAt;
    }

    private void refTick(String key, int seqNo, int sec, long seenAt, boolean live) {
        Rec r = recFor(key, seqNo);
        if (r == null || sec < 0) return;
        r.standby = false;
        r.ticks.putIfAbsent(sec, seenAt);
        if (live) r.liveTicks.putIfAbsent(sec, seenAt);
        if (r.countdownAt < 0) r.countdownAt = seenAt;
        evaluate(now());
    }

    private void refMap(String key, int seqNo, String map) {
        Rec r = recFor(key, seqNo);
        if (r == null) return;
        r.map = map;
    }

    private void refReady(String key, int seqNo) {
        Rec r = recFor(key, seqNo);
        if (r == null || r.readyAt >= 0) return;
        r.readyAt = now();
    }

    /**
     * Host: the partner says it saw us. With a slow relay this can arrive after we already left that game and
     * landed in another one, maybe on the same mini server: it must not confirm the new game.
     * A head-angle "seen" names the code it saw (a new one every game); a "seen" from the move alone isn't
     * trusted right after landing, which is when a late one about the previous game would arrive.
     */
    private boolean seenIsForThisGame(String look) {
        if (spot != Spot.IN_GAME) {
            dbg("Ignored 'seen' from " + opponent + ": we're not in a game (it was about the one we left)");
            send(Msg.of("partner_left")); // they've locked in on their side: tell them we're gone
            return false;
        }
        if (!look.isEmpty()) {
            if (look.equals(myLook)) return true;
            dbg("Ignored 'seen' from " + opponent + ": they saw our code " + look + ", which was our previous game's");
            send(Msg.of("partner_left"));
            return false;
        }
        long since = now() - landedAt;
        if (since < Math.max(1500, rttMs)) {
            dbg("Ignored 'seen' (move) from " + opponent + ": only " + since + "ms after landing, may be about our previous game");
            return false;
        }
        return true;
    }

    private void refSeen(String key, int seqNo) {
        Rec r = recFor(key, seqNo);
        if (r == null) return;
        r.seen = true;
        evaluate(now());
    }

    private void refMatched(String server) {
        if (matchedThisRound) return;
        matchedThisRound = true;
        if (server == null) server = landedServer != null ? landedServer : "?";
        send(Msg.of("matched").put("server", server));
        onMatched(server);
    }

    private void refGameOver() {
        if (state != State.PLAYING || !repeat || nextRoundScheduled) return;
        nextRoundScheduled = true;
        nextRoundAt = now() + s.repeatDelayMs;
    }

    private void tellGuest(String text) {
        send(Msg.of("note").put("text", text));
    }

    // =====================================================================================
    // reconnect after "slow down" (or to wait outside the queue)
    // =====================================================================================

    private void tickReconnect(long now) {
        switch (reconnect) {
            case DISCONNECT_NEXT_TICK:
                if (p.disconnect()) {
                    reconnect = Reconnect.WAITING;
                    reconnectAt = now + s.reconnectDelayMs;
                } else {
                    reconnect = Reconnect.NONE;
                    if (queueAfterRejoin && state == State.ACTIVE) {
                        queueAfterRejoin = false;
                        schedule(s.rejoinQueueDelayMs, this::queueIfActive);
                    }
                }
                break;
            case WAITING:
                if (now >= reconnectAt) {
                    reconnectTries++;
                    dbg("Reconnecting (try " + reconnectTries + ")");
                    reconnect = Reconnect.CONNECTING;
                    reconnectAt = now + s.rejoinTimeoutMs;
                    p.reconnect();
                }
                break;
            case CONNECTING:
                if (now >= reconnectAt) {
                    if (s.maxReconnectTries > 0 && reconnectTries >= s.maxReconnectTries) {
                        reconnect = Reconnect.NONE;
                        queueAfterRejoin = false;
                        if (state != State.IDLE) endLocal("Couldn't reconnect to the server.", true);
                    } else {
                        reconnect = Reconnect.WAITING;
                        reconnectAt = now + reconnectBackoff();
                    }
                }
                break;
            default:
        }
    }

    /**
     * Call when a new world has loaded (we're actually in the game now, not just being sent there).
     * Until then we don't count as "alone in an empty game" (slow loading would fool that).
     */
    /** The server moved us to a new world (packet reader, in packet order with chat lines). */
    public void onServerWorldSwitch(long arrivedAt) {
        switchMarkers = true;
        if (awaitingSwitch) {
            awaitingSwitch = false;
            dbg("Now in the new game's world (" + (arrivedAt - landedAt) + "ms after landing)");
        }
    }

    /** Another player in our world showed the partner's head-angle signal (packet reader). */
    public void onPartnerLook(int entityId, long arrivedAt) {
        onPartnerLook(entityId, arrivedAt, null);
    }

    public void onPartnerLook(int entityId, long arrivedAt, String code) {
        if (!switchMarkers || state != State.ACTIVE || spot != Spot.IN_GAME || awaitingSwitch || lookSeenSeq == seq) return;
        if (partnerLeftSeq == seq) {
            dbg("Ignored " + opponent + "'s head-angle signal: they already left this game");
            return;
        }
        lookSeenSeq = seq;
        lookSeenCode = code;
        dbg("Saw " + opponent + "'s head-angle signal (entity " + entityId + ", " + (arrivedAt - landedAt) + "ms after landing)");
        if (!seenReported) reportSeen();
        updateLeaveTimer(now());
    }

    /** For the packet reader's log: are we in a duel game right now? */
    public boolean isInGame() {
        return state == State.ACTIVE && spot == Spot.IN_GAME;
    }

    public void onWorldLoaded() {
        if (state == State.ACTIVE && spot != Spot.IN_GAME && !outOfGame) {
            outOfGame = true; // left the game: we're in the hub / a lobby now
            dbg("Left the game (now in a hub/lobby)");
            return;
        }
        if (state != State.ACTIVE || spot != Spot.IN_GAME || worldReady) return;
        worldReady = true;
        worldReadyAt = now();
        dbg("World loaded (" + (now() - landedAt) + "ms after being sent)");
        if (host) refReady(meKey, seq);
        else send(Msg.of("ready").put("seq", seq));
    }

    /** Call when the player has (re)joined a server and is in the world. */
    public void onJoinedServer() {
        if (reconnect != Reconnect.CONNECTING) return;
        reconnect = Reconnect.NONE;
        // reconnectTries is NOT reset here: the server sometimes lets us in and drops us again seconds later.
        // It's reset once we actually land in a game (landed()).
        if (queueAfterRejoin && state == State.ACTIVE) {
            queueAfterRejoin = false;
            p.note("Back on the server. Queueing again...");
            schedule(s.rejoinQueueDelayMs, this::queueIfActive);
        }
        queueAfterRejoin = false;
    }

    /** Run the queue command for the current #seq (already announced to the host). */
    private void queueIfActive() {
        if (state != State.ACTIVE || spot != Spot.QUEUED) return;
        lastPlayAt = now();
        if (!p.runQueueCommand(s.modes.getOrDefault(mode, s.modes.get(s.defaultMode)))) notConnected();
    }

    /** We wanted to queue but aren't on the server (e.g. the server dropped us): reconnect and carry on. */
    private void notConnected() {
        if (reconnect != Reconnect.NONE) {
            queueAfterRejoin = true; // already reconnecting: queue once we're back
            return;
        }
        if (s.maxReconnectTries > 0 && reconnectTries >= s.maxReconnectTries) {
            p.error("Can't stay on the server (dropped " + reconnectTries + " times in a row). Duel cancelled.");
            cancel();
            return;
        }
        long wait = reconnectBackoff();
        p.note("Not on the server right now. Reconnecting in " + wait / 1000 + "s, then queueing again...");
        dbg("Queue failed: not connected; reconnecting in " + wait + "ms (after " + reconnectTries + " tries)");
        queueAfterRejoin = true;
        reconnect = Reconnect.WAITING;
        reconnectAt = now() + wait;
    }

    /** 5s, 10s, 20s, 40s, then 60s: don't hammer a server that keeps dropping us. */
    private long reconnectBackoff() {
        long wait = s.reconnectDelayMs << Math.min(reconnectTries, 4);
        return Math.min(60_000, wait);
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
        mode = null;
        repeat = false;
        round = 0;
        spot = Spot.STANDBY;
        seq = 0;
        pendingLeave = false;
        pendingToLobby = false;
        lastTickSent = -1;
        lastCountdownSec = -1;
        seenReported = false;
        mapReported = false;
        dodging = false;
        hubPending = false;
        queueAfterRejoin = false;
        myCode = null;
        opponentCode = null;
        opponentLook = null;
        myLook = null;
        nextLook = null;
        p.setPartnerLook(null);
        holdSeq = -1;
        hubDodgeAt = -1;
        countdownZeroAt = -1;
        if (armedSeq >= 0) p.disarmLeave();
        armedSeq = -1;
        mine.reset(0, true);
        theirs.reset(0, true);
        attempts = 0;
        matchedThisRound = false;
        nextRoundScheduled = false;
        startPending = false;
        pingsLeft = 0;
        landedServer = null;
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
        String t0 = m.type();
        if (!t0.equals("hb") && !t0.equals("ping") && !t0.equals("pong")) dbg("-> " + name + " " + summary(m));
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

    /** Time source (tests replace it to run in fast-forward). */
    public static java.util.function.LongSupplier clock = System::currentTimeMillis;

    private static long now() {
        return clock.getAsLong();
    }
}
