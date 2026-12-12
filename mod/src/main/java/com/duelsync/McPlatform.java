package com.duelsync;

import com.duelsync.core.DuelCore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.scoreboard.Score;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.ScorePlayerTeam;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.event.ClickEvent;
import net.minecraft.event.HoverEvent;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;

/** Connects the duel logic to the game: chat output, sounds and the queue command. */
public class McPlatform implements DuelCore.Platform {
    private final Minecraft mc = Minecraft.getMinecraft();
    private static ServerData lastServer;

    @Override
    public boolean runQueueCommand(String command) {
        if (command == null) return false;
        if (mc.thePlayer != null) {
            DebugLog.write("Command: " + command);
            mc.thePlayer.sendChatMessage(command);
            return true;
        }
        // No player right now: that also happens for a moment while the server moves us to another world.
        // Only "not on a server" if the connection itself is gone.
        net.minecraft.network.NetworkManager net = connection();
        if (net != null && net.isChannelOpen()) {
            DebugLog.write("Command: " + command + " (still loading the world; sent straight to the server)");
            net.sendPacket(new net.minecraft.network.play.client.C01PacketChatMessage(command));
            return true;
        }
        DebugLog.write("Command: " + command + " (not on a server!)");
        return false;
    }

    /** The game's connection to the server (found by type, so it works with any mappings), or null. */
    static net.minecraft.network.NetworkManager connection() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.getNetHandler() != null) return mc.getNetHandler().getNetworkManager();
        try {
            for (java.lang.reflect.Field f : Minecraft.class.getDeclaredFields()) {
                if (f.getType() == net.minecraft.network.NetworkManager.class) {
                    f.setAccessible(true);
                    return (net.minecraft.network.NetworkManager) f.get(mc);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Players in our game are loaded in our world and/or listed in a scoreboard team
     * (pre-game duels put both players in a hidden team, which is what Duck Dueller reads too).
     */
    @Override
    public boolean opponentPresent(String name) {
        if (mc.theWorld == null || mc.thePlayer == null || name == null) return false;
        for (EntityPlayer player : mc.theWorld.playerEntities) {
            if (player != mc.thePlayer && name.equalsIgnoreCase(player.getName())) return true;
        }
        Scoreboard board = mc.theWorld.getScoreboard();
        if (board != null) {
            for (ScorePlayerTeam team : board.getTeams()) {
                for (String member : team.getMembershipCollection()) {
                    if (name.equalsIgnoreCase(member)) return true;
                }
            }
        }
        return false;
    }

    @Override
    public void info(String text) {
        chat(prefix().appendSibling(colored(text, EnumChatFormatting.WHITE)));
    }

    @Override
    public void note(String text) {
        chat(prefix().appendSibling(colored(text, EnumChatFormatting.GRAY)));
    }

    @Override
    public void error(String text) {
        chat(prefix().appendSibling(colored(text, EnumChatFormatting.RED)));
    }

    @Override
    public void setSignal(String code) {
        HandshakeMove.set(code);
    }

    @Override
    public boolean sawSignal(String code, long sinceMillis) {
        return HandshakeMove.saw(code, sinceMillis);
    }

    @Override
    public boolean sawActivity(long sinceMillis) {
        return HandshakeMove.sawActivity(sinceMillis);
    }

    /** Reads "Map: X" (or whatever mapPattern says) from the scoreboard sidebar. */
    @Override
    public String currentMap() {
        if (mc.theWorld == null) return null;
        Scoreboard board = mc.theWorld.getScoreboard();
        ScoreObjective sidebar = board.getObjectiveInDisplaySlot(1);
        if (sidebar == null) return null;
        for (Score score : board.getSortedScores(sidebar)) {
            String name = score.getPlayerName();
            String line = ScorePlayerTeam.formatPlayerName(board.getPlayersTeam(name), name);
            line = ClientEvents.clean(line).replaceAll("[^\\x20-\\x7E]", "").trim();
            java.util.regex.Matcher m = DuelSync.config.mapPattern.matcher(line);
            if (m.find()) {
                String map = m.group(1).trim();
                if (!map.isEmpty()) return map;
            }
        }
        return null;
    }

    @Override
    public void invite(String id, String from, String mode, boolean repeat) {
        String line = EnumChatFormatting.GOLD + "" + EnumChatFormatting.STRIKETHROUGH + "-----------------------------------------------------";
        chat(new ChatComponentText(line));
        chat(new ChatComponentText("  ")
                .appendSibling(colored(from, EnumChatFormatting.AQUA))
                .appendSibling(colored(" challenged you to a ", EnumChatFormatting.YELLOW))
                .appendSibling(colored(mode, EnumChatFormatting.GOLD))
                .appendSibling(colored(" duel" + (repeat ? " (repeat mode)" : "") + "!", EnumChatFormatting.YELLOW)));
        chat(new ChatComponentText("  ")
                .appendSibling(button("[ACCEPT]", EnumChatFormatting.GREEN, "/ds accept " + id, "Click to accept the duel"))
                .appendSibling(new ChatComponentText("   "))
                .appendSibling(button("[DECLINE]", EnumChatFormatting.RED, "/ds decline " + id, "Click to decline")));
        chat(new ChatComponentText(line));

        if (mc.ingameGUI != null) {
            mc.ingameGUI.displayTitle(null, null, 5, 60, 15);
            mc.ingameGUI.displayTitle(null, EnumChatFormatting.YELLOW + "Click [ACCEPT] in chat", -1, -1, -1);
            mc.ingameGUI.displayTitle(EnumChatFormatting.AQUA + from + EnumChatFormatting.GOLD + " wants to " + mode + " duel!", null, -1, -1, -1);
        }
        sound("random.orb");
    }

    @Override
    public void matched(String opponent, String server) {
        chat(prefix().appendSibling(colored("Matched with " + opponent + " on " + server + "!", EnumChatFormatting.GREEN)));
        sound("random.levelup");
    }

    @Override
    public void log(String text) {
        DuelSync.LOG.info(text);
        DebugLog.write(text);
    }

    @Override
    public void armLeave(int seq, long atMillis, String command, boolean toLobby) {
        LeaveTimer.arm(seq, atMillis, command, toLobby);
    }

    @Override
    public void setLook(String lookCode) {
        HandshakeMove.setLook(lookCode);
    }

    @Override
    public void setPartnerLook(String lookCode) {
        LookSignal.setPartner(lookCode);
    }

    @Override
    public void disarmLeave() {
        LeaveTimer.disarm();
    }

    @Override
    public boolean disconnect() {
        DebugLog.write("Disconnecting (to reconnect)");
        ServerData server = mc.getCurrentServerData();
        if (server == null || mc.theWorld == null) return false;
        lastServer = server;
        DuelSync.LOG.info("Disconnecting from {} to reconnect", server.serverIP);
        mc.theWorld.sendQuittingDisconnectingPacket();
        mc.loadWorld((WorldClient) null);
        mc.displayGuiScreen(new GuiMultiplayer(new GuiMainMenu()));
        return true;
    }

    @Override
    public void reconnect() {
        if (lastServer == null) return;
        if (mc.theWorld != null) return; // already back on a server
        DuelSync.LOG.info("Reconnecting to {}", lastServer.serverIP);
        mc.displayGuiScreen(new GuiConnecting(new GuiMultiplayer(new GuiMainMenu()), mc, lastServer));
    }

    // ------------------------------------------------------------------

    private void chat(IChatComponent c) {
        DebugLog.write("chat: " + c.getUnformattedText());
        if (mc.thePlayer != null) mc.thePlayer.addChatMessage(c);
        else DuelSync.LOG.info(c.getUnformattedText());
    }

    private void sound(String name) {
        if (!DuelSync.config.sounds) return;
        mc.getSoundHandler().playSound(PositionedSoundRecord.create(new ResourceLocation(name), 1.0F));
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
}
