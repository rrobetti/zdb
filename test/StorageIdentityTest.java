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
    selfReferences();
    persistentSelfReference();
    failedIndexInitialization();
}

void failedIndexInitialization() {
    var definitions = new airhacks.zdb.schema.control.Definitions();
    var schema = new airhacks.zdb.schema.boundary.SchemaStatements(definitions);
    var unit = new airhacks.zdb.transactions.entity.UnitOfWork();
    schema.defineTable(unit, "CREATE TABLE T (ID INT PRIMARY KEY)");
    unit.finish();
    var table = definitions.schema("APP").tables().get("T");
    var stored = new StoredRows();
    stored.restore(Map.of(table.id(), List.of(Row.of(1L), Row.of(1L))), Map.of());
    try {
        stored.follow(definitions);
        throw new AssertionError("duplicate keys must prevent initialization");
    } catch (airhacks.zdb.schema.control.Rejection expected) {
        equal("23505", expected.sqlState());
    }
    stored.restore(Map.of(table.id(), List.of(Row.of(1L))), Map.of());
    stored.follow(definitions);
    try {
        new StoredRows().follow(definitions);
        throw new AssertionError("a second row store must not replace the index listener");
    } catch (IllegalStateException expected) {
        equal("Definitions already have constraint indexes", expected.getMessage());
    }
    var statements = new airhacks.zdb.rows.boundary.RowStatements(definitions, stored);
    try {
        statements.addRows(new airhacks.zdb.transactions.entity.UnitOfWork(), "INSERT INTO T VALUES (1)");
        throw new AssertionError("initialized index failed to reject a duplicate");
    } catch (airhacks.zdb.schema.control.Rejection expected) {
        equal("23505", expected.sqlState());
    }
}

void selfReferences() throws Exception {
    var databases = new Databases();
    var running = databases.startDatabase("storage-self-rename").running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:storage-self-rename");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE R (ID INT PRIMARY KEY, P INT, "
                + "CONSTRAINT F FOREIGN KEY (P) REFERENCES R (ID) ON DELETE CASCADE)");
        statement.executeUpdate("CREATE TABLE U (ID INT PRIMARY KEY)");
        statement.executeUpdate("INSERT INTO R VALUES (1, NULL), (2, 1)");
        var original = running.definitions().seenBy(null).schema("APP").tables().get("R");
        var rebuilds = running.storedRows().statistics().constraintIndexRebuilds();
        connection.setAutoCommit(false);
        var beforeRename = connection.setSavepoint("BEFORE_RENAME");
        statement.executeUpdate("RENAME TABLE R TO S");
        statement.executeUpdate("INSERT INTO U VALUES (1)");
        statement.executeUpdate("INSERT INTO S VALUES (3, 2)");
        rejected(statement, "INSERT INTO S VALUES (4, 99)");
        connection.rollback(beforeRename);
        statement.executeUpdate("INSERT INTO R VALUES (3, 2)");
        connection.rollback();
        statement.executeUpdate("RENAME TABLE R TO S");
        connection.rollback();
        statement.executeUpdate("INSERT INTO R VALUES (3, 2)");
        connection.rollback();
        statement.executeUpdate("RENAME TABLE R TO S");
        statement.executeUpdate("RENAME COLUMN S.ID TO NEW_ID");
        statement.executeUpdate("INSERT INTO S VALUES (3, 2)");
        rejected(statement, "INSERT INTO S VALUES (4, 99)");
        var renamed = running.definitions().seenBy(running.work().writer().orElseThrow())
                .schema("APP").tables().get("S");
        equal(original.id(), renamed.id());
        equal(original.keys().getFirst().id(), renamed.keys().getFirst().id());
        equal(original.constraints().getFirst().id(), renamed.constraints().getFirst().id());
        equal("S", renamed.constraints().getFirst().referencedTable());
        equal(List.of("NEW_ID"), renamed.constraints().getFirst().referencedColumns());
        equal(rebuilds, running.storedRows().statistics().constraintIndexRebuilds());
        statement.executeUpdate("DELETE FROM S WHERE NEW_ID = 1");
        try (var rows = statement.executeQuery("SELECT COUNT(*) FROM S")) {
            rows.next();
            equal(0L, rows.getLong(1));
        }
        connection.commit();
    } finally {
        databases.stopDatabase(running);
    }
}

void persistentSelfReference() throws Exception {
    var place = Files.createTempDirectory("zdb-self-rename-");
    var url = "jdbc:zdb:" + place;
    var databases = new Databases();
    var running = databases.startDatabase(place).running();
    try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE R (ID INT PRIMARY KEY, P INT, "
                + "CONSTRAINT F FOREIGN KEY (P) REFERENCES R (ID) ON DELETE CASCADE)");
        statement.executeUpdate("INSERT INTO R VALUES (1, NULL), (2, 1)");
        statement.executeUpdate("RENAME TABLE R TO S");
    }
    databases.stopDatabase(running);
    running = databases.startDatabase(place).running();
    try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
        statement.executeUpdate("INSERT INTO S VALUES (3, 2)");
        rejected(statement, "INSERT INTO S VALUES (4, 99)");
        statement.executeUpdate("DELETE FROM S WHERE ID = 1");
        try (var rows = statement.executeQuery("SELECT COUNT(*) FROM S")) {
            rows.next();
            equal(0L, rows.getLong(1));
        }
    } finally {
        databases.stopDatabase(running);
    }
}

void rejected(Statement statement, String sql) throws SQLException {
    try {
        statement.executeUpdate(sql);
        throw new AssertionError("Expected rejection: " + sql);
    } catch (SQLException expected) {
        if (!"23503".equals(expected.getSQLState())) {
            throw expected;
        }
    }
}

void equal(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) {
        throw new AssertionError("expected " + expected + " but was " + actual);
    }
}
