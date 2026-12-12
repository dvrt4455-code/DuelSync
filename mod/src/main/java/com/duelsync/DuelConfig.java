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
        channel = c.getString("channel", "relay", "duelsync-v1",
                "Channel name. Only players with the same channel can see each other. "
                        + "Change it to something unique for your server and give everyone the same value.");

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
