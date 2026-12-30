package com.referralplugin;

import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.Statistic;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.regex.Pattern;

public final class RefCommand implements CommandExecutor, TabCompleter {

    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    private static final List<String> SUBCOMMANDS = List.of("list", "help");

    private final ReferralPlugin plugin;
    private final ReferralDatabase database;
    private final Set<UUID> inFlightClaims = ConcurrentHashMap.newKeySet();

    public RefCommand(ReferralPlugin plugin, ReferralDatabase database) {
        this.plugin = plugin;
        this.database = database;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        PluginConfig cfg = this.plugin.getPluginConfig();
        if (!(sender instanceof Player player)) {
            this.plugin.sendMessage(sender, cfg.msgErrorPlayerOnly());
            return true;
        }

        if (args.length == 0) {
            handleInfo(player, cfg);
            return true;
        }

        String firstArg = args[0].trim();
        String lower = firstArg.toLowerCase(Locale.ROOT);
        if (lower.equals("help")) {
            this.plugin.sendMessage(player, cfg.msgHelpPlayer());
            return true;
        }
        if (lower.equals("list")) {
            handleList(player, cfg);
            return true;
        }

        handleClaim(player, firstArg, cfg);
        return true;
    }

    private void handleInfo(Player player, PluginConfig cfg) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        String ip = ReferralPlugin.extractIp(player);
        long firstPlayed = player.getFirstPlayed();

        this.database.getOverviewByUuid(uuid, name, ip, firstPlayed, cfg).whenComplete((overview, ex) ->
            this.plugin.runOnMain(() -> {
                if (!player.isOnline()) {
                    return;
                }
                if (ex != null || overview == null) {
                    if (ex != null) {
                        this.plugin.getLogger().log(Level.WARNING, "Gagal mengambil info referral untuk " + name, ex);
                    }
                    this.plugin.sendMessage(player, cfg.msgErrorGeneric());
                    return;
                }

                String code = overview.profile().code();
                this.plugin.sendMessage(
                    player,
                    cfg.msgInfoSelf(),
                    this.plugin.copyCodeResolver(code),
                    Placeholder.unparsed("code", code),
                    Placeholder.unparsed("total", String.valueOf(overview.totalReferrals()))
                );

                if (overview.profile().referredByUuid() != null) {
                    this.plugin.sendMessage(
                        player,
                        cfg.msgInfoReferredBy(),
                        Placeholder.unparsed("inviter", overview.referredByName() != null ? overview.referredByName() : "-")
                    );
                } else if (cfg.claimWindowHours() <= 0.0) {
                    this.plugin.sendMessage(player, cfg.msgInfoNotReferredUnlimited());
                } else {
                    long elapsedMs = System.currentTimeMillis() - overview.profile().firstJoinMs();
                    long remainingMs = cfg.claimWindowMillis() - elapsedMs;
                    if (remainingMs > 0L) {
                        this.plugin.sendMessage(
                            player,
                            cfg.msgInfoNotReferredOpen(),
                            Placeholder.unparsed("remaining", ReferralPlugin.formatDuration(remainingMs / 1000L))
                        );
                    } else {
                        this.plugin.sendMessage(player, cfg.msgInfoNotReferredExpired());
                    }
                }
            })
        );
    }

    private void handleList(Player player, PluginConfig cfg) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        String ip = ReferralPlugin.extractIp(player);
        long firstPlayed = player.getFirstPlayed();

        this.database.getOverviewByUuid(uuid, name, ip, firstPlayed, cfg).whenComplete((overview, ex) ->
            this.plugin.runOnMain(() -> {
                if (!player.isOnline()) {
                    return;
                }
                if (ex != null || overview == null) {
                    if (ex != null) {
                        this.plugin.getLogger().log(Level.WARNING, "Gagal mengambil daftar undangan untuk " + name, ex);
                    }
                    this.plugin.sendMessage(player, cfg.msgErrorGeneric());
                    return;
                }

                if (overview.invited().isEmpty()) {
                    this.plugin.sendMessage(player, cfg.msgListEmpty());
                    return;
                }

                this.plugin.sendMessage(
                    player,
                    cfg.msgListHeader(),
                    Placeholder.unparsed("total", String.valueOf(overview.totalReferrals()))
                );
                for (ReferralDatabase.InvitedEntry entry : overview.invited()) {
                    this.plugin.sendMessage(
                        player,
                        cfg.msgListEntry(),
                        Placeholder.unparsed("invitee", entry.username()),
                        Placeholder.unparsed("date", ReferralPlugin.formatTimestamp(entry.referredAtMs()))
                    );
                }
                if (overview.totalReferrals() > overview.invited().size()) {
                    this.plugin.sendMessage(player, cfg.msgListFooter());
                }
            })
        );
    }

    private void handleClaim(Player player, String rawCode, PluginConfig cfg) {
        if (!CODE_PATTERN.matcher(rawCode).matches()) {
            this.plugin.sendMessage(player, cfg.msgErrorInvalidCode());
            return;
        }

        long requiredSeconds = cfg.minPlaytimeSeconds();
        if (requiredSeconds > 0L) {
            long playedSeconds = player.getStatistic(Statistic.PLAY_ONE_MINUTE) / 20L;
            if (playedSeconds < requiredSeconds) {
                long remaining = requiredSeconds - playedSeconds;
                this.plugin.sendMessage(
                    player,
                    cfg.msgErrorNeedPlaytime(),
                    Placeholder.unparsed("required", ReferralPlugin.formatDuration(requiredSeconds)),
                    Placeholder.unparsed("remaining", ReferralPlugin.formatDuration(remaining))
                );
                return;
            }
        }

        UUID inviteeUuid = player.getUniqueId();
        if (!this.inFlightClaims.add(inviteeUuid)) {
            this.plugin.sendMessage(player, cfg.msgErrorClaimInProgress());
            return;
        }

        String inviteeName = player.getName();
        String inviteeIp = ReferralPlugin.extractIp(player);
        long firstPlayed = player.getFirstPlayed();

        this.database.attemptClaim(inviteeUuid, inviteeName, inviteeIp, firstPlayed, rawCode, cfg).whenComplete((result, ex) ->
            this.plugin.runOnMain(() -> {
                try {
                    if (ex != null || result == null) {
                        if (ex != null) {
                            this.plugin.getLogger().log(Level.WARNING, "Error saat klaim referral oleh " + inviteeName, ex);
                        }
                        if (player.isOnline()) {
                            this.plugin.sendMessage(player, cfg.msgErrorGeneric());
                        }
                        return;
                    }

                    if (result.status() != ReferralDatabase.ClaimStatus.SUCCESS) {
                        if (player.isOnline()) {
                            sendClaimError(player, cfg, rawCode.toUpperCase(Locale.ROOT), result.status());
                        }
                        return;
                    }

                    handleClaimSuccess(player, inviteeName, result, cfg);
                } finally {
                    this.inFlightClaims.remove(inviteeUuid);
                }
            })
        );
    }

    private void sendClaimError(Player player, PluginConfig cfg, String code, ReferralDatabase.ClaimStatus status) {
        switch (status) {
            case CODE_NOT_FOUND -> this.plugin.sendMessage(player, cfg.msgErrorCodeNotFound(), Placeholder.unparsed("code", code));
            case SELF_REFERRAL -> this.plugin.sendMessage(player, cfg.msgErrorSelfReferral());
            case ALREADY_CLAIMED -> this.plugin.sendMessage(player, cfg.msgErrorAlreadyClaimed());
            case CLAIM_WINDOW_EXPIRED -> this.plugin.sendMessage(
                player,
                cfg.msgErrorWindowExpired(),
                Placeholder.unparsed("limit", ReferralPlugin.formatDuration(cfg.claimWindowMillis() / 1000L))
            );
            case SAME_IP -> this.plugin.sendMessage(player, cfg.msgErrorSameIp());
            case DUPLICATE_INVITEE_IP -> this.plugin.sendMessage(player, cfg.msgErrorDuplicateInviteeIp());
            case MUTUAL_REFERRAL -> this.plugin.sendMessage(player, cfg.msgErrorMutualReferral());
            case INVITER_MAX_REACHED -> this.plugin.sendMessage(
                player,
                cfg.msgErrorInviterMax(),
                Placeholder.unparsed("limit", String.valueOf(cfg.maxReferralsPerPlayer()))
            );
            case UNKNOWN_IP -> this.plugin.sendMessage(player, cfg.msgErrorUnknownIp());
            default -> this.plugin.sendMessage(player, cfg.msgErrorGeneric());
        }
    }

    private void handleClaimSuccess(Player invitee, String inviteeName, ReferralDatabase.ClaimResult result, PluginConfig cfg) {
        String inviterName = result.inviterName();
        String code = result.code();
        int total = result.inviterTotalReferrals();

        // Hadiah player baru langsung dieksekusi karena sedang online saat klaim.
        List<String> inviteeCmds = new ArrayList<>();
        for (String rawCmd : cfg.inviteeCommands()) {
            inviteeCmds.add(this.plugin.prepareInviteeCommand(rawCmd, inviterName, inviteeName, code, total));
        }
        this.plugin.executeConsoleCommands(inviteeCmds, inviterName);

        if (invitee.isOnline()) {
            this.plugin.sendMessage(
                invitee,
                cfg.msgClaimSuccessInvitee(),
                Placeholder.unparsed("code", code),
                Placeholder.unparsed("inviter", inviterName),
                Placeholder.unparsed("total", String.valueOf(total))
            );
        }

        // Hadiah player lama: kirim langsung jika online, atau masukkan ke antrean offline.
        List<String> deferredInviterCmds = new ArrayList<>();
        for (String rawCmd : cfg.inviterCommands()) {
            deferredInviterCmds.add(this.plugin.prepareDeferredInviterCommand(rawCmd, inviteeName, code, total));
        }

        Player inviterOnline = Bukkit.getPlayer(result.inviterUuid());
        if (inviterOnline != null && inviterOnline.isOnline()) {
            this.plugin.executeConsoleCommands(deferredInviterCmds, inviterOnline.getName());
            this.plugin.sendMessage(
                inviterOnline,
                cfg.msgInviterRewardOnline(),
                Placeholder.unparsed("invitee", inviteeName),
                Placeholder.unparsed("code", code),
                Placeholder.unparsed("total", String.valueOf(total))
            );
        } else if (cfg.queueOfflineInviter() && (!deferredInviterCmds.isEmpty() || !cfg.msgInviterRewardOfflineClaimed().isBlank())) {
            this.database.queuePendingReward(result.inviterUuid(), inviteeName, code, total, deferredInviterCmds)
                .exceptionally(ex -> {
                    this.plugin.getLogger().log(Level.SEVERE, "Gagal menyimpan reward offline untuk " + inviterName, ex);
                    return null;
                });
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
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
        return List.of();
    }
}