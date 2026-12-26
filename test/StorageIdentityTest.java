import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.rows.entity.Row;

void main() throws Exception {
    var databases = new Databases();
    var running = databases.startDatabase("storage-identity").running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:storage-identity");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (V INT)");
        statement.executeUpdate("INSERT INTO T VALUES (5), (5)");
        var table = running.definitions().seenBy(null).schema("APP").tables().get("T");
        var old = running.storedRows().view(table, null);
        var ids = new ArrayList<StoredRows.RowId>();
        old.entries().forEach(entry -> ids.add(new StoredRows.RowId(table.id(), entry.slot())));
        equal(2, ids.size());
        if (ids.get(0).equals(ids.get(1))) {
            throw new AssertionError("identical rows share an identifier");
        }

        connection.setAutoCommit(false);
        try (var cursor = connection.createStatement()) {
            cursor.setCursorName("DUPLICATES");
            try (var rows = cursor.executeQuery("SELECT V FROM T FOR UPDATE")) {
                if (!rows.next() || !rows.next()) {
                    throw new AssertionError("missing duplicate rows");
                }
                var savepoint = connection.setSavepoint("BEFORE_UPDATE");
                statement.executeUpdate("UPDATE T SET V = 6 WHERE CURRENT OF DUPLICATES");
                var unit = running.work().writer().orElseThrow();
                equal(Row.of(5L), running.storedRows().get(ids.get(0), unit));
                equal(Row.of(6L), running.storedRows().get(ids.get(1), unit));
                equal(Row.of(5L), running.storedRows().get(ids.get(1), null));
                connection.rollback(savepoint);
                equal(Row.of(5L), running.storedRows().get(ids.get(1), unit));
                statement.executeUpdate("UPDATE T SET V = 7 WHERE CURRENT OF DUPLICATES");
                equal(Row.of(7L), running.storedRows().get(ids.get(1), unit));
            }
        }
        connection.commit();
        equal(Row.of(5L), old.get(ids.get(1).slot()));
        equal(Row.of(7L), running.storedRows().get(ids.get(1), null));
        statement.executeUpdate("RENAME TABLE T TO RENAMED");
        connection.commit();
        equal(Row.of(7L), running.storedRows().get(ids.get(1), null));
        statement.executeUpdate("RENAME COLUMN RENAMED.V TO VALUE_COLUMN");
        connection.commit();
        try (var rows = statement.executeQuery("SELECT VALUE_COLUMN FROM RENAMED WHERE VALUE_COLUMN = 7")) {
            if (!rows.next() || rows.getLong(1) != 7 || rows.next()) {
                throw new AssertionError("renamed column lost its rows");
            }
        }
        statement.executeUpdate("RENAME COLUMN RENAMED.VALUE_COLUMN TO V");
        connection.commit();
        statement.executeUpdate("RENAME TABLE RENAMED TO T");
        connection.commit();
        var beforeDrop = connection.setSavepoint("BEFORE_DROP");
        statement.executeUpdate("DROP TABLE T");
        var writer = running.work().writer().orElseThrow();
        equal(null, running.storedRows().get(ids.get(0), writer));
        equal(Row.of(5L), running.storedRows().get(ids.get(0), null));
        statement.executeUpdate("CREATE TABLE T (V INT)");
        statement.executeUpdate("INSERT INTO T VALUES (99)");
        var transientTable = running.definitions().seenBy(writer).schema("APP").tables().get("T");
        var transientRow = running.storedRows().view(transientTable, writer).entries().iterator().next();
        var transientId = new StoredRows.RowId(transientTable.id(), transientRow.slot());
        connection.rollback(beforeDrop);
        equal(Row.of(5L), running.storedRows().get(ids.get(0), writer));
        equal(null, running.storedRows().get(transientId, writer));
        statement.executeUpdate("DROP TABLE T");
        statement.executeUpdate("CREATE TABLE T (V INT)");
        statement.executeUpdate("INSERT INTO T VALUES (9)");
        connection.commit();
        var recreated = running.definitions().seenBy(null).schema("APP").tables().get("T");
        if (table.id().equals(recreated.id())) {
            throw new AssertionError("recreated table reused its identity");
        }
        equal(null, running.storedRows().get(ids.get(0), null));
        equal(null, running.storedRows().get(transientId, null));
        equal(1, running.storedRows().statistics().allocatedTableIds());
        equal(Row.of(5L), old.get(ids.get(0).slot()));
        var next = running.storedRows().view(recreated, null).entries().iterator().next();
        var newId = new StoredRows.RowId(recreated.id(), next.slot());
        equal(Row.of(9L), running.storedRows().get(newId, null));
        statement.executeUpdate("DELETE FROM T");
        statement.executeUpdate("INSERT INTO T VALUES (10)");
        connection.commit();
        var afterDelete = running.storedRows().view(recreated, null).entries().iterator().next();
        if (afterDelete.slot() == newId.slot()) {
            throw new AssertionError("deleted identifier was reused");
        }
    } finally {
        databases.stopDatabase(running);
    }
}

void equal(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) {
        throw new AssertionError("expected " + expected + " but was " + actual);
    }
}
