package com.referralplugin;

import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

public final class PlayerListener implements Listener {

    private final ReferralPlugin plugin;
    private final ReferralDatabase database;

    public PlayerListener(ReferralPlugin plugin, ReferralDatabase database) {
        this.plugin = plugin;
        this.database = database;
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        String ip = ReferralPlugin.extractIp(player);
        long firstPlayed = player.getFirstPlayed();
        PluginConfig cfg = this.plugin.getPluginConfig();

        this.database.upsertPlayer(uuid, name, ip, firstPlayed, cfg).whenComplete((profile, ex) -> {
            if (ex != null) {
                this.plugin.getLogger().log(Level.WARNING, "Gagal menyimpan profil referral untuk " + name, ex);
                return;
            }
            if (!cfg.queueOfflineInviter()) {
                return;
            }
            long delayTicks = Math.max(1L, cfg.offlineRewardDelaySeconds()) * 20L;
            this.plugin.runOnMain(() -> {
                if (!this.plugin.isEnabled()) {
                    return;
                }
                Bukkit.getScheduler().runTaskLater(this.plugin, () -> deliverOfflineRewards(uuid), delayTicks);
            });
        });
    }

    private void deliverOfflineRewards(UUID uuid) {
        Player online = Bukkit.getPlayer(uuid);
        if (online == null || !online.isOnline()) {
            return;
        }

        this.database.claimPendingRewards(uuid).whenComplete((batches, ex) -> {
            if (ex != null) {
                this.plugin.getLogger().log(Level.WARNING, "Gagal memuat reward referral offline untuk " + uuid, ex);
                return;
            }
            if (batches == null || batches.isEmpty()) {
                return;
            }

            this.plugin.runOnMain(() -> {
                Player target = Bukkit.getPlayer(uuid);
                if (target == null || !target.isOnline()) {
                    this.database.requeuePendingRewards(uuid, batches).exceptionally(requeueEx -> {
                        this.plugin.getLogger().log(Level.SEVERE, "Gagal mengembalikan reward offline ke antrean untuk " + uuid, requeueEx);
                        return null;
                    });
                    return;
                }

                PluginConfig cfg = this.plugin.getPluginConfig();
                for (ReferralDatabase.PendingRewardBatch batch : batches) {
                    this.plugin.executeConsoleCommands(batch.commands(), target.getName());
                    this.plugin.sendMessage(
                        target,
                        cfg.msgInviterRewardOfflineClaimed(),
                        Placeholder.unparsed("invitee", batch.inviteeName()),
                        Placeholder.unparsed("code", batch.code()),
                        Placeholder.unparsed("total", String.valueOf(batch.totalReferrals()))
                    );
                }
            });
        });
    }
}