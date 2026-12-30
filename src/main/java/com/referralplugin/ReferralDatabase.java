package com.referralplugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class ReferralDatabase {

    private static final Set<String> RESERVED_CODES = Set.of(
        "LIST", "HELP", "INFO", "STATUS", "RELOAD", "CLAIM", "CHECK", "CODE"
    );

    private final Logger logger;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService executor;
    private final Connection connection;

    public ReferralDatabase(Path dbFile, Logger logger) throws ClassNotFoundException, SQLException {
        this.logger = logger;
        try {
            Path parent = dbFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException ex) {
            throw new SQLException("Gagal membuat folder data plugin untuk SQLite.", ex);
        }

        Class.forName("org.sqlite.JDBC");
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        initializeSchema();

        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ReferralPlugin-DB");
            thread.setDaemon(true);
            return thread;
        });
    }

    private void initializeSchema() throws SQLException {
        try (Statement stmt = this.connection.createStatement()) {
            stmt.execute("PRAGMA journal_mode = WAL;");
            stmt.execute("PRAGMA busy_timeout = 5000;");
            stmt.execute("PRAGMA foreign_keys = ON;");

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS players (
                    uuid TEXT PRIMARY KEY,
                    username TEXT NOT NULL,
                    code TEXT NOT NULL UNIQUE COLLATE NOCASE,
                    first_join_ms INTEGER NOT NULL,
                    last_join_ms INTEGER NOT NULL,
                    last_ip TEXT,
                    referred_by_uuid TEXT,
                    referred_code TEXT,
                    referred_at_ms INTEGER,
                    FOREIGN KEY (referred_by_uuid) REFERENCES players(uuid) ON DELETE SET NULL
                );
                """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS player_ips (
                    uuid TEXT NOT NULL,
                    ip TEXT NOT NULL,
                    first_seen_ms INTEGER NOT NULL,
                    last_seen_ms INTEGER NOT NULL,
                    PRIMARY KEY (uuid, ip),
                    FOREIGN KEY (uuid) REFERENCES players(uuid) ON DELETE CASCADE
                );
                """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS pending_reward_batches (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    target_uuid TEXT NOT NULL,
                    invitee_name TEXT NOT NULL,
                    code TEXT NOT NULL,
                    total_referrals INTEGER NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    FOREIGN KEY (target_uuid) REFERENCES players(uuid) ON DELETE CASCADE
                );
                """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS pending_reward_commands (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    batch_id INTEGER NOT NULL,
                    command TEXT NOT NULL,
                    FOREIGN KEY (batch_id) REFERENCES pending_reward_batches(id) ON DELETE CASCADE
                );
                """);

            stmt.execute("CREATE INDEX IF NOT EXISTS idx_players_referred_by ON players(referred_by_uuid);");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_players_username_nocase ON players(username COLLATE NOCASE);");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_player_ips_ip ON player_ips(ip);");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_pending_batches_target ON pending_reward_batches(target_uuid);");
        }
    }

    public CompletableFuture<PlayerProfile> upsertPlayer(UUID uuid, String username, String ip, long bukkitFirstPlayed, PluginConfig cfg) {
        return submit(() -> {
            long nowMs = System.currentTimeMillis();
            return runInTransaction(() -> upsertPlayerInTx(uuid, username, ip, bukkitFirstPlayed, nowMs, cfg));
        });
    }

    public CompletableFuture<ClaimResult> attemptClaim(
        UUID inviteeUuid,
        String inviteeName,
        String inviteeIp,
        long bukkitFirstPlayed,
        String rawCode,
        PluginConfig cfg
    ) {
        return submit(() -> {
            String normalizedCode = rawCode.trim().toUpperCase(Locale.ROOT);
            long nowMs = System.currentTimeMillis();

            return runInTransaction(() -> {
                PlayerProfile invitee = upsertPlayerInTx(inviteeUuid, inviteeName, inviteeIp, bukkitFirstPlayed, nowMs, cfg);

                if (invitee.referredByUuid() != null) {
                    return ClaimResult.fail(ClaimStatus.ALREADY_CLAIMED);
                }

                if (cfg.claimWindowHours() > 0.0) {
                    long maxWindowMs = cfg.claimWindowMillis();
                    if (nowMs - invitee.firstJoinMs() > maxWindowMs) {
                        return ClaimResult.fail(ClaimStatus.CLAIM_WINDOW_EXPIRED);
                    }
                }

                PlayerProfile inviter = findPlayerByCodeInTx(normalizedCode);
                if (inviter == null) {
                    return ClaimResult.fail(ClaimStatus.CODE_NOT_FOUND);
                }

                if (inviter.uuid().equals(inviteeUuid)) {
                    return ClaimResult.fail(ClaimStatus.SELF_REFERRAL);
                }

                if (cfg.blockMutualReferral() && inviteeUuid.equals(inviter.referredByUuid())) {
                    return ClaimResult.fail(ClaimStatus.MUTUAL_REFERRAL);
                }

                if (cfg.blockSameIp()) {
                    if (inviteeIp == null || inviteeIp.isBlank()) {
                        return ClaimResult.fail(ClaimStatus.UNKNOWN_IP);
                    }
                    if (inviteeIp.equalsIgnoreCase(inviter.lastIp()) || hasSharedIpInTx(inviter.uuid(), inviteeUuid)) {
                        return ClaimResult.fail(ClaimStatus.SAME_IP);
                    }
                }

                if (cfg.blockDuplicateInviteeIp() && inviteeIp != null && !inviteeIp.isBlank()) {
                    if (hasDuplicateInviteeIpInTx(inviter.uuid(), inviteeUuid)) {
                        return ClaimResult.fail(ClaimStatus.DUPLICATE_INVITEE_IP);
                    }
                }

                int currentCount = countReferralsInTx(inviter.uuid());
                if (cfg.maxReferralsPerPlayer() > 0 && currentCount >= cfg.maxReferralsPerPlayer()) {
                    return ClaimResult.fail(ClaimStatus.INVITER_MAX_REACHED);
                }

                try (PreparedStatement ps = this.connection.prepareStatement("""
                    UPDATE players
                    SET referred_by_uuid = ?, referred_code = ?, referred_at_ms = ?
                    WHERE uuid = ? AND referred_by_uuid IS NULL
                    """)) {
                    ps.setString(1, inviter.uuid().toString());
                    ps.setString(2, inviter.code());
                    ps.setLong(3, nowMs);
                    ps.setString(4, inviteeUuid.toString());
                    int updated = ps.executeUpdate();
                    if (updated == 0) {
                        return ClaimResult.fail(ClaimStatus.ALREADY_CLAIMED);
                    }
                }

                return new ClaimResult(
                    ClaimStatus.SUCCESS,
                    inviter.uuid(),
                    inviter.username(),
                    inviter.code(),
                    currentCount + 1
                );
            });
        });
    }

    public CompletableFuture<PlayerOverview> getOverviewByUuid(UUID uuid, String username, String ip, long bukkitFirstPlayed, PluginConfig cfg) {
        return submit(() -> {
            long nowMs = System.currentTimeMillis();
            return runInTransaction(() -> {
                PlayerProfile profile = upsertPlayerInTx(uuid, username, ip, bukkitFirstPlayed, nowMs, cfg);
                return buildOverviewInTx(profile);
            });
        });
    }

    public CompletableFuture<PlayerOverview> getOverviewByIdentifier(String identifier) {
        return submit(() -> {
            PlayerProfile profile = findPlayerByIdentifier(identifier);
            if (profile == null) {
                return null;
            }
            return buildOverviewInTx(profile);
        });
    }

    public CompletableFuture<ResetResult> resetReferral(String identifier) {
        return submit(() -> runInTransaction(() -> {
            PlayerProfile profile = findPlayerByIdentifier(identifier);
            if (profile == null) {
                return new ResetResult(ResetStatus.NOT_FOUND, identifier);
            }
            if (profile.referredByUuid() == null) {
                return new ResetResult(ResetStatus.NOT_REFERRED, profile.username());
            }
            try (PreparedStatement ps = this.connection.prepareStatement("""
                UPDATE players
                SET referred_by_uuid = NULL, referred_code = NULL, referred_at_ms = NULL
                WHERE uuid = ?
                """)) {
                ps.setString(1, profile.uuid().toString());
                ps.executeUpdate();
            }
            return new ResetResult(ResetStatus.SUCCESS, profile.username());
        }));
    }

    public CompletableFuture<Void> queuePendingReward(UUID targetUuid, String inviteeName, String code, int totalReferrals, List<String> commands) {
        return submit(() -> {
            long nowMs = System.currentTimeMillis();
            runInTransaction(() -> {
                insertPendingBatchInTx(targetUuid, inviteeName, code, totalReferrals, commands, nowMs);
                return null;
            });
            return null;
        });
    }

    public CompletableFuture<List<PendingRewardBatch>> claimPendingRewards(UUID targetUuid) {
        return submit(() -> runInTransaction(() -> {
            List<PendingRewardBatch> batches = new ArrayList<>();
            try (PreparedStatement ps = this.connection.prepareStatement("""
                SELECT id, invitee_name, code, total_referrals
                FROM pending_reward_batches
                WHERE target_uuid = ?
                ORDER BY id ASC
                """)) {
                ps.setString(1, targetUuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long batchId = rs.getLong("id");
                        String inviteeName = rs.getString("invitee_name");
                        String code = rs.getString("code");
                        int total = rs.getInt("total_referrals");
                        List<String> cmds = loadBatchCommandsInTx(batchId);
                        batches.add(new PendingRewardBatch(batchId, inviteeName, code, total, cmds));
                    }
                }
            }

            if (!batches.isEmpty()) {
                try (PreparedStatement del = this.connection.prepareStatement(
                    "DELETE FROM pending_reward_batches WHERE target_uuid = ?"
                )) {
                    del.setString(1, targetUuid.toString());
                    del.executeUpdate();
                }
            }

            return batches;
        }));
    }

    public CompletableFuture<Void> requeuePendingRewards(UUID targetUuid, List<PendingRewardBatch> batches) {
        return submit(() -> {
            long nowMs = System.currentTimeMillis();
            runInTransaction(() -> {
                for (PendingRewardBatch batch : batches) {
                    insertPendingBatchInTx(
                        targetUuid,
                        batch.inviteeName(),
                        batch.code(),
                        batch.totalReferrals(),
                        batch.commands(),
                        nowMs
                    );
                }
                return null;
            });
            return null;
        });
    }

    public void close() {
        this.executor.shutdown();
        try {
            if (!this.executor.awaitTermination(5, TimeUnit.SECONDS)) {
                this.executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            this.executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        try {
            if (!this.connection.isClosed()) {
                this.connection.close();
            }
        } catch (SQLException ex) {
            this.logger.log(Level.WARNING, "Gagal menutup koneksi SQLite secara bersih.", ex);
        }
    }

    private PlayerProfile upsertPlayerInTx(UUID uuid, String username, String ip, long bukkitFirstPlayed, long nowMs, PluginConfig cfg) throws SQLException {
        PlayerProfile existing = findPlayerByUuidInTx(uuid);
        String validIp = (ip != null && !ip.isBlank()) ? ip : null;

        if (existing == null) {
            String code = generateUniqueCodeInTx(cfg);
            long firstJoinMs = (bukkitFirstPlayed > 0L) ? Math.min(bukkitFirstPlayed, nowMs) : nowMs;
            try (PreparedStatement ps = this.connection.prepareStatement("""
                INSERT INTO players (uuid, username, code, first_join_ms, last_join_ms, last_ip)
                VALUES (?, ?, ?, ?, ?, ?)
                """)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, username);
                ps.setString(3, code);
                ps.setLong(4, firstJoinMs);
                ps.setLong(5, nowMs);
                ps.setString(6, validIp);
                ps.executeUpdate();
            }
            if (validIp != null) {
                upsertIpInTx(uuid, validIp, nowMs);
            }
            return new PlayerProfile(uuid, username, code, firstJoinMs, nowMs, validIp, null, null, null);
        }

        long effectiveFirstJoin = (bukkitFirstPlayed > 0L && bukkitFirstPlayed < existing.firstJoinMs())
            ? bukkitFirstPlayed
            : existing.firstJoinMs();
        String updatedIp = (validIp != null) ? validIp : existing.lastIp();

        try (PreparedStatement ps = this.connection.prepareStatement("""
            UPDATE players
            SET username = ?, first_join_ms = ?, last_join_ms = ?, last_ip = ?
            WHERE uuid = ?
            """)) {
            ps.setString(1, username);
            ps.setLong(2, effectiveFirstJoin);
            ps.setLong(3, nowMs);
            ps.setString(4, updatedIp);
            ps.setString(5, uuid.toString());
            ps.executeUpdate();
        }

        if (validIp != null) {
            upsertIpInTx(uuid, validIp, nowMs);
        }

        return new PlayerProfile(
            uuid,
            username,
            existing.code(),
            effectiveFirstJoin,
            nowMs,
            updatedIp,
            existing.referredByUuid(),
            existing.referredCode(),
            existing.referredAtMs()
        );
    }

    private void upsertIpInTx(UUID uuid, String ip, long nowMs) throws SQLException {
        try (PreparedStatement ps = this.connection.prepareStatement("""
            INSERT INTO player_ips (uuid, ip, first_seen_ms, last_seen_ms)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(uuid, ip) DO UPDATE SET last_seen_ms = excluded.last_seen_ms
            """)) {
            ps.setString(1, uuid.toString());
            ps.setString(2, ip);
            ps.setLong(3, nowMs);
            ps.setLong(4, nowMs);
            ps.executeUpdate();
        }
    }

    private boolean hasSharedIpInTx(UUID uuidA, UUID uuidB) throws SQLException {
        try (PreparedStatement ps = this.connection.prepareStatement("""
            SELECT 1
            FROM player_ips a
            JOIN player_ips b ON a.ip = b.ip
            WHERE a.uuid = ? AND b.uuid = ?
            LIMIT 1
            """)) {
            ps.setString(1, uuidA.toString());
            ps.setString(2, uuidB.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private boolean hasDuplicateInviteeIpInTx(UUID inviterUuid, UUID currentInviteeUuid) throws SQLException {
        try (PreparedStatement ps = this.connection.prepareStatement("""
            SELECT 1
            FROM players p
            JOIN player_ips existing_ip ON p.uuid = existing_ip.uuid
            JOIN player_ips current_ip ON existing_ip.ip = current_ip.ip
            WHERE p.referred_by_uuid = ?
              AND p.uuid <> ?
              AND current_ip.uuid = ?
            LIMIT 1
            """)) {
            ps.setString(1, inviterUuid.toString());
            ps.setString(2, currentInviteeUuid.toString());
            ps.setString(3, currentInviteeUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private int countReferralsInTx(UUID inviterUuid) throws SQLException {
        try (PreparedStatement ps = this.connection.prepareStatement(
            "SELECT COUNT(*) FROM players WHERE referred_by_uuid = ?"
        )) {
            ps.setString(1, inviterUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private PlayerOverview buildOverviewInTx(PlayerProfile profile) throws SQLException {
        String referredByName = null;
        if (profile.referredByUuid() != null) {
            PlayerProfile inviter = findPlayerByUuidInTx(profile.referredByUuid());
            referredByName = (inviter != null) ? inviter.username() : profile.referredByUuid().toString();
        }
        int total = countReferralsInTx(profile.uuid());
        List<InvitedEntry> invited = new ArrayList<>();
        try (PreparedStatement ps = this.connection.prepareStatement("""
            SELECT username, referred_at_ms
            FROM players
            WHERE referred_by_uuid = ?
            ORDER BY referred_at_ms DESC
            LIMIT 25
            """)) {
            ps.setString(1, profile.uuid().toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    invited.add(new InvitedEntry(rs.getString("username"), rs.getLong("referred_at_ms")));
                }
            }
        }
        return new PlayerOverview(profile, referredByName, total, invited);
    }

    private void insertPendingBatchInTx(UUID targetUuid, String inviteeName, String code, int totalReferrals, List<String> commands, long nowMs) throws SQLException {
        long batchId;
        try (PreparedStatement ps = this.connection.prepareStatement("""
            INSERT INTO pending_reward_batches (target_uuid, invitee_name, code, total_referrals, created_at_ms)
            VALUES (?, ?, ?, ?, ?)
            """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, targetUuid.toString());
            ps.setString(2, inviteeName);
            ps.setString(3, code);
            ps.setInt(4, totalReferrals);
            ps.setLong(5, nowMs);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Gagal membuat ID batch reward offline.");
                }
                batchId = keys.getLong(1);
            }
        }

        if (commands != null && !commands.isEmpty()) {
            try (PreparedStatement cmdPs = this.connection.prepareStatement(
                "INSERT INTO pending_reward_commands (batch_id, command) VALUES (?, ?)"
            )) {
                for (String cmd : commands) {
                    if (cmd != null && !cmd.isBlank()) {
                        cmdPs.setLong(1, batchId);
                        cmdPs.setString(2, cmd);
                        cmdPs.addBatch();
                    }
                }
                cmdPs.executeBatch();
            }
        }
    }

    private List<String> loadBatchCommandsInTx(long batchId) throws SQLException {
        List<String> commands = new ArrayList<>();
        try (PreparedStatement ps = this.connection.prepareStatement(
            "SELECT command FROM pending_reward_commands WHERE batch_id = ? ORDER BY id ASC"
        )) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    commands.add(rs.getString("command"));
                }
            }
        }
        return commands;
    }

    private PlayerProfile findPlayerByIdentifier(String identifier) throws SQLException {
        UUID parsed = tryParseUuid(identifier);
        if (parsed != null) {
            return findPlayerByUuidInTx(parsed);
        }
        try (PreparedStatement ps = this.connection.prepareStatement(
            "SELECT * FROM players WHERE username = ? COLLATE NOCASE ORDER BY last_join_ms DESC LIMIT 1"
        )) {
            ps.setString(1, identifier);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapProfile(rs) : null;
            }
        }
    }

    private PlayerProfile findPlayerByUuidInTx(UUID uuid) throws SQLException {
        try (PreparedStatement ps = this.connection.prepareStatement("SELECT * FROM players WHERE uuid = ? LIMIT 1")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapProfile(rs) : null;
            }
        }
    }

    private PlayerProfile findPlayerByCodeInTx(String code) throws SQLException {
        try (PreparedStatement ps = this.connection.prepareStatement(
            "SELECT * FROM players WHERE code = ? COLLATE NOCASE LIMIT 1"
        )) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapProfile(rs) : null;
            }
        }
    }

    private String generateUniqueCodeInTx(PluginConfig cfg) throws SQLException {
        String alphabet = cfg.codeAlphabet();
        int len = cfg.codeLength();
        String prefix = cfg.codePrefix();

        for (int attempt = 0; attempt < 50; attempt++) {
            String candidate = prefix + randomString(alphabet, len);
            if (!RESERVED_CODES.contains(candidate.toUpperCase(Locale.ROOT)) && !codeExistsInTx(candidate)) {
                return candidate;
            }
        }

        while (true) {
            String candidate = prefix + randomString(alphabet, len + 4);
            if (!RESERVED_CODES.contains(candidate.toUpperCase(Locale.ROOT)) && !codeExistsInTx(candidate)) {
                return candidate;
            }
        }
    }

    private String randomString(String alphabet, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(alphabet.charAt(this.random.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    private boolean codeExistsInTx(String code) throws SQLException {
        try (PreparedStatement ps = this.connection.prepareStatement(
            "SELECT 1 FROM players WHERE code = ? COLLATE NOCASE LIMIT 1"
        )) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private PlayerProfile mapProfile(ResultSet rs) throws SQLException {
        long referredAt = rs.getLong("referred_at_ms");
        Long referredAtObj = rs.wasNull() ? null : referredAt;
        return new PlayerProfile(
            UUID.fromString(rs.getString("uuid")),
            rs.getString("username"),
            rs.getString("code"),
            rs.getLong("first_join_ms"),
            rs.getLong("last_join_ms"),
            rs.getString("last_ip"),
            tryParseUuid(rs.getString("referred_by_uuid")),
            rs.getString("referred_code"),
            referredAtObj
        );
    }

    private static UUID tryParseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private <T> T runInTransaction(SqlSupplier<T> work) throws SQLException {
        boolean previousAutoCommit = this.connection.getAutoCommit();
        this.connection.setAutoCommit(false);
        try {
            T result = work.get();
            this.connection.commit();
            return result;
        } catch (SQLException | RuntimeException ex) {
            try {
                this.connection.rollback();
            } catch (SQLException rollbackEx) {
                ex.addSuppressed(rollbackEx);
            }
            throw ex;
        } finally {
            try {
                this.connection.setAutoCommit(previousAutoCommit);
            } catch (SQLException ex) {
                this.logger.log(Level.WARNING, "Gagal mengembalikan status autoCommit SQLite.", ex);
            }
        }
    }

    private <T> CompletableFuture<T> submit(SqlSupplier<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            this.executor.execute(() -> {
                try {
                    future.complete(work.get());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RuntimeException ex) {
            future.completeExceptionally(ex);
        }
        return future;
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }

    public record PlayerProfile(
        UUID uuid,
        String username,
        String code,
        long firstJoinMs,
        long lastJoinMs,
        String lastIp,
        UUID referredByUuid,
        String referredCode,
        Long referredAtMs
    ) {
    }

    public record InvitedEntry(String username, long referredAtMs) {
    }

    public record PlayerOverview(
        PlayerProfile profile,
        String referredByName,
        int totalReferrals,
        List<InvitedEntry> invited
    ) {
    }

    public enum ClaimStatus {
        SUCCESS,
        CODE_NOT_FOUND,
        SELF_REFERRAL,
        ALREADY_CLAIMED,
        CLAIM_WINDOW_EXPIRED,
        SAME_IP,
        DUPLICATE_INVITEE_IP,
        MUTUAL_REFERRAL,
        INVITER_MAX_REACHED,
        UNKNOWN_IP,
        ERROR
    }

    public record ClaimResult(
        ClaimStatus status,
        UUID inviterUuid,
        String inviterName,
        String code,
        int inviterTotalReferrals
    ) {
        static ClaimResult fail(ClaimStatus status) {
            return new ClaimResult(status, null, null, null, 0);
        }
    }

    public enum ResetStatus {
        SUCCESS,
        NOT_FOUND,
        NOT_REFERRED
    }

    public record ResetResult(ResetStatus status, String targetName) {
    }

    public record PendingRewardBatch(
        long id,
        String inviteeName,
        String code,
        int totalReferrals,
        List<String> commands
    ) {
    }
}