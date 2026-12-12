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
            "(?i)(slow down|too (fast|quickly|many)|don'?t spam|do not spam|please wait|wait (a|before)|cool ?down|rate ?limit)";

    public final String relayHost;
    public final int relayPort;
    public final String channel;
    public final String queueCommand;
    public final boolean sounds;
    public final DuelCore.Settings core = new DuelCore.Settings();

    public DuelConfig(File file) {
        Configuration c = new Configuration(file);
        c.load();

        relayHost = c.getString("relayHost", "relay", "broker.hivemq.com",
                "Public MQTT relay the mods use to talk to each other. Everyone must use the same one.");
        relayPort = c.getInt("relayPort", "relay", 1883, 1, 65535,
                "Relay port (plain MQTT).");
        String ch = c.getString("channel", "relay", DEFAULT_CHANNEL,
                "Channel name. Only players with the same channel can see each other. "
                        + "Everyone using this build already shares the same private channel, so you normally don't need to change it.");
        if (ch.equals("duelsync-v1")) {
            // Old shared default from an earlier version: move to this build's private channel.
            c.get("relay", "channel", DEFAULT_CHANNEL).set(DEFAULT_CHANNEL);
            ch = DEFAULT_CHANNEL;
        }
        channel = ch;

        queueCommand = c.getString("queueCommand", "duels", "/play duels_op_duel",
                "Command used to queue (and requeue) for the duel.");
        core.sendingPattern = compile(c.getString("sendingPattern", "duels", DEFAULT_SENDING,
                "Regex for the 'Sending you to <server>!' message. Group 1 must be the server name."), DEFAULT_SENDING);
        core.countdownPattern = compile(c.getString("countdownPattern", "duels", DEFAULT_COUNTDOWN,
                "Regex for the pre-match countdown (checked in chat, action bar and titles). Group 1 must be the seconds left."), DEFAULT_COUNTDOWN);
        core.leaveAtSeconds = c.getInt("leaveAtSeconds", "duels", 2, -1, 30,
                "When in the wrong match, leave when the countdown reaches this many seconds. -1 = leave immediately.");
        core.leaveFallbackMs = 1000L * c.getInt("leaveFallbackSeconds", "duels", 10, 1, 120,
                "If told to leave but no countdown shows up (e.g. still waiting for an opponent), leave after this many seconds anyway.");
        core.rateLimitPattern = compile(c.getString("rateLimitPattern", "duels", DEFAULT_RATE_LIMIT,
                "Regex for the server telling you to slow down when the mod tries to leave (dodge) a wrong match. The mod then disconnects, "
                        + "reconnects and keeps going. Player chat (lines with ': ') is ignored."), DEFAULT_RATE_LIMIT);
        core.reconnectDelayMs = 1000L * c.getInt("reconnectDelaySeconds", "duels", 3, 1, 60,
                "Seconds to wait after disconnecting before reconnecting.");
        core.rejoinQueueDelayMs = 1000L * c.getInt("rejoinQueueDelaySeconds", "duels", 3, 0, 60,
                "Seconds to wait after rejoining before queueing again.");
        core.maxAttempts = c.getInt("maxAttempts", "duels", 15, 1, 100,
                "Give up after this many requeues.");
        core.syncToleranceMs = c.getInt("syncToleranceMs", "duels", 500, 50, 3000,
                "Max gap (ms) between both players seeing the same countdown number to count as the same match.");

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
