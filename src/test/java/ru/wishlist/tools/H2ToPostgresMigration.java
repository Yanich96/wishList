package ru.wishlist.tools;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Types;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ru.wishlist.persistence.Database;

/** Offline migration utility; test classpath includes the legacy H2 driver, production does not. */
public final class H2ToPostgresMigration {
    private static final List<String> TABLES = List.of(
            "ws_account", "ws_login_attempt", "ws_telegram_update", "ws_telegram_outbox",
            "ws_telegram_command_rate", "ws_telegram_dialog", "ws_telegram_choice", "ws_setting", "ws_list", "ws_owner", "ws_guest", "ws_wish",
            "ws_profile", "ws_invitation", "ws_friend", "spring_session", "spring_session_attributes");

    private H2ToPostgresMigration() {}

    public static void main(String[] arguments) {
        try {
            execute();
        } catch (Exception failure) {
            // SQL exception messages can contain source records or connection credentials.
            throw new IllegalStateException("Migration failed (" + failure.getClass().getSimpleName()
                    + "). Source was not changed; target business-data transaction was rolled back.");
        }
    }

    private static void execute() throws Exception {
        String sourceUrl = System.getenv("H2_SOURCE_URL");
        String targetUrl = System.getenv("DATABASE_URL");
        if (sourceUrl == null || !sourceUrl.startsWith("jdbc:h2:file:") || sourceUrl.toUpperCase(Locale.ROOT).contains("INIT=")) {
            throw new IllegalArgumentException("H2_SOURCE_URL must name an existing H2 file without INIT commands");
        }
        if (targetUrl == null || !targetUrl.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("DATABASE_URL must point to the empty target PostgreSQL database");
        }
        var target = new DriverManagerDataSource(targetUrl,
                System.getenv().getOrDefault("DATABASE_USER", "wishlist"),
                System.getenv().getOrDefault("DATABASE_PASSWORD", ""));
        new Database(target); // Versioned PostgreSQL schema; no business data is deleted.
        try (var source = DriverManager.getConnection(sourceUrl + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r",
                System.getenv().getOrDefault("H2_SOURCE_USER", "sa"),
                System.getenv().getOrDefault("H2_SOURCE_PASSWORD", ""));
             var destination = target.getConnection()) {
            long copied = copy(source, destination);
            System.out.println("Migration committed. Rows copied: " + copied + ". Source H2 was read-only.");
        }
    }

    public static long copy(Connection source, Connection target) throws Exception {
        Set<String> sourceTables = new HashSet<>();
        try (var tables = source.getMetaData().getTables(null, null, null, new String[]{"TABLE"})) {
            while (tables.next()) sourceTables.add(tables.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
        }
        if (!sourceTables.containsAll(Set.of("ws_account", "ws_list", "ws_owner", "ws_wish"))) {
            throw new IllegalStateException("Source is not the expected Wishlist database");
        }
        boolean autoCommit = target.getAutoCommit();
        target.setAutoCommit(false);
        boolean postgres = target.getMetaData().getDatabaseProductName().equals("PostgreSQL");
        try {
            if (postgres) {
                try (var statement = target.createStatement()) {
                    statement.execute("LOCK TABLE " + String.join(",", TABLES) + " IN ACCESS EXCLUSIVE MODE");
                }
            }
            for (String table : TABLES) {
                try (var statement = target.createStatement(); var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                    rows.next();
                    if (rows.getLong(1) != 0) throw new IllegalStateException("Target database is not empty; migration was refused");
                }
            }
            long copied = 0;
            for (String table : TABLES) {
                if (!sourceTables.contains(table)) continue;
                try (var read = source.createStatement(); var rows = read.executeQuery("SELECT * FROM " + table)) {
                    var metadata = rows.getMetaData();
                    var columns = new java.util.ArrayList<String>();
                    for (int index = 1; index <= metadata.getColumnCount(); index++) {
                        // Metadata comes from the whitelisted schema, never from a request.
                        String column = metadata.getColumnName(index).toLowerCase(Locale.ROOT);
                        if (!column.matches("[a-z_]+")) throw new IllegalStateException("Unexpected source column");
                        columns.add(column);
                    }
                    String sql = "INSERT INTO " + table + " (" + String.join(",", columns) + ") VALUES ("
                            + String.join(",", java.util.Collections.nCopies(columns.size(), "?")) + ")";
                    try (var insert = target.prepareStatement(sql)) {
                        int pending = 0;
                        while (rows.next()) {
                            for (int index = 1; index <= columns.size(); index++) {
                                int type = metadata.getColumnType(index);
                                if (type == Types.BLOB || type == Types.BINARY || type == Types.VARBINARY || type == Types.LONGVARBINARY) {
                                    insert.setBytes(index, rows.getBytes(index));
                                } else insert.setObject(index, rows.getObject(index));
                            }
                            insert.addBatch();
                            copied++;
                            if (++pending == 500) { insert.executeBatch(); pending = 0; }
                        }
                        if (pending > 0) insert.executeBatch();
                    }
                }
            }
            for (String table : List.of("ws_list", "ws_wish", "ws_telegram_outbox")) {
                long maximum;
                try (var statement = target.createStatement(); var rows = statement.executeQuery("SELECT COALESCE(MAX(sequence_id),0) FROM " + table)) {
                    rows.next(); maximum = rows.getLong(1);
                }
                if (postgres) {
                    try (var reset = target.prepareStatement("SELECT setval(pg_get_serial_sequence(?, 'sequence_id'), ?, ?)")) {
                        reset.setString(1, table);
                        reset.setLong(2, Math.max(maximum, 1));
                        reset.setBoolean(3, maximum > 0);
                        reset.execute();
                    }
                } else {
                    try (var statement = target.createStatement()) {
                        statement.execute("ALTER TABLE " + table + " ALTER COLUMN sequence_id RESTART WITH " + (maximum + 1));
                    }
                }
            }
            target.commit();
            return copied;
        } catch (Exception failure) {
            target.rollback();
            throw failure;
        } finally {
            target.setAutoCommit(autoCommit);
        }
    }
}
