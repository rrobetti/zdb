import module java.sql;
import airhacks.zdb.query.boundary.QueryStatements;
import airhacks.zdb.recovery.control.RunningDatabases;
import airhacks.zdb.recovery.entity.Database;
import airhacks.zdb.transactions.control.Session;

void main() throws Exception {
    try (var writer = DriverManager.getConnection("jdbc:zdb:memory:storage-transactions;create=true");
            var reader = DriverManager.getConnection("jdbc:zdb:memory:storage-transactions")) {
        var stored = RunningDatabases.find(Database.named("storage-transactions")).orElseThrow().storedRows();
        run(writer, "CREATE TABLE T (ID INT NOT NULL PRIMARY KEY, V INT, CONSTRAINT POSITIVE CHECK (V > 0))");
        run(writer, "CREATE TABLE D (V INT)");
        run(writer, "INSERT INTO T VALUES (1, 10), (2, 20)");
        run(writer, "INSERT INTO D VALUES (5), (5)");
        writer.setAutoCommit(false);

        run(writer, "INSERT INTO T VALUES (3, 30)");
        var first = writer.setSavepoint("FIRST");
        run(writer, "UPDATE T SET V = 11 WHERE ID = 1");
        run(writer, "DELETE FROM T WHERE ID = 2");
        run(writer, "INSERT INTO D VALUES (6)");
        var second = writer.setSavepoint("SECOND");
        run(writer, "UPDATE T SET V = 12 WHERE ID = 1");
        run(writer, "UPDATE T SET V = 13 WHERE ID = 1");
        run(writer, "DELETE FROM D WHERE V = 5");
        equal("reader sees committed rows", "[[1, 10], [2, 20]]", rows(reader, "SELECT ID, V FROM T ORDER BY ID"));
        writer.rollback(second);
        equal("second savepoint restores repeated updates", "[[1, 11], [3, 30]]", rows(writer, "SELECT ID, V FROM T ORDER BY ID"));
        equal("second savepoint restores identical rows", "[[5], [5], [6]]", rows(writer, "SELECT V FROM D ORDER BY V"));
        writer.releaseSavepoint(second);
        writer.rollback(first);
        equal("first savepoint restores updates and deletes", "[[1, 10], [2, 20], [3, 30]]", rows(writer, "SELECT ID, V FROM T ORDER BY ID"));
        equal("first savepoint restores other table", "[[5], [5]]", rows(writer, "SELECT V FROM D ORDER BY V"));

        var beforeFailure = stored.statistics();
        rejects(writer, "INSERT INTO T VALUES (4, 40), (1, 50)", "23505");
        rejects(writer, "INSERT INTO T SELECT ID, V FROM T WHERE ID >= 2", "23505");
        rejects(writer, "UPDATE T SET ID = 1 WHERE ID = 2", "23505");
        rejects(writer, "UPDATE T SET V = -1", "23513");
        var afterFailure = stored.statistics();
        equal("failed statements retain undo position", beforeFailure.undoRecords(), afterFailure.undoRecords());
        equal("failed statements retain undo payload", beforeFailure.undoPayloadRows(), afterFailure.undoPayloadRows());
        equal("failed statements retain page versions", beforeFailure.retainedPageVersions(), afterFailure.retainedPageVersions());
        equal("failed statements preserve earlier work", "[[1, 10], [2, 20], [3, 30]]", rows(writer, "SELECT ID, V FROM T ORDER BY ID"));
        run(writer, "INSERT INTO T VALUES (4, 40)");
        writer.commit();
        equal("reader sees committed work", "[[1, 10], [2, 20], [3, 30], [4, 40]]", rows(reader, "SELECT ID, V FROM T ORDER BY ID"));

        run(writer, "UPDATE T SET V = 50 WHERE ID = 1");
        run(writer, "DELETE FROM T WHERE ID = 4");
        writer.rollback();
        equal("rollback leaves reader unaffected", "[[1, 10], [2, 20], [3, 30], [4, 40]]", rows(reader, "SELECT ID, V FROM T ORDER BY ID"));

        run(writer, "CREATE TABLE P (ID INT NOT NULL PRIMARY KEY)");
        run(writer, "CREATE TABLE C (ID INT NOT NULL PRIMARY KEY, P INT, CONSTRAINT CP FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE)");
        run(writer, "CREATE TABLE G (C INT, CONSTRAINT GC FOREIGN KEY (C) REFERENCES C (ID))");
        run(writer, "INSERT INTO P VALUES (1), (2)");
        run(writer, "INSERT INTO C VALUES (10, 1), (20, 2)");
        run(writer, "INSERT INTO G VALUES (20)");
        writer.commit();
        run(writer, "INSERT INTO P VALUES (3)");
        rejects(writer, "INSERT INTO C VALUES (30, 99)", "23503");
        rejects(writer, "DELETE FROM C WHERE ID = 20", "23503");
        rejects(writer, "DELETE FROM P", "23503");
        equal("failed cascade preserves parents and earlier work", "[[1], [2], [3]]", rows(writer, "SELECT ID FROM P ORDER BY ID"));
        equal("failed cascade preserves children", "[[10, 1], [20, 2]]", rows(writer, "SELECT ID, P FROM C ORDER BY ID"));
        equal("failed cascade preserves references", "[[20]]", rows(writer, "SELECT C FROM G"));
        writer.rollback();
        run(writer, "CREATE TABLE Q (V INT, W INT)");
        run(writer, "INSERT INTO Q VALUES (1, 0), (2, 0), (3, 0)");
        run(writer, "UPDATE Q SET V = V + 10, W = (SELECT MAX(V) FROM Q)");
        equal("subqueries see the pre-statement table", "[[11, 3], [12, 3], [13, 3]]",
                rows(writer, "SELECT V, W FROM Q ORDER BY V"));
        writer.rollback();
    }
    failedWriterRole();
    constraintMetadata();
}

void constraintMetadata() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:constraint-metadata;create=true")) {
        run(connection, "CREATE TABLE P (ID INT PRIMARY KEY)");
        run(connection, "CREATE TABLE C (ID INT PRIMARY KEY, P INT)");
        run(connection, "INSERT INTO P VALUES (1), (2)");
        run(connection, "INSERT INTO C VALUES (10, 1)");
        connection.setAutoCommit(false);
        var initial = connection.setSavepoint("INITIAL");
        rejects(connection, "ALTER TABLE C ADD CONSTRAINT FAILED CHECK (P > 2)", "X0Y59");
        run(connection, "INSERT INTO C VALUES (20, 2)");
        run(connection, "ALTER TABLE C ADD CONSTRAINT FK FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE");
        rejects(connection, "INSERT INTO C VALUES (30, 99)", "23503");
        var withForeignKey = connection.setSavepoint("WITH_FK");
        run(connection, "ALTER TABLE C DROP CONSTRAINT FK");
        run(connection, "INSERT INTO C VALUES (30, 99)");
        connection.rollback(withForeignKey);
        rejects(connection, "INSERT INTO C VALUES (30, 99)", "23503");
        run(connection, "DELETE FROM P WHERE ID = 1");
        equal("cascade after restoring FK", "[[20, 2]]", rows(connection, "SELECT ID, P FROM C"));
        connection.rollback(initial);
        run(connection, "INSERT INTO C VALUES (30, 99)");
        run(connection, "ALTER TABLE C ADD CONSTRAINT POS CHECK (P > 0)");
        rejects(connection, "INSERT INTO C VALUES (40, -1)", "23513");
        connection.rollback();
        run(connection, "INSERT INTO C VALUES (40, -1)");
        connection.commit();
        equal("rolled back check and foreign key", "[[10, 1], [40, -1]]",
                rows(connection, "SELECT ID, P FROM C ORDER BY ID"));
    }
}

void failedWriterRole() throws Exception {
    try (var first = DriverManager.getConnection("jdbc:zdb:memory:failed-writer;create=true");
            var second = DriverManager.getConnection("jdbc:zdb:memory:failed-writer")) {
        var running = RunningDatabases.find(Database.named("failed-writer")).orElseThrow();
        run(first, "CREATE TABLE T (ID INT PRIMARY KEY)");
        run(first, "INSERT INTO T VALUES (1)");
        first.setAutoCommit(false);
        second.setAutoCommit(false);
        var savepoint = first.setSavepoint("BEFORE_FAILURE");

        rejects(first, "CREATE TABLE NEW_SCHEMA.BAD (A INT, A INT)", "42X12");
        equal("failed DDL releases writer", true, running.work().writer().isEmpty());
        run(second, "CREATE TABLE NEW_SCHEMA.GOOD (V INT)");
        var secondWriter = running.work().writer().orElseThrow();
        first.rollback(savepoint);
        first.commit();
        equal("earlier cleanup leaves later writer intact", secondWriter, running.work().writer().orElseThrow());
        second.commit();
        run(second, "INSERT INTO NEW_SCHEMA.GOOD VALUES (7)");
        second.commit();
        equal("later schema survives earlier transaction ending", "[[7]]", rows(first, "SELECT V FROM NEW_SCHEMA.GOOD"));

        rejects(first, "INSERT INTO T VALUES (2), (1)", "23505");
        equal("failed row changes release writer", true, running.work().writer().isEmpty());
        run(second, "INSERT INTO T VALUES (3)");
        secondWriter = running.work().writer().orElseThrow();
        first.commit();
        equal("earlier row cleanup leaves later writer intact", secondWriter, running.work().writer().orElseThrow());
        second.commit();
        equal("failed rows do not overwrite later writes", "[[1], [3]]", rows(second, "SELECT ID FROM T ORDER BY ID"));

        try (var statement = first.createStatement()) {
            try {
                statement.executeQuery("SELECT DISTINCT ID FROM T FOR UPDATE");
                throw new AssertionError("invalid marking query succeeded");
            } catch (SQLException failure) {
                equal("invalid marking SQL state", "42Y90", failure.getSQLState());
            }
        }
        equal("failed marking query releases writer", true, running.work().writer().isEmpty());
        var session = new Session(running.work());
        session.chooseConfirmation(false);
        try {
            var cursors = new QueryStatements(session, running.definitions(), running.storedRows());
            try {
                cursors.openCursor("C", "SELECT DISTINCT ID FROM T FOR UPDATE");
                throw new AssertionError("invalid marking cursor succeeded");
            } catch (airhacks.zdb.schema.control.Rejection failure) {
                equal("invalid marking cursor SQL state", "42Y90", failure.sqlState());
            }
            equal("failed marking cursor releases writer", true, running.work().writer().isEmpty());
        } finally {
            session.undo();
        }
        run(second, "INSERT INTO T VALUES (4)");
        second.commit();

        run(first, "INSERT INTO T VALUES (5)");
        rejects(first, "CREATE TABLE T (ID INT)", "X0Y32");
        try (var statement = first.createStatement()) {
            try {
                statement.executeQuery("SELECT DISTINCT ID FROM T FOR UPDATE");
                throw new AssertionError("invalid marking query succeeded");
            } catch (SQLException failure) {
                equal("invalid marking SQL state", "42Y90", failure.getSQLState());
            }
        }
        equal("existing writer remains reserved", true, running.work().writer().isPresent());
        equal("earlier work remains visible", "[[1], [3], [4], [5]]", rows(first, "SELECT ID FROM T ORDER BY ID"));
        first.rollback();
        equal("earlier work rolls back", "[[1], [3], [4]]", rows(second, "SELECT ID FROM T ORDER BY ID"));
    }
}

void run(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
        statement.executeUpdate(sql);
    }
}

String rows(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
        var rows = new ArrayList<List<Object>>();
        while (result.next()) {
            var row = new ArrayList<Object>();
            for (var column = 1; column <= result.getMetaData().getColumnCount(); column++) {
                row.add(result.getObject(column));
            }
            rows.add(row);
        }
        return rows.toString();
    }
}

void rejects(Connection connection, String sql, String expected) throws SQLException {
    try {
        run(connection, sql);
    } catch (SQLException failure) {
        equal(sql + " SQL state", expected, failure.getSQLState());
        return;
    }
    throw new AssertionError(sql + " unexpectedly succeeded");
}

void equal(String subject, Object expected, Object actual) {
    if (!expected.equals(actual)) {
        throw new AssertionError(subject + ": expected " + expected + " but was " + actual);
    }
}
