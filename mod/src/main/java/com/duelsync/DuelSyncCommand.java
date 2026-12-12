package com.duelsync;

import com.duelsync.core.DuelCore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.client.network.NetworkPlayerInfo;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.util.BlockPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Client-side command: /duelsync (alias /ds). */
public class DuelSyncCommand extends CommandBase {
    private static final List<String> SUBCOMMANDS = Arrays.asList("challenge", "accept", "decline", "cancel", "stop", "status", "ping", "who", "debug", "log");

    @Override
    public String getCommandName() {
        return "duelsync";
    }

    @Override
    public List<String> getCommandAliases() {
        return Collections.singletonList("ds");
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/ds <challenge <player> [mode] [repeat] | accept [player] | decline [player] | cancel | status | ping <player> | who>";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return true;
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) throws CommandException {
        DuelCore m = DuelSync.core;
        McPlatform out = new McPlatform();
        if (args.length == 0) {
            help(out);
            return;
        }
        String sub = args[0].toLowerCase();
        String arg = args.length > 1 ? args[1] : null;
        switch (sub) {
            case "challenge":
            case "c": {
                if (arg == null) {
                    out.error("Usage: /ds challenge <player> [" + String.join("|", DuelSync.config.core.modes.keySet()) + "] [repeat]");
                    break;
                }
                String mode = DuelSync.config.core.defaultMode;
                boolean repeat = false;
                for (int i = 2; i < args.length; i++) {
                    String a = args[i].toLowerCase();
                    if (a.equals("repeat") || a.equals("r")) repeat = true;
                    else mode = a;
                }
                m.challenge(arg, mode, repeat);
                break;
            }
            case "accept":
            case "a":
                m.accept(arg);
                break;
            case "decline":
            case "d":
                m.decline(arg);
                break;
            case "cancel":
            case "stop":
                m.cancel();
                break;
            case "status":
                for (String line : m.status()) out.info(line);
                out.note("You: " + DuelSync.playerName + " | relays connected: " + DuelSync.connectedRelays() + "/"
                        + DuelSync.relays.size() + " | channel: " + DuelSync.config.channel + " | v" + DuelSync.VERSION);
                break;
            case "log": {
                java.io.File f = DebugLog.file();
                net.minecraft.util.ChatComponentText link = new net.minecraft.util.ChatComponentText("[open the log folder]");
                link.setChatStyle(new net.minecraft.util.ChatStyle()
                        .setColor(net.minecraft.util.EnumChatFormatting.AQUA).setUnderlined(true)
                        .setChatClickEvent(new net.minecraft.event.ClickEvent(
                                net.minecraft.event.ClickEvent.Action.OPEN_FILE, f.getParentFile().getAbsolutePath())));
                out.info("Debug log: " + f.getAbsolutePath() + " (send this file, plus the other player's, when something goes wrong)");
                if (Minecraft.getMinecraft().thePlayer != null) Minecraft.getMinecraft().thePlayer.addChatMessage(link);
                break;
            }
            case "debug":
                m.toggleDebug();
                break;
            case "who":
                who(out);
                break;
            case "ping":
                if (arg == null) out.error("Usage: /ds ping <player>");
                else m.ping(arg);
                break;
            default:
                help(out);
        }
    }

    /** Debug: every name the mod can see in the current game. */
    private void who(McPlatform out) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld == null) {
            out.error("Not in a game.");
            return;
        }
        List<String> world = new ArrayList<>();
        for (net.minecraft.entity.player.EntityPlayer p : mc.theWorld.playerEntities) {
            if (p != mc.thePlayer) world.add(p.getName() + (p.isSneaking() ? " (sneaking)" : ""));
        }
        out.info("Players loaded in your world: " + (world.isEmpty() ? "none" : String.join(", ", world)));
        List<String> teams = new ArrayList<>();
        for (net.minecraft.scoreboard.ScorePlayerTeam t : mc.theWorld.getScoreboard().getTeams()) {
            for (String member : t.getMembershipCollection()) {
                if (!member.equals(mc.thePlayer.getName())) teams.add(member);
            }
        }
        out.info("Scoreboard team members: " + (teams.isEmpty() ? "none" : String.join(", ", teams)));
        List<String> tab = new ArrayList<>();
        NetHandlerPlayClient net = mc.getNetHandler();
        if (net != null) {
            for (NetworkPlayerInfo info : net.getPlayerInfoMap()) tab.add(info.getGameProfile().getName());
        }
        out.info("Tab list: " + (tab.isEmpty() ? "none" : String.join(", ", tab.subList(0, Math.min(tab.size(), 30)))));
        String map = new McPlatform().currentMap();
        out.info("Map (from sidebar): " + (map == null ? "not found" : map));
    }

    private void help(McPlatform m) {
        m.info("/ds challenge <player> [" + String.join("|", DuelSync.config.core.modes.keySet())
                + "] [repeat] - challenge a player (repeat = keep playing rounds)");
        m.info("/ds accept [player] - accept an invite (latest if no name)");
        m.info("/ds decline [player] - decline an invite");
        m.info("/ds cancel (or stop) - cancel your duel / stop repeat mode");
        m.info("/ds status - relay connection and duel status");
        m.info("/ds ping <player> - check that a player's DuelSync can be reached");
        m.info("/ds who - show every player name the mod can see in your game");
        m.info("/ds debug - print every check in chat (to find delays)");
        m.info("/ds log - where the debug log file is (send it to get help)");
    }

    @Override
    public List<String> addTabCompletionOptions(ICommandSender sender, String[] args, BlockPos pos) {
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, SUBCOMMANDS);
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("challenge") || args[0].equalsIgnoreCase("c") || args[0].equalsIgnoreCase("ping"))) {
            List<String> names = new ArrayList<>();
            NetHandlerPlayClient net = Minecraft.getMinecraft().getNetHandler();
            if (net != null) {
                for (NetworkPlayerInfo info : net.getPlayerInfoMap()) {
                    names.add(info.getGameProfile().getName());
                }
            }
            return getListOfStringsMatchingLastWord(args, names);
        }
        if (args.length >= 3 && (args[0].equalsIgnoreCase("challenge") || args[0].equalsIgnoreCase("c"))) {
            List<String> opts = new ArrayList<>(DuelSync.config.core.modes.keySet());
            opts.add("repeat");
            return getListOfStringsMatchingLastWord(args, opts);
        }
        return null;
    }
}
