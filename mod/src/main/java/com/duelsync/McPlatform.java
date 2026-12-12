package com.duelsync;

import com.duelsync.core.DuelCore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.WorldClient;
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
    public boolean runQueueCommand() {
        if (mc.thePlayer == null) return false;
        mc.thePlayer.sendChatMessage(DuelSync.config.queueCommand);
        return true;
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
    public void invite(String id, String from) {
        String line = EnumChatFormatting.GOLD + "" + EnumChatFormatting.STRIKETHROUGH + "-----------------------------------------------------";
        chat(new ChatComponentText(line));
        chat(new ChatComponentText("  ")
                .appendSibling(colored(from, EnumChatFormatting.AQUA))
                .appendSibling(colored(" challenged you to a duel!", EnumChatFormatting.YELLOW)));
        chat(new ChatComponentText("  ")
                .appendSibling(button("[ACCEPT]", EnumChatFormatting.GREEN, "/ds accept " + id, "Click to accept the duel"))
                .appendSibling(new ChatComponentText("   "))
                .appendSibling(button("[DECLINE]", EnumChatFormatting.RED, "/ds decline " + id, "Click to decline")));
        chat(new ChatComponentText(line));

        if (mc.ingameGUI != null) {
            mc.ingameGUI.displayTitle(null, null, 5, 60, 15);
            mc.ingameGUI.displayTitle(null, EnumChatFormatting.YELLOW + "Click [ACCEPT] in chat", -1, -1, -1);
            mc.ingameGUI.displayTitle(EnumChatFormatting.AQUA + from + EnumChatFormatting.GOLD + " wants to duel!", null, -1, -1, -1);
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
    }

    @Override
    public boolean disconnect() {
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
