import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;

void main() throws Exception {
    for (var size : List.of(1_000, 10_000, 100_000)) verify(size);
}

void verify(int size) throws Exception {
    var databases = new Databases();
    var name = "physical-complexity-" + size;
    var running = databases.startDatabase(name).running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:" + name);
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (ID INT PRIMARY KEY, V INT)");
        statement.executeUpdate("CREATE INDEX T_V ON T (V)");
        connection.setAutoCommit(false);
        for (var first = 0; first < size; first += 1_000) {
            var insert = new StringJoiner(", ", "INSERT INTO T VALUES ", "");
            for (var id = first; id < Math.min(size, first + 1_000); id++) insert.add("(" + id + ", 0)");
            statement.executeUpdate(insert.toString());
            connection.commit();
        }
        var before = running.storedRows().statistics();
        running.work().betweenPublications(() -> running.storedRows().seenBy(null));
        var captured = running.storedRows().statistics();
        equal("snapshot count", 1, captured.indexSnapshotCaptures() - before.indexSnapshotCaptures());
        equal("snapshot visits", 0, captured.indexPageVisits() - before.indexPageVisits());
        equal("snapshot copies", 0, captured.indexPagesCreated() - before.indexPagesCreated());
        equal("point hit", 1, count(statement, "SELECT COUNT(*) FROM T WHERE ID = 500"));
        equal("point miss", 0, count(statement, "SELECT COUNT(*) FROM T WHERE ID = -1"));
        equal("narrow range", 3, count(statement, "SELECT COUNT(*) FROM T WHERE ID BETWEEN 500 AND 502"));
        var after = running.storedRows().statistics();
        equal("indexed query count", 3, after.physicalIndexLookups() - captured.physicalIndexLookups());
        equal("query page copies", 0, after.indexPagesCreated() - captured.indexPagesCreated());
        equal("query index rebuilds", 0, after.constraintIndexRebuilds() - captured.constraintIndexRebuilds());
        equal("query full scans", 0, after.fullTableScans() - captured.fullTableScans());
        if (after.indexPageVisits() - captured.indexPageVisits() > 100) {
            throw new AssertionError("excessive indexed query visits for " + size);
        }
        equal("query candidates", 4, after.candidateRowIds() - captured.candidateRowIds());
        equal("scan result", 1, count(statement, "SELECT COUNT(*) FROM T WHERE ID + 0 = 500"));
        var scanned = running.storedRows().statistics();
        equal("reader full scan", 1, scanned.fullTableScans() - after.fullTableScans());
        equal("reader rows examined", size, scanned.rowsExamined() - after.rowsExamined());
        equal("update", 1, statement.executeUpdate("UPDATE T SET ID = " + size + " WHERE ID = 500"));
        var updated = running.storedRows().statistics();
        var copied = updated.indexPagesCreated() - scanned.indexPagesCreated();
        var entries = updated.indexEntriesCopied() - scanned.indexEntriesCopied();
        if (copied > 32 || entries > 1_024) {
            throw new AssertionError("unbounded update copies: " + copied + " pages, " + entries + " entries");
        }
        connection.commit();
        var committed = running.storedRows().statistics();
        equal("commit index copies", 0, committed.indexPagesCreated() - updated.indexPagesCreated());
        equal("commit index rebuilds", 0, committed.constraintIndexRebuilds() - updated.constraintIndexRebuilds());
    } finally {
        databases.stopDatabase(running);
    }
}

long count(Statement statement, String sql) throws SQLException {
    try (var rows = statement.executeQuery(sql)) {
        if (!rows.next()) throw new AssertionError("missing count");
        return rows.getLong(1);
    }
}

void equal(String subject, long expected, long actual) {
    if (expected != actual) throw new AssertionError(subject + ": expected " + expected + " but was " + actual);
}
