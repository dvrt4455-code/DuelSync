package com.duelsync;

import net.minecraftforge.common.config.Configuration;

import java.io.File;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Settings stored in .minecraft/config/duelsync.cfg */
public class DuelConfig {
    public static final String DEFAULT_SENDING = "^Sending you to ([A-Za-z0-9_\\-]+)!?$";
    // Matches "The game starts in 5 seconds!", "Starting in 5s", or a title that is just "5".
    public static final String DEFAULT_COUNTDOWN = "(?i)^(?:.*\\b(?:starts?|starting|begins?|beginning) in )?(\\d{1,2})(?:s| seconds?)?!?$";

    public final String host;
    public final int port;
    public final String queueCommand;
    public final Pattern sendingPattern;
    public final Pattern countdownPattern;
    public final int leaveAtSeconds;
    public final int leaveFallbackSeconds;
    public final boolean sounds;

    public DuelConfig(File file) {
        Configuration c = new Configuration(file);
        c.load();

        host = c.getString("host", "backend", "127.0.0.1",
                "Address of the DuelSync backend server.");
        port = c.getInt("port", "backend", 25600, 1, 65535,
                "Port of the DuelSync backend server.");

        queueCommand = c.getString("queueCommand", "duels", "/play duels_op_duel",
                "Command used to queue (and requeue) for the duel.");
        sendingPattern = compile(c.getString("sendingPattern", "duels", DEFAULT_SENDING,
                "Regex for the 'Sending you to <server>!' chat message. Group 1 must be the server name."), DEFAULT_SENDING);
        countdownPattern = compile(c.getString("countdownPattern", "duels", DEFAULT_COUNTDOWN,
                "Regex for the pre-match countdown (checked in chat, action bar and titles). Group 1 must be the seconds left."), DEFAULT_COUNTDOWN);
        leaveAtSeconds = c.getInt("leaveAtSeconds", "duels", 2, -1, 30,
                "When in the wrong match, leave when the countdown reaches this many seconds. -1 = leave immediately.");
        leaveFallbackSeconds = c.getInt("leaveFallbackSeconds", "duels", 10, 1, 120,
                "If told to leave but no countdown shows up (e.g. still waiting for an opponent), leave after this many seconds anyway.");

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
