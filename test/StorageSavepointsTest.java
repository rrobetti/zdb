import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;

void main() throws Exception {
    var databases = new Databases();
    var running = databases.startDatabase("storage-savepoints").running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:storage-savepoints");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (V INT)");
        statement.executeUpdate("CREATE TABLE U (V INT)");
        statement.executeUpdate("CREATE TABLE N (ID INT GENERATED ALWAYS AS IDENTITY)");
        connection.setAutoCommit(false);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?)")) {
            for (var index = 0; index < 512; index++) {
                insert.setInt(1, index);
                insert.executeUpdate();
            }
            var first = connection.setSavepoint("FIRST");
            for (var index = 512; index < 800; index++) {
                insert.setInt(1, index);
                insert.executeUpdate();
            }
            statement.executeUpdate("UPDATE T SET V = 900 WHERE V = 255");
            statement.executeUpdate("DELETE FROM T WHERE V = 256");
            statement.executeUpdate("DELETE FROM T WHERE V = 799");
            statement.executeUpdate("INSERT INTO U VALUES (1)");
            var second = connection.setSavepoint("SECOND");
            statement.executeUpdate("UPDATE T SET V = 901 WHERE V = 900");
            statement.executeUpdate("UPDATE T SET V = 902 WHERE V = 901");
            statement.executeUpdate("DELETE FROM T WHERE V = 512");
            connection.rollback(second);
            equal(1L, count(connection, "SELECT COUNT(*) FROM T WHERE V = 900"));
            equal(1L, count(connection, "SELECT COUNT(*) FROM T WHERE V = 512"));
            connection.releaseSavepoint(second);
            connection.rollback(first);
            equal(512L, count(connection, "SELECT COUNT(*) FROM T"));
            equal(1L, count(connection, "SELECT COUNT(*) FROM T WHERE V = 255"));
            equal(1L, count(connection, "SELECT COUNT(*) FROM T WHERE V = 256"));
            equal(0L, count(connection, "SELECT COUNT(*) FROM U"));
            equal(2L, running.storedRows().statistics().retainedPageVersions());
            connection.commit();
        }

        var untouched = connection.setSavepoint("UNTOUCHED");
        statement.executeUpdate("UPDATE T SET V = 900 WHERE V = 255 OR V = 256");
        statement.executeUpdate("DELETE FROM T WHERE V = 0 OR V = 511");
        equal(2L, running.storedRows().statistics().retainedPageVersions());
        connection.rollback(untouched);
        equal(0L, running.storedRows().statistics().retainedPageVersions());
        equal(1L, count(connection, "SELECT COUNT(*) FROM T WHERE V = 0"));
        equal(1L, count(connection, "SELECT COUNT(*) FROM T WHERE V = 511"));
        connection.releaseSavepoint(untouched);

        var before = running.storedRows().statistics();
        for (var value = 0; value < 30; value++) {
            statement.executeUpdate("UPDATE T SET V = " + (1000 + value) + " WHERE V = "
                    + (value == 0 ? 255 : 999 + value));
        }
        var changed = running.storedRows().statistics();
        equal(1L, changed.copiedPages() - before.copiedPages());
        equal(256L, changed.copiedRowReferences() - before.copiedRowReferences());
        equal(1L, changed.retainedPageVersions());
        equal(30L, changed.undoRecords());
        equal(30L, changed.undoPayloadRows());
        connection.rollback();
        equal(1L, count(connection, "SELECT COUNT(*) FROM T WHERE V = 255"));
        equal(0L, running.storedRows().statistics().undoRecords());

        statement.executeUpdate("INSERT INTO N VALUES (DEFAULT)");
        connection.rollback();
        statement.executeUpdate("INSERT INTO N VALUES (DEFAULT)");
        connection.commit();
        equal(1L, count(connection, "SELECT COUNT(*) FROM N WHERE ID = 2"));

        statement.executeUpdate("INSERT INTO U VALUES (2)");
        var partial = connection.setSavepoint("PARTIAL");
        statement.executeUpdate("INSERT INTO U VALUES (3)");
        connection.rollback(partial);
        connection.rollback();
        equal(0L, count(connection, "SELECT COUNT(*) FROM U"));

        for (var cycle = 0; cycle < 30; cycle++) {
            statement.executeUpdate("INSERT INTO U VALUES (1), (2), (3)");
            var savepoint = connection.setSavepoint("CYCLE");
            statement.executeUpdate("UPDATE U SET V = V + 1");
            statement.executeUpdate("DELETE FROM U");
            connection.rollback(savepoint);
            if (cycle % 2 == 0) {
                connection.commit();
                equal(3L, count(connection, "SELECT COUNT(*) FROM U"));
                statement.executeUpdate("DELETE FROM U");
                connection.commit();
            } else {
                connection.rollback();
            }
            equal(0L, count(connection, "SELECT COUNT(*) FROM U"));
            equal(0L, running.storedRows().statistics().undoRecords());
            equal(0L, running.storedRows().statistics().undoPayloadRows());
            equal(0L, running.storedRows().statistics().retainedPageVersions());
        }
        var beforeCreates = running.storedRows().statistics();
        for (var cycle = 0; cycle < 15; cycle++) {
            statement.executeUpdate("CREATE TABLE TRANSIENT_TABLE (V INT)");
            statement.executeUpdate("INSERT INTO TRANSIENT_TABLE VALUES (1), (2)");
            connection.rollback();
            var afterRollback = running.storedRows().statistics();
            equal(beforeCreates.committedTables(), afterRollback.committedTables());
            equal(beforeCreates.allocatedTableIds(), afterRollback.allocatedTableIds());
            equal(0L, afterRollback.retainedPageVersions());
            equal(0L, afterRollback.undoRecords());
        }
    } finally {
        databases.stopDatabase(running);
    }
}

long count(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
        if (!rows.next()) {
            throw new AssertionError("missing count");
        }
        return rows.getLong(1);
    }
}

void equal(long expected, long actual) {
    if (expected != actual) {
        throw new AssertionError("expected " + expected + " but was " + actual);
    }
}
