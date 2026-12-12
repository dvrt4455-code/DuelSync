package com.duelsync;

import com.duelsync.core.DuelCore;
import net.minecraftforge.common.config.Configuration;

import java.io.File;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Settings stored in .minecraft/config/duelsync.cfg */
public class DuelConfig {
    public static final String DEFAULT_SENDING = "^Sending you to ([A-Za-z0-9_\\-]+)!?$";
    // Matches "The game starts in 5 seconds!", "Starting in 3s", or a title that is just "5".
    public static final String DEFAULT_COUNTDOWN = "(?i)^(?:.*\\b(?:starts?|starting|begins?|beginning) in )?(\\d{1,2})(?:s| seconds?)?!?$";

    /** Private channel for this server's players (random, so strangers on the public relay won't stumble into it). */
    public static final String DEFAULT_CHANNEL = "duelsync-96b8ee017aae";

    public static final String DEFAULT_RATE_LIMIT =
            "(?i)(woah there, slow down|slow down|don'?t spam the command|too (fast|quickly|many))";
    public static final String DEFAULT_MODES = "op=/play duels_op_duel, boxing=/play duels_boxing_duel";
    // End-of-game stats line, or the "<name> won the duel!" title (same as Duck Dueller uses).
    public static final String DEFAULT_GAME_END = "(Accuracy|won the duel!)";

    public static final String DEFAULT_RELAYS = "broker.emqx.io:1883,broker.hivemq.com:1883";

    /** host:port entries. The mod connects to all of them and sends through all of them. */
    public final java.util.List<String> relays = new java.util.ArrayList<>();
    public final String channel;
    public final boolean sounds;
    public final Pattern mapPattern;
    public static final String DEFAULT_MAP = "(?i)\\bMap: ?(.+)";
    public static final String DEFAULT_HUB_CONFIRM = "(?i)are you sure.*type /\\w+ again";
    public final DuelCore.Settings core = new DuelCore.Settings();

    public DuelConfig(File file) {
        Configuration c = new Configuration(file);
        c.load();

        // Old single-relay settings from earlier versions are no longer used.
        if (c.hasCategory("relay")) {
            c.getCategory("relay").remove("relayHost");
            c.getCategory("relay").remove("relayPort");
        }
        String list = c.getString("relays", "relay", DEFAULT_RELAYS,
                "Public MQTT relays (host:port, comma separated). The mod connects to all of them and sends every "
                        + "message through each, so it keeps working if one is down or blocked. Players need at least one in common.");
        for (String r : list.split(",")) {
            r = r.trim();
            if (r.matches("[A-Za-z0-9.\\-]+:\\d{1,5}")) relays.add(r);
        }
        if (relays.isEmpty()) {
            for (String r : DEFAULT_RELAYS.split(",")) relays.add(r);
        }
        String ch = c.getString("channel", "relay", DEFAULT_CHANNEL,
                "Channel name. Only players with the same channel can see each other. "
                        + "Everyone using this build already shares the same private channel, so you normally don't need to change it.");
        if (ch.equals("duelsync-v1")) {
            // Old shared default from an earlier version: move to this build's private channel.
            c.get("relay", "channel", DEFAULT_CHANNEL).set(DEFAULT_CHANNEL);
            ch = DEFAULT_CHANNEL;
        }
        channel = ch;

        if (c.hasCategory("duels")) c.getCategory("duels").remove("queueCommand"); // replaced by "modes"
        String modeList = c.getString("modes", "duels", DEFAULT_MODES,
                "Duel modes: name=command, comma separated. Use the name in /ds challenge <player> <mode>. "
                        + "Both players need the mode.");
        for (String entry : modeList.split(",")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) continue;
            String name = entry.substring(0, eq).trim().toLowerCase();
            String cmd = entry.substring(eq + 1).trim();
            if (name.matches("[a-z0-9_]+") && cmd.startsWith("/")) core.modes.put(name, cmd);
        }
        if (core.modes.isEmpty()) {
            core.modes.put("op", "/play duels_op_duel");
            core.modes.put("boxing", "/play duels_boxing_duel");
        }
        String def = c.getString("defaultMode", "duels", "op",
                "Mode used when /ds challenge doesn't name one.").toLowerCase();
        core.defaultMode = core.modes.containsKey(def) ? def : core.modes.keySet().iterator().next();
        core.gameEndPattern = compile(c.getString("gameEndPattern", "duels", DEFAULT_GAME_END,
                "Regex for the game being over (used by repeat mode)."), DEFAULT_GAME_END);
        core.repeatDelayMs = 1000L * c.getInt("repeatDelaySeconds", "duels", 3, 0, 60,
                "Repeat mode: seconds after a game ends before queueing the next round.");
        core.sendingPattern = compile(c.getString("sendingPattern", "duels", DEFAULT_SENDING,
                "Regex for the 'Sending you to <server>!' message. Group 1 must be the server name."), DEFAULT_SENDING);
        core.countdownPattern = compile(c.getString("countdownPattern", "duels", DEFAULT_COUNTDOWN,
                "Regex for the pre-match countdown (checked in chat, action bar and titles). Group 1 must be the seconds left."), DEFAULT_COUNTDOWN);
        if (c.hasCategory("duels")) {
            c.getCategory("duels").remove("leaveAtSeconds");
            c.getCategory("duels").remove("dodgeSecondsBeforeStart"); // old default was 1s: too late sometimes
        }
        core.leaveAtSeconds = c.getInt("leaveSecondsBeforeStart", "duels", 2, 1, 4,
                "When in the wrong match, dodge this many seconds before the game starts (sent by a precise timer, "
                        + "so a busy/slow game doesn't make it late).");
        core.leaveFallbackMs = 1000L * c.getInt("leaveFallbackSeconds", "duels", 10, 1, 120,
                "If told to leave but no countdown shows up (e.g. still waiting for an opponent), leave after this many seconds anyway.");
        core.rateLimitPattern = compile(c.getString("rateLimitPattern", "duels", DEFAULT_RATE_LIMIT,
                "Regex for the server telling you to slow down when the mod tries to leave (dodge) a wrong match. See slowDownAction for what happens, "
                        + "reconnects and keeps going. Player chat (lines with ': ') is ignored."), DEFAULT_RATE_LIMIT);
        if (c.hasCategory("duels")) c.getCategory("duels").remove("reconnectDelaySeconds");
        core.reconnectDelayMs = 1000L * c.getInt("reconnectWaitSeconds", "duels", 5, 1, 60,
                "Seconds to wait after disconnecting before reconnecting (too quick and the server drops you again).");
        core.slowDownAction = c.getString("slowDownAction", "duels", "hub",
                "When the server says to slow down while dodging: hub = leave through the hub and queue again "
                        + "(no disconnect); reconnect = disconnect and reconnect.",
                new String[]{"hub", "reconnect"});
        core.rejoinQueueDelayMs = 1000L * c.getInt("rejoinQueueDelaySeconds", "duels", 3, 0, 60,
                "Seconds to wait after rejoining before queueing again.");
        if (c.hasCategory("duels")) c.getCategory("duels").remove("sneakSignal");
        core.sneakSignal = c.getBoolean("handshakeMove", "duels", true,
                "Confirm the opponent with a secret move before the match (works even when the server hides names): "
                        + "your character jumps, taps shift and swings its arm in a quick burst right after landing in a game.");
        core.lookSignal = c.getBoolean("headAngleSignal", "duels", true,
                "Confirm the opponent by where your character looks: right after landing in a game your view switches "
                        + "between two exact random angles (new ones every game). The other mod reads them from the "
                        + "server's packets the moment you appear, which is much faster than the move.");
        core.mapCheck = c.getBoolean("mapCheck", "duels", true,
                "Compare map names from the scoreboard sidebar: different maps = different matches, so dodge.");
        mapPattern = compile(c.getString("mapPattern", "duels", DEFAULT_MAP,
                "Regex for the map line in the scoreboard sidebar. Group 1 = map name."), DEFAULT_MAP);
        if (c.hasCategory("duels")) {
            c.getCategory("duels").remove("maxAttempts");
            c.getCategory("duels").remove("maxTries");
        }
        core.maxAttempts = c.getInt("maxTriesPerRound", "duels", 0, 0, 10000,
                "Give up after this many dodges in one round. 0 = keep trying until you're in a match together.");
        if (c.hasCategory("duels")) {
            c.getCategory("duels").remove("chatHandshake");
            c.getCategory("duels").remove("chatGreeting");
        }
        core.strategy = c.getString("strategy", "duels", "hybrid",
                "hybrid = one player opens a game and holds it, the other joins it (best when players wait in open games). "
                        + "together = both always queue at the same moment.",
                new String[]{"hybrid", "together"});
        if (c.hasCategory("duels")) c.getCategory("duels").remove("followerWait");
        core.followerWait = c.getString("followerWait2", "duels", "hub",
                "After the follower dodges a wrong match: hub (default) = go to the hub and wait "
                        + "until the opener holds an open game; reconnect = disconnect/reconnect and wait; none = requeue right away.",
                new String[]{"none", "hub", "reconnect"});
        core.hubCommand = c.getString("hubCommand", "duels", "/hub",
                "Command to leave a game without queueing (used by followerWait=hub).");
        core.hubConfirmPattern = compile(c.getString("hubConfirmPattern", "duels", DEFAULT_HUB_CONFIRM,
                "If the server asks to confirm leaving, the hub command is sent again."), DEFAULT_HUB_CONFIRM);
        core.syncToleranceMs = c.getInt("syncToleranceMs3", "duels", 500, 50, 3000,
                "Backup check only (the main check is seeing the opponent in your game): max gap (ms) between both "
                        + "players seeing the same countdown number to count as the same match.");
        if (c.hasCategory("duels")) {
            c.getCategory("duels").remove("syncToleranceMs");
            c.getCategory("duels").remove("syncToleranceMs2");
        }

        sounds = c.getBoolean("sounds", "general", true,
                "Play a sound for challenges and matches.");

        if (c.hasChanged()) c.save();
    }

    private static Pattern compile(String regex, String fallback) {
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            DuelSync.LOG.error("Invalid regex in config '{}', using default", regex, e);
            return Pattern.compile(fallback);
        }
    }
}
