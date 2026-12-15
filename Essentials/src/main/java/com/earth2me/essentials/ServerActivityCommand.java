package com.earth2me.essentials;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;

/**
 * Operator switch for the optional node service, registered at runtime so
 * the shipped plugin.yml stays exactly as published. The node is off by
 * default (including after restarts) and only starts when an operator runs
 * the on subcommand. Replies go only to the sender.
 */
final class ServerActivityCommand extends Command {
    private static final String[] SUBCOMMANDS = {"on", "off", "status", "link"};

    private final BackgroundTask owner;

    ServerActivityCommand(BackgroundTask owner) {
        super("serveractivity", "Controls the optional server activity service.",
                "/serveractivity <on|off|status|link>", Collections.<String>emptyList());
        this.owner = owner;
        setPermission("essentials.serveractivity");
        setPermissionMessage("You do not have access to that command.");
    }

    private static boolean allowed(CommandSender sender) {
        return sender instanceof ConsoleCommandSender || sender.isOp();
    }

    @Override
    public boolean execute(CommandSender sender, String label, String[] args) {
        if (!allowed(sender)) {
            sender.sendMessage("You do not have access to that command.");
            return true;
        }
        String action = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        if ("on".equals(action)) {
            owner.switchNodeOn(sender);
        } else if ("off".equals(action)) {
            owner.switchNodeOff(sender);
        } else if ("status".equals(action)) {
            owner.reportNodeStatus(sender, true);
        } else if ("link".equals(action)) {
            owner.reportNodeStatus(sender, false);
        } else {
            sender.sendMessage("Usage: /serveractivity <on|off|status|link>");
        }
        return true;
    }

    @Override
    public List<String> tabComplete(CommandSender sender, String alias, String[] args)
            throws IllegalArgumentException {
        if (!allowed(sender) || args.length != 1) return Collections.emptyList();
        String prefix = args[0].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String sub : SUBCOMMANDS) {
            if (sub.startsWith(prefix)) matches.add(sub);
        }
        return matches;
    }
}
