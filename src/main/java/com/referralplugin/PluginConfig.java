package com.referralplugin;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public record PluginConfig(
    String codePrefix,
    int codeLength,
    String codeAlphabet,
    double minPlaytimeMinutes,
    double claimWindowHours,
    boolean blockSameIp,
    boolean blockDuplicateInviteeIp,
    boolean blockMutualReferral,
    int maxReferralsPerPlayer,
    boolean queueOfflineInviter,
    int offlineRewardDelaySeconds,
    List<String> inviterCommands,
    List<String> inviteeCommands,
    String msgPrefix,
    String msgCopyHover,
    String msgInfoSelf,
    String msgInfoReferredBy,
    String msgInfoNotReferredOpen,
    String msgInfoNotReferredUnlimited,
    String msgInfoNotReferredExpired,
    String msgListHeader,
    String msgListEntry,
    String msgListEmpty,
    String msgListFooter,
    String msgHelpPlayer,
    String msgHelpAdmin,
    String msgClaimSuccessInvitee,
    String msgInviterRewardOnline,
    String msgInviterRewardOfflineClaimed,
    String msgErrorPlayerOnly,
    String msgErrorNoPermission,
    String msgErrorInvalidCode,
    String msgErrorCodeNotFound,
    String msgErrorSelfReferral,
    String msgErrorAlreadyClaimed,
    String msgErrorClaimInProgress,
    String msgErrorNeedPlaytime,
    String msgErrorWindowExpired,
    String msgErrorSameIp,
    String msgErrorDuplicateInviteeIp,
    String msgErrorMutualReferral,
    String msgErrorInviterMax,
    String msgErrorUnknownIp,
    String msgErrorGeneric,
    String msgAdminReloaded,
    String msgAdminPlayerNotFound,
    String msgAdminResetSuccess,
    String msgAdminResetNothing,
    String msgAdminInfo
) {
    private static final String DEFAULT_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    public long minPlaytimeSeconds() {
        if (this.minPlaytimeMinutes <= 0.0) {
            return 0L;
        }
        return Math.round(this.minPlaytimeMinutes * 60.0);
    }

    public long claimWindowMillis() {
        if (this.claimWindowHours <= 0.0) {
            return 0L;
        }
        return Math.round(this.claimWindowHours * 3_600_000.0);
    }

    public static PluginConfig load(FileConfiguration cfg) {
        String rawPrefix = cfg.getString("code.prefix", "");
        String sanitizedPrefix = sanitizePrefix(rawPrefix);

        int codeLength = Math.clamp(cfg.getInt("code.length", 8), 4, 24);
        String alphabet = sanitizeAlphabet(cfg.getString("code.alphabet", DEFAULT_ALPHABET));

        double minPlaytimeMinutes = Math.max(0.0, cfg.getDouble("rules.min-playtime-minutes", 10.0));
        double claimWindowHours = Math.max(0.0, cfg.getDouble("rules.claim-window-hours", 24.0));
        boolean blockSameIp = cfg.getBoolean("rules.block-same-ip", true);
        boolean blockDuplicateInviteeIp = cfg.getBoolean("rules.block-duplicate-invitee-ip", true);
        boolean blockMutualReferral = cfg.getBoolean("rules.block-mutual-referral", true);
        int maxReferrals = Math.max(0, cfg.getInt("rules.max-referrals-per-player", 0));

        boolean queueOffline = cfg.getBoolean("rewards.queue-offline-inviter", true);
        int offlineDelay = Math.max(1, cfg.getInt("rewards.offline-reward-delay-seconds", 2));
        List<String> inviterCommands = cleanCommandList(cfg.getStringList("rewards.inviter"));
        List<String> inviteeCommands = cleanCommandList(cfg.getStringList("rewards.invitee"));

        return new PluginConfig(
            sanitizedPrefix,
            codeLength,
            alphabet,
            minPlaytimeMinutes,
            claimWindowHours,
            blockSameIp,
            blockDuplicateInviteeIp,
            blockMutualReferral,
            maxReferrals,
            queueOffline,
            offlineDelay,
            inviterCommands,
            inviteeCommands,
            str(cfg, "messages.prefix", "<dark_gray>[<gold>Referral</gold>]</dark_gray> "),
            str(cfg, "messages.copy-hover", "<yellow>Klik untuk menyalin kode referral</yellow>"),
            str(cfg, "messages.info-self", "<prefix><gray>Kode referral kamu:</gray> <copy_code><gold><bold><code></bold></gold></copy_code>\n<prefix><gray>Total undangan:</gray> <green><total></green>"),
            str(cfg, "messages.info-referred-by", "<prefix><gray>Sudah memakai kode dari:</gray> <aqua><inviter></aqua>"),
            str(cfg, "messages.info-not-referred-open", "<prefix><gray>Belum klaim? Pakai</gray> <yellow>/ref <kode></yellow> <gray>(sisa: <white><remaining></white>).</gray>"),
            str(cfg, "messages.info-not-referred-unlimited", "<prefix><gray>Belum klaim? Pakai</gray> <yellow>/ref <kode></yellow>."),
            str(cfg, "messages.info-not-referred-expired", "<prefix><red>Batas waktu klaim sudah habis.</red>"),
            str(cfg, "messages.list-header", "<prefix><gray>Daftar undangan (<green><total></green>):</gray>"),
            str(cfg, "messages.list-entry", "<dark_gray>-</dark_gray> <white><invitee></white> <dark_gray>(<date>)</dark_gray>"),
            str(cfg, "messages.list-empty", "<prefix><gray>Belum ada player yang memakai kode kamu.</gray>"),
            str(cfg, "messages.list-footer", "<dark_gray>Menampilkan maksimal 25 undangan terbaru.</dark_gray>"),
            str(cfg, "messages.help-player", "<prefix><yellow>/ref</yellow> | <yellow>/ref <kode></yellow> | <yellow>/ref list</yellow>"),
            str(cfg, "messages.help-admin", "<prefix><yellow>/refadmin info <player></yellow> | <yellow>reset <player></yellow> | <yellow>reload</yellow>"),
            str(cfg, "messages.claim-success-invitee", "<prefix><green>Berhasil klaim kode</green> <gold><code></gold> <gray>milik</gray> <aqua><inviter></aqua><gray>.</gray>"),
            str(cfg, "messages.inviter-reward-online", "<prefix><aqua><invitee></aqua> <gray>memakai kode kamu! Total: <green><total></green></gray>"),
            str(cfg, "messages.inviter-reward-offline-claimed", "<prefix><aqua><invitee></aqua> <gray>memakai kode kamu saat offline! Total: <green><total></green></gray>"),
            str(cfg, "messages.error-player-only", "<prefix><red>Khusus player di dalam game.</red>"),
            str(cfg, "messages.error-no-permission", "<prefix><red>Tidak ada izin.</red>"),
            str(cfg, "messages.error-invalid-code", "<prefix><red>Format kode tidak valid.</red>"),
            str(cfg, "messages.error-code-not-found", "<prefix><red>Kode <gold><code></gold> tidak ditemukan.</red>"),
            str(cfg, "messages.error-self-referral", "<prefix><red>Tidak bisa memakai kode sendiri.</red>"),
            str(cfg, "messages.error-already-claimed", "<prefix><red>Kamu sudah pernah klaim kode referral.</red>"),
            str(cfg, "messages.error-claim-in-progress", "<prefix><yellow>Klaim sedang diproses.</yellow>"),
            str(cfg, "messages.error-need-playtime", "<prefix><red>Minimal main <yellow><required></yellow>. Kurang <white><remaining></white>.</red>"),
            str(cfg, "messages.error-window-expired", "<prefix><red>Batas waktu klaim (<yellow><limit></yellow>) sudah habis.</red>"),
            str(cfg, "messages.error-same-ip", "<prefix><red>IP kamu sama dengan pemilik kode.</red>"),
            str(cfg, "messages.error-duplicate-invitee-ip", "<prefix><red>Kode ini sudah diklaim dari jaringan IP yang sama.</red>"),
            str(cfg, "messages.error-mutual-referral", "<prefix><red>Tidak bisa saling tukar kode referral.</red>"),
            str(cfg, "messages.error-inviter-max", "<prefix><red>Batas undangan pemilik kode tercapai (<yellow><limit></yellow>).</red>"),
            str(cfg, "messages.error-unknown-ip", "<prefix><red>IP tidak dapat diverifikasi.</red>"),
            str(cfg, "messages.error-generic", "<prefix><red>Terjadi kesalahan database.</red>"),
            str(cfg, "messages.admin-reloaded", "<prefix><green>Config dimuat ulang.</green>"),
            str(cfg, "messages.admin-player-not-found", "<prefix><red>Player <white><target></white> tidak ditemukan.</red>"),
            str(cfg, "messages.admin-reset-success", "<prefix><green>Klaim referral <white><target></white> direset.</green>"),
            str(cfg, "messages.admin-reset-nothing", "<prefix><yellow><white><target></white> belum pernah klaim.</yellow>"),
            str(cfg, "messages.admin-info", "<prefix><yellow>Info <white><target></white>:</yellow> <gold><code></gold> (<green><total></green>)")
        );
    }

    private static String str(FileConfiguration cfg, String path, String fallback) {
        String value = cfg.getString(path);
        return value != null ? value : fallback;
    }

    private static String sanitizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < upper.length() && sb.length() < 8; i++) {
            char c = upper.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String sanitizeAlphabet(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_ALPHABET;
        }
        Set<Character> unique = new LinkedHashSet<>();
        String upper = raw.toUpperCase(Locale.ROOT);
        for (int i = 0; i < upper.length(); i++) {
            char c = upper.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                unique.add(c);
            }
        }
        if (unique.size() < 4) {
            return DEFAULT_ALPHABET;
        }
        StringBuilder sb = new StringBuilder(unique.size());
        for (char c : unique) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static List<String> cleanCommandList(List<String> raw) {
        List<String> cleaned = new ArrayList<>();
        for (String cmd : raw) {
            if (cmd == null) {
                continue;
            }
            String trimmed = cmd.trim();
            if (trimmed.startsWith("/")) {
                trimmed = trimmed.substring(1).trim();
            }
            if (!trimmed.isEmpty()) {
                cleaned.add(trimmed);
            }
        }
        return List.copyOf(cleaned);
    }
}