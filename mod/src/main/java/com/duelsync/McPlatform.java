package com.duelsync;

import com.duelsync.core.DuelCore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.PositionedSoundRecord;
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
        chat(prefix()
                .appendSibling(colored(from + " challenged you to a duel! ", EnumChatFormatting.YELLOW))
                .appendSibling(button("[ACCEPT]", EnumChatFormatting.GREEN, "/ds accept " + id, "Click to accept"))
                .appendSibling(new ChatComponentText(" "))
                .appendSibling(button("[DECLINE]", EnumChatFormatting.RED, "/ds decline " + id, "Click to decline")));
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
