package com.referralplugin;

import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;

public final class RefAdminCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = List.of("info", "reset", "reload");

    private final ReferralPlugin plugin;
    private final ReferralDatabase database;

    public RefAdminCommand(ReferralPlugin plugin, ReferralDatabase database) {
        this.plugin = plugin;
        this.database = database;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        PluginConfig cfg = this.plugin.getPluginConfig();
        if (!sender.hasPermission("referral.admin")) {
            this.plugin.sendMessage(sender, cfg.msgErrorNoPermission());
            return true;
        }

        if (args.length == 0) {
            this.plugin.sendMessage(sender, cfg.msgHelpAdmin());
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "reload" -> {
                this.plugin.reloadPluginConfig();
                this.plugin.sendMessage(sender, this.plugin.getPluginConfig().msgAdminReloaded());
            }
            case "info" -> {
                if (args.length < 2) {
                    this.plugin.sendMessage(sender, cfg.msgHelpAdmin());
                    return true;
                }
                handleInfo(sender, args[1], cfg);
            }
            case "reset" -> {
                if (args.length < 2) {
                    this.plugin.sendMessage(sender, cfg.msgHelpAdmin());
                    return true;
                }
                handleReset(sender, args[1], cfg);
            }
            default -> this.plugin.sendMessage(sender, cfg.msgHelpAdmin());
        }
        return true;
    }

    private void handleInfo(CommandSender sender, String target, PluginConfig cfg) {
        this.database.getOverviewByIdentifier(target).whenComplete((overview, ex) ->
            this.plugin.runOnMain(() -> {
                if (ex != null) {
                    this.plugin.getLogger().log(Level.WARNING, "Gagal membaca info admin untuk " + target, ex);
                    this.plugin.sendMessage(sender, cfg.msgErrorGeneric());
                    return;
                }
                if (overview == null) {
                    this.plugin.sendMessage(sender, cfg.msgAdminPlayerNotFound(), Placeholder.unparsed("target", target));
                    return;
                }

                ReferralDatabase.PlayerProfile profile = overview.profile();
                this.plugin.sendMessage(
                    sender,
                    cfg.msgAdminInfo(),
                    Placeholder.unparsed("target", profile.username()),
                    Placeholder.unparsed("uuid", profile.uuid().toString()),
                    Placeholder.unparsed("code", profile.code()),
                    Placeholder.unparsed("first_join", ReferralPlugin.formatTimestamp(profile.firstJoinMs())),
                    Placeholder.unparsed("ip", profile.lastIp() != null ? profile.lastIp() : "-"),
                    Placeholder.unparsed("referred_by", overview.referredByName() != null ? overview.referredByName() : "-"),
                    Placeholder.unparsed("total", String.valueOf(overview.totalReferrals()))
                );
            })
        );
    }

    private void handleReset(CommandSender sender, String target, PluginConfig cfg) {
        this.database.resetReferral(target).whenComplete((result, ex) ->
            this.plugin.runOnMain(() -> {
                if (ex != null || result == null) {
                    if (ex != null) {
                        this.plugin.getLogger().log(Level.WARNING, "Gagal reset referral untuk " + target, ex);
                    }
                    this.plugin.sendMessage(sender, cfg.msgErrorGeneric());
                    return;
                }
                switch (result.status()) {
                    case NOT_FOUND -> this.plugin.sendMessage(
                        sender,
                        cfg.msgAdminPlayerNotFound(),
                        Placeholder.unparsed("target", target)
                    );
                    case NOT_REFERRED -> this.plugin.sendMessage(
                        sender,
                        cfg.msgAdminResetNothing(),
                        Placeholder.unparsed("target", result.targetName())
                    );
                    case SUCCESS -> this.plugin.sendMessage(
                        sender,
                        cfg.msgAdminResetSuccess(),
                        Placeholder.unparsed("target", result.targetName())
                    );
                }
            })
        );
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("referral.admin")) {
            return List.of();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> suggestions = new ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                if (sub.startsWith(prefix)) {
                    suggestions.add(sub);
                }
            }
            return suggestions;
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("info") || args[0].equalsIgnoreCase("reset"))) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> names = new ArrayList<>();
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (online.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    names.add(online.getName());
                }
            }
            return names;
        }
        return List.of();
    }
}