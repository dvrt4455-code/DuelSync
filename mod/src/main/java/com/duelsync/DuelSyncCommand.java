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
    private static final List<String> SUBCOMMANDS = Arrays.asList("challenge", "accept", "decline", "cancel", "status", "ping");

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
        return "/ds <challenge <player> | accept [player] | decline [player] | cancel | status>";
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
            case "c":
                if (arg == null) {
                    out.error("Usage: /ds challenge <player>");
                } else {
                    m.challenge(arg);
                }
                break;
            case "accept":
            case "a":
                m.accept(arg);
                break;
            case "decline":
            case "d":
                m.decline(arg);
                break;
            case "cancel":
                m.cancel();
                break;
            case "status":
                for (String line : m.status()) out.info(line);
                out.note("You: " + DuelSync.playerName + " | relays connected: " + DuelSync.connectedRelays() + "/"
                        + DuelSync.relays.size() + " | channel: " + DuelSync.config.channel + " | v" + DuelSync.VERSION);
                break;
            case "ping":
                if (arg == null) out.error("Usage: /ds ping <player>");
                else m.ping(arg);
                break;
            default:
                help(out);
        }
    }

    private void help(McPlatform m) {
        m.info("/ds challenge <player> - challenge a player who has DuelSync");
        m.info("/ds accept [player] - accept an invite (latest if no name)");
        m.info("/ds decline [player] - decline an invite");
        m.info("/ds cancel - cancel your current duel");
        m.info("/ds status - relay connection and duel status");
        m.info("/ds ping <player> - check that a player's DuelSync can be reached");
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
        return null;
    }
}
