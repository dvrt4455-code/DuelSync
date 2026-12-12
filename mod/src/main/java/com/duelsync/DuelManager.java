package com.duelsync;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.event.ClickEvent;
import net.minecraft.event.HoverEvent;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

/**
 * Client-side duel state. All methods run on the Minecraft main thread.
 *
 * Flow:
 *   /ds challenge Bob  -> backend -> Bob gets a clickable invite
 *   Bob accepts        -> backend sends "queue" to both players
 *   both run /play ... -> each mod reads "Sending you to X!" and reports X
 *   backend compares   -> different / missing X: "queue" again (leave at the 2s mark)
 *                         same X: both mods report countdown ticks (5, 4, 3...)
 *   backend compares   -> ticks line up: "matched"; out of sync: "queue" again
 *   safety net         -> if still unconfirmed when the countdown hits 2, leave and requeue
 */
public class DuelManager {
    private enum State { IDLE, OUTGOING, QUEUEING }

    private final Minecraft mc = Minecraft.getMinecraft();

    private State state = State.IDLE;
    private String activeId;
    private String opponent;
    private int attempt;
    /** Waiting for "Sending you to X!" after running the queue command. */
    private boolean awaitingReport;
    /** We reported a server this attempt and are sitting in that match/lobby. */
    private boolean inServer;
    /** The backend told us this match is wrong; leave at the countdown mark. */
    private boolean pendingLeave;
    private int lastTickSent = -1;
    private int lastCountdownSec = -1;
    private long lastCountdownAt;

    /** Incoming invites: challenge id -> challenger name (newest last). */
    private final Map<String, String> invites = new LinkedHashMap<>();

    private static class Scheduled {
        final long runAt;
        final Runnable task;
        Scheduled(long runAt, Runnable task) { this.runAt = runAt; this.task = task; }
    }
    private final List<Scheduled> scheduled = new ArrayList<>();

    // ---------------------------------------------------------------- backend messages

    public void handle(JsonObject m) {
        String t = str(m, "t");
        switch (t) {
            case "welcome":
                DuelSync.LOG.info("Logged in to backend as {}", str(m, "name"));
                break;

            case "info":
                info(str(m, "msg"));
                break;

            case "error":
                error(str(m, "msg"));
                break;

            case "challenge_sent":
                state = State.OUTGOING;
                activeId = str(m, "id");
                opponent = str(m, "to");
                info("Challenge sent to " + opponent + ". Waiting for them to accept...");
                break;

            case "challenge": {
                String id = str(m, "id");
                String from = str(m, "from");
                invites.put(id, from);
                showInvite(id, from);
                sound("random.orb", 1.0F);
                break;
            }

            case "queue": {
                String id = str(m, "id");
                int n = m.get("attempt").getAsInt();
                int max = m.get("maxAttempts").getAsInt();
                long delay = m.get("delayMs").getAsLong();
                // We already left on our own (2s safety net) and moved to this attempt.
                if (state == State.QUEUEING && id.equals(activeId) && n <= attempt) break;

                state = State.QUEUEING;
                activeId = id;
                opponent = str(m, "opponent");
                attempt = n;
                invites.remove(id);
                awaitingReport = false;
                lastTickSent = -1;
                scheduled.clear(); // drop any older queue command that hasn't run yet

                final int att = attempt;
                if (inServer && DuelSync.config.leaveAtSeconds >= 0) {
                    // Sitting in the wrong match: dodge at the countdown mark.
                    pendingLeave = true;
                    info(gray(str(m, "reason") + " Leaving at the " + DuelSync.config.leaveAtSeconds
                            + "s mark (attempt " + attempt + "/" + max + ")..."));
                    if (countdownIsRecent() && lastCountdownSec <= DuelSync.config.leaveAtSeconds) {
                        leaveNow();
                    } else {
                        schedule(DuelSync.config.leaveFallbackSeconds * 1000L, () -> {
                            if (pendingLeave && att == attempt && id.equals(activeId)) leaveNow();
                        });
                    }
                } else {
                    if (attempt == 1) {
                        info("Duel with " + opponent + " started! Queueing together...");
                    } else {
                        info(gray(str(m, "reason") + " Requeueing (attempt " + attempt + "/" + max + ")..."));
                    }
                    schedule(delay, () -> runQueue(id, att));
                }
                break;
            }

            case "same_server":
                if (str(m, "id").equals(activeId)) {
                    info(gray("Same server (" + str(m, "server") + ") - checking the countdown..."));
                }
                break;

            case "matched":
                if (str(m, "id").equals(activeId)) {
                    sound("random.levelup", 1.0F);
                    chat(prefix().appendSibling(colored("Matched with " + opponent + " on " + str(m, "server") + "!", EnumChatFormatting.GREEN)));
                    reset();
                }
                break;

            case "ended": {
                String id = str(m, "id");
                invites.remove(id);
                if (id.equals(activeId)) {
                    error(str(m, "reason"));
                    reset();
                } else {
                    info(gray(str(m, "reason")));
                }
                break;
            }

            default:
                break;
        }
    }

    public void onDisconnected() {
        if (state != State.IDLE) error("Lost connection to the DuelSync server. Duel cancelled.");
        invites.clear();
        reset();
    }

    private void runQueue(String id, int att) {
        if (!id.equals(activeId) || att != attempt || state != State.QUEUEING) return;
        sendQueueCommand();
    }

    /** Leave the current (wrong) match by queueing again. */
    private void leaveNow() {
        pendingLeave = false;
        sendQueueCommand();
    }

    private void sendQueueCommand() {
        if (mc.thePlayer == null) {
            // Not on a server, so the command can't be run. Give up on this duel.
            cancel();
            return;
        }
        inServer = false;
        lastTickSent = -1;
        lastCountdownSec = -1;
        awaitingReport = true;
        mc.thePlayer.sendChatMessage(DuelSync.config.queueCommand);
    }

    private boolean countdownIsRecent() {
        return lastCountdownSec >= 0 && System.currentTimeMillis() - lastCountdownAt < 1500;
    }

    // ---------------------------------------------------------------- game events

    @SubscribeEvent
    public void onChat(ClientChatReceivedEvent event) {
        if (state != State.QUEUEING || event.message == null) return;
        String text = clean(event.message.getUnformattedText());

        if (awaitingReport) {
            Matcher matcher = DuelSync.config.sendingPattern.matcher(text);
            if (matcher.find()) {
                String server = matcher.group(1);
                awaitingReport = false;
                inServer = true;

                JsonObject o = new JsonObject();
                o.addProperty("t", "report");
                o.addProperty("id", activeId);
                o.addProperty("attempt", attempt);
                o.addProperty("server", server);
                DuelSync.backend.send(o);
                DuelSync.LOG.info("Reported server {} for attempt {}", server, attempt);
                return;
            }
        }
        onScreenText(text);
    }

    /** Chat, action bar and title text all come through here to look for the countdown. */
    public void onScreenText(String raw) {
        if (state != State.QUEUEING || !inServer || raw == null) return;
        Matcher matcher = DuelSync.config.countdownPattern.matcher(clean(raw));
        if (!matcher.find()) return;

        int sec;
        try {
            sec = Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return;
        }
        lastCountdownSec = sec;
        lastCountdownAt = System.currentTimeMillis();

        // Report each second once (titles are often sent more than once per second).
        if (sec != lastTickSent) {
            lastTickSent = sec;
            JsonObject o = new JsonObject();
            o.addProperty("t", "tick");
            o.addProperty("id", activeId);
            o.addProperty("attempt", attempt);
            o.addProperty("sec", sec);
            DuelSync.backend.send(o);
        }

        int leaveAt = DuelSync.config.leaveAtSeconds;
        if (leaveAt >= 0 && sec <= leaveAt) {
            if (pendingLeave) {
                // Backend already said this is the wrong match.
                leaveNow();
            } else {
                // Still not confirmed by the 2s mark: assume wrong match, leave, and tell the backend.
                JsonObject o = new JsonObject();
                o.addProperty("t", "left");
                o.addProperty("id", activeId);
                o.addProperty("attempt", attempt);
                DuelSync.backend.send(o);
                attempt++;
                info(gray("Couldn't confirm " + opponent + " by the " + leaveAt + "s mark. Leaving and requeueing..."));
                leaveNow();
            }
        }
    }

    private static String clean(String s) {
        return EnumChatFormatting.getTextWithoutFormattingCodes(s).trim();
    }

    @SubscribeEvent
    public void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || scheduled.isEmpty()) return;
        long now = System.currentTimeMillis();
        List<Runnable> due = new ArrayList<>();
        for (Iterator<Scheduled> it = scheduled.iterator(); it.hasNext(); ) {
            Scheduled s = it.next();
            if (s.runAt <= now) {
                due.add(s.task);
                it.remove();
            }
        }
        for (Runnable r : due) r.run();
    }

    // ---------------------------------------------------------------- commands

    public void challenge(String target) {
        if (!checkConnected()) return;
        if (state != State.IDLE) {
            error("You already have a duel in progress. Use /ds cancel first.");
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("t", "challenge");
        o.addProperty("target", target);
        DuelSync.backend.send(o);
    }

    public void accept(String id) {
        if (!checkConnected()) return;
        id = resolveInvite(id);
        if (id == null) return;
        if (state != State.IDLE) {
            error("You already have a duel in progress. Use /ds cancel first.");
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("t", "accept");
        o.addProperty("id", id);
        DuelSync.backend.send(o);
    }

    public void decline(String id) {
        if (!checkConnected()) return;
        id = resolveInvite(id);
        if (id == null) return;
        invites.remove(id);
        JsonObject o = new JsonObject();
        o.addProperty("t", "decline");
        o.addProperty("id", id);
        DuelSync.backend.send(o);
        info("Challenge declined.");
    }

    public void cancel() {
        if (state == State.IDLE) {
            error("You don't have a duel in progress.");
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("t", "cancel");
        o.addProperty("id", activeId);
        DuelSync.backend.send(o);
        // The backend replies with "ended", which resets our state.
    }

    public void status() {
        String conn = DuelSync.backend.isReady()
                ? EnumChatFormatting.GREEN + "connected"
                : EnumChatFormatting.RED + "not connected";
        info("Server: " + conn);
        switch (state) {
            case IDLE: info("No duel in progress."); break;
            case OUTGOING: info("Waiting for " + opponent + " to accept."); break;
            case QUEUEING: info("Queueing with " + opponent + " (attempt " + attempt + ")."); break;
        }
        if (!invites.isEmpty()) info("Pending invites from: " + String.join(", ", invites.values()));
    }

    // ---------------------------------------------------------------- helpers

    private String resolveInvite(String id) {
        if (id != null) {
            if (invites.containsKey(id)) return id;
            // Allow "/ds accept <playerName>" too.
            for (Map.Entry<String, String> e : invites.entrySet()) {
                if (e.getValue().equalsIgnoreCase(id)) return e.getKey();
            }
            error("No invite found for '" + id + "'.");
            return null;
        }
        if (invites.isEmpty()) {
            error("You have no pending invites.");
            return null;
        }
        String last = null;
        for (String k : invites.keySet()) last = k;
        return last;
    }

    private boolean checkConnected() {
        if (DuelSync.backend.isReady()) return true;
        error("Not connected to the DuelSync server. Check host/port in config/duelsync.cfg.");
        return false;
    }

    private void reset() {
        state = State.IDLE;
        activeId = null;
        opponent = null;
        attempt = 0;
        awaitingReport = false;
        inServer = false;
        pendingLeave = false;
        lastTickSent = -1;
        lastCountdownSec = -1;
        scheduled.clear();
    }

    private void schedule(long delayMs, Runnable task) {
        scheduled.add(new Scheduled(System.currentTimeMillis() + Math.max(0, delayMs), task));
    }

    private void showInvite(String id, String from) {
        IChatComponent msg = prefix()
                .appendSibling(colored(from + " challenged you to a duel! ", EnumChatFormatting.YELLOW))
                .appendSibling(button("[ACCEPT]", EnumChatFormatting.GREEN, "/ds accept " + id, "Click to accept"))
                .appendSibling(new ChatComponentText(" "))
                .appendSibling(button("[DECLINE]", EnumChatFormatting.RED, "/ds decline " + id, "Click to decline"));
        chat(msg);
    }

    private static IChatComponent button(String label, EnumChatFormatting color, String command, String hover) {
        ChatComponentText c = new ChatComponentText(label);
        c.setChatStyle(new ChatStyle()
                .setColor(color)
                .setBold(true)
                .setChatClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command))
                .setChatHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new ChatComponentText(hover))));
        return c;
    }

    private static IChatComponent colored(String text, EnumChatFormatting color) {
        ChatComponentText c = new ChatComponentText(text);
        c.setChatStyle(new ChatStyle().setColor(color));
        return c;
    }

    private static IChatComponent prefix() {
        return colored("[DuelSync] ", EnumChatFormatting.GOLD);
    }

    private static String gray(String s) {
        return EnumChatFormatting.GRAY + s;
    }

    void info(String text) {
        chat(prefix().appendSibling(colored(text, EnumChatFormatting.WHITE)));
    }

    void error(String text) {
        chat(prefix().appendSibling(colored(text, EnumChatFormatting.RED)));
    }

    private void chat(IChatComponent c) {
        if (mc.thePlayer != null) mc.thePlayer.addChatMessage(c);
        else DuelSync.LOG.info(c.getUnformattedText());
    }

    private void sound(String name, float pitch) {
        if (!DuelSync.config.sounds) return;
        mc.getSoundHandler().playSound(PositionedSoundRecord.create(new ResourceLocation(name), pitch));
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }
}
