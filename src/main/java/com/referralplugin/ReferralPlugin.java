package com.referralplugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;

public final class ReferralPlugin extends JavaPlugin {

    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm");

    private volatile PluginConfig pluginConfig;
    private ReferralDatabase database;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadPluginConfig();

        try {
            this.database = new ReferralDatabase(getDataFolder().toPath().resolve("referrals.db"), getLogger());
        } catch (ClassNotFoundException | SQLException ex) {
            getLogger().log(Level.SEVERE, "Gagal menginisialisasi database SQLite. Plugin dinonaktifkan.", ex);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getServer().getPluginManager().registerEvents(new PlayerListener(this, this.database), this);

        RefCommand refCommand = new RefCommand(this, this.database);
        PluginCommand ref = getCommand("ref");
        if (ref != null) {
            ref.setExecutor(refCommand);
            ref.setTabCompleter(refCommand);
        } else {
            getLogger().severe("Command 'ref' tidak ditemukan di plugin.yml!");
        }

        RefAdminCommand adminCommand = new RefAdminCommand(this, this.database);
        PluginCommand refAdmin = getCommand("refadmin");
        if (refAdmin != null) {
            refAdmin.setExecutor(adminCommand);
            refAdmin.setTabCompleter(adminCommand);
        } else {
            getLogger().severe("Command 'refadmin' tidak ditemukan di plugin.yml!");
        }

        // Daftarkan player yang sudah online jika plugin dimuat ulang saat server berjalan.
        PluginConfig cfg = this.pluginConfig;
        for (Player online : getServer().getOnlinePlayers()) {
            this.database.upsertPlayer(
                online.getUniqueId(),
                online.getName(),
                extractIp(online),
                online.getFirstPlayed(),
                cfg
            );
        }

        getLogger().info("ReferralPlugin aktif dengan penyimpanan SQLite.");
    }

    @Override
    public void onDisable() {
        getServer().getScheduler().cancelTasks(this);
        if (this.database != null) {
            this.database.close();
            this.database = null;
        }
    }

    public PluginConfig getPluginConfig() {
        return this.pluginConfig;
    }

    public void reloadPluginConfig() {
        reloadConfig();
        this.pluginConfig = PluginConfig.load(getConfig());
    }

    public void runOnMain(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else if (isEnabled()) {
            getServer().getScheduler().runTask(this, task);
        }
    }

    public void sendMessage(CommandSender sender, String template, TagResolver... resolvers) {
        if (template == null || template.isBlank()) {
            return;
        }
        PluginConfig cfg = this.pluginConfig;
        TagResolver combined = TagResolver.builder()
            .resolver(Placeholder.parsed("prefix", cfg.msgPrefix()))
            .resolvers(resolvers)
            .build();
        sender.sendMessage(MINI.deserialize(template, combined));
    }

    public TagResolver copyCodeResolver(String code) {
        Component hover = MINI.deserialize(this.pluginConfig.msgCopyHover());
        return Placeholder.styling(
            "copy_code",
            ClickEvent.copyToClipboard(code),
            HoverEvent.showText(hover)
        );
    }

    public String prepareInviteeCommand(String rawCommand, String inviterName, String inviteeName, String code, int totalReferrals) {
        return rawCommand
            .replace("%inviter%", sanitizeCmdArg(inviterName))
            .replace("%invitee%", sanitizeCmdArg(inviteeName))
            .replace("%code%", sanitizeCmdArg(code))
            .replace("%total_referrals%", String.valueOf(totalReferrals));
    }

    public String prepareDeferredInviterCommand(String rawCommand, String inviteeName, String code, int totalReferrals) {
        // Biarkan %inviter% tetap utuh agar disubstitusi dengan username terbaru saat pengundang login.
        return rawCommand
            .replace("%invitee%", sanitizeCmdArg(inviteeName))
            .replace("%code%", sanitizeCmdArg(code))
            .replace("%total_referrals%", String.valueOf(totalReferrals));
    }

    public void executeConsoleCommands(List<String> commands, String inviterName) {
        if (commands == null || commands.isEmpty()) {
            return;
        }
        String safeInviter = sanitizeCmdArg(inviterName);
        for (String raw : commands) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String resolved = raw.replace("%inviter%", safeInviter).trim();
            if (resolved.startsWith("/")) {
                resolved = resolved.substring(1);
            }
            if (resolved.isBlank()) {
                continue;
            }
            try {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), resolved);
            } catch (Exception ex) {
                getLogger().log(Level.WARNING, "Gagal menjalankan reward command: " + resolved, ex);
            }
        }
    }

    private static String sanitizeCmdArg(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r", "").replace("\n", "");
    }

    public static String extractIp(Player player) {
        InetSocketAddress socketAddress = player.getAddress();
        if (socketAddress == null) {
            return null;
        }
        InetAddress inet = socketAddress.getAddress();
        if (inet == null) {
            return null;
        }
        String host = inet.getHostAddress();
        if (host == null || host.isBlank()) {
            return null;
        }
        int zoneIndex = host.indexOf('%');
        if (zoneIndex >= 0) {
            host = host.substring(0, zoneIndex);
        }
        return host.toLowerCase(Locale.ROOT);
    }

    public static String formatDuration(long totalSeconds) {
        long clamped = Math.max(0L, totalSeconds);
        long hours = clamped / 3600L;
        long minutes = (clamped % 3600L) / 60L;
        long seconds = clamped % 60L;

        StringBuilder sb = new StringBuilder();
        if (hours > 0) {
            sb.append(hours).append(" jam");
        }
        if (minutes > 0) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(minutes).append(" menit");
        }
        if (seconds > 0 && hours == 0) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(seconds).append(" detik");
        }
        if (sb.isEmpty()) {
            return "0 detik";
        }
        return sb.toString();
    }

    public static String formatTimestamp(long epochMs) {
        return Instant.ofEpochMilli(epochMs)
            .atZone(ZoneId.systemDefault())
            .format(DATE_FORMAT);
    }
}