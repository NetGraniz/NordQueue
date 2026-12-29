package com.nordfjell.nordqueue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.Path;
import java.sql.*;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Read-only cross-process snapshot of the NordBans SQLite database. */
final class BanDatabaseReader implements AutoCloseable {
    private final Path database;
    private volatile Map<String, SuspendedBan> bans = Map.of();
    private volatile String problem = "not initialized";
    private volatile boolean closed;

    BanDatabaseReader(Path database) {
        this.database = database.toAbsolutePath().normalize();
    }

    // Only refresh and close own the handle. Login readers use immutable snapshots.
    private Connection connection;
    private FileStamp opened;
    private long version;

    private record FileStamp(Object key, FileTime created, FileTime modified, long size) {}

    private FileStamp stamp() throws IOException {
        var attrs = Files.readAttributes(database, BasicFileAttributes.class);
        if (!attrs.isRegularFile() || attrs.size() == 0) throw new IOException("Invalid database");
        return new FileStamp(
                attrs.fileKey(), attrs.creationTime(), attrs.lastModifiedTime(), attrs.size());
    }

    synchronized void refresh() {
        if (closed) return;
        try {
            if (!refreshSnapshot()) {
                disconnect();
                if (!refreshSnapshot()) throw new IOException("Database changed during read");
            }
        } catch (IOException | SQLException | RuntimeException error) {
            problem =
                    error instanceof java.nio.file.NoSuchFileException
                            ? "database file is missing"
                            : "read failed (" + error.getClass().getSimpleName() + ")";
            disconnect();
        }
    }

    private boolean refreshSnapshot() throws IOException, SQLException {
        FileStamp current = stamp();
        boolean reopen = !current.equals(opened);
        if (reopen) reconnect(current);
        // PRAGMA data_version is local to this connection. Sample it before
        // SELECT so a concurrent commit is seen on the next poll.
        long observed = dataVersion();
        if (!reopen && version == observed) return true;
        Map<String, SuspendedBan> snapshot = load();
        if (!current.equals(stamp())) return false;
        bans = snapshot;
        version = observed;
        problem = "";
        return true;
    }

    private void reconnect(FileStamp current) throws SQLException {
        disconnect();
        connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri() + "?mode=ro");
        try (Statement setup = connection.createStatement()) {
            setup.execute("PRAGMA busy_timeout=5000");
        }
        opened = current;
    }

    private long dataVersion() throws SQLException {
        try (Statement query = connection.createStatement();
                ResultSet rows = query.executeQuery("PRAGMA data_version")) {
            if (!rows.next()) throw new SQLException("Missing SQLite data version");
            return rows.getLong(1);
        }
    }

    private Map<String, SuspendedBan> load() throws SQLException {
        Map<String, SuspendedBan> next = new HashMap<>();
        long now = System.currentTimeMillis();
        try (Statement s = connection.createStatement();
                ResultSet rows =
                        s.executeQuery(
                                "SELECT normalized_name,player_name,expires_at,reason FROM bans WHERE expires_at>"
                                        + now)) {
            while (rows.next()) {
                String key = rows.getString(1);
                String name = rows.getString(2);
                long expires = rows.getLong(3);
                String reason = rows.getString(4);
                if (key == null
                        || name == null
                        || reason == null
                        || !key.equals(name.toLowerCase(Locale.ROOT))
                        || expires <= now) throw new SQLException("Invalid NordBans row");
                if (next.putIfAbsent(key, new SuspendedBan(name, expires, reason)) != null)
                    throw new SQLException("Duplicate NordBans identity");
                if (next.size() > 50_000) throw new SQLException("NordBans row limit exceeded");
            }
        }
        return Map.copyOf(next);
    }

    private void disconnect() {
        opened = null;
        if (connection == null) return;
        try {
            connection.close();
        } catch (SQLException error) {
            problem = "close failed (" + error.getClass().getSimpleName() + ")";
        } finally {
            connection = null;
        }
    }

    Optional<SuspendedBan> active(String name) {
        SuspendedBan ban = bans.get(name.toLowerCase(Locale.ROOT));
        return ban != null && ban.active(System.currentTimeMillis())
                ? Optional.of(ban)
                : Optional.empty();
    }

    boolean ready() {
        return !closed && problem.isEmpty();
    }

    String problem() {
        return problem;
    }

    @Override
    public synchronized void close() {
        closed = true;
        disconnect();
        bans = Map.of();
        problem = "closed";
    }
}
