import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;

void main() throws Exception {
    for (var count : List.of(1_000, 2_000, 10_000, 20_000, 100_000)) {
        insertion(count, false);
    }
    insertion(100_000, true);
    incrementalCommits();
}

void incrementalCommits() throws Exception {
    var databases = new Databases();
    var running = databases.startDatabase("complexity-commits").running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:complexity-commits");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (V INT)");
        connection.setAutoCommit(false);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?)")) {
            for (var index = 0; index < 1_000; index++) {
                insert.setInt(1, index);
                insert.executeUpdate();
                connection.commit();
            }
        }
        var stats = running.storedRows().statistics();
        if (stats.copiedPages() > 1_000 || stats.copiedRowReferences() > 256_000
                || stats.copiedDirectoryNodes() > 11_000) {
            throw new AssertionError("incremental commits exceeded bounded page work: " + stats);
        }
        equal("completed undo", 0L, stats.undoRecords());
        equal("completed edited pages", 0L, stats.retainedPageVersions());
        equal("full table materializations", 0L, stats.fullTableMaterializations());
    } finally {
        databases.stopDatabase(running);
    }
}

void insertion(int count, boolean rollback) throws Exception {
    var databases = new Databases();
    var name = "complexity-" + count + "-" + rollback;
    var running = databases.startDatabase(name).running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:" + name);
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (V INT)");
        connection.setAutoCommit(false);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?)")) {
            for (var row = 0; row < count; row++) {
                insert.setInt(1, row);
                insert.executeUpdate();
            }
        }
        var stats = running.storedRows().statistics();
        var pages = (count + 255L) / 256;
        equal("created pages", pages, stats.createdPages());
        equal("copied pages", 0L, stats.copiedPages());
        equal("copied references", 0L, stats.copiedRowReferences());
        equal("directory copies before ending", 0L, stats.copiedDirectoryNodes());
        equal("retained edited pages", pages, stats.retainedPageVersions());
        equal("undo records", (long) count, stats.undoRecords());
        equal("old row payloads", 0L, stats.undoPayloadRows());
        equal("full table materializations", 0L, stats.fullTableMaterializations());
        var unit = running.work().writer().orElseThrow();
        if (rollback) {
            connection.rollback();
        } else {
            connection.commit();
        }
        var ended = running.storedRows().statistics();
        equal("ended undo", 0L, ended.undoRecords());
        equal("ended unit undo stack", 0L, unit.position());
        equal("ended undo payload", 0L, ended.undoPayloadRows());
        equal("ended page versions", 0L, ended.retainedPageVersions());
        equal("directory copies at ending", rollback ? 0 : pages * 11, ended.copiedDirectoryNodes());
        try (var result = statement.executeQuery("SELECT COUNT(*) FROM T")) {
            if (!result.next()) {
                throw new AssertionError("COUNT returned no row");
            }
            equal("final row count", rollback ? 0L : (long) count, result.getLong(1));
        }
    } finally {
        databases.stopDatabase(running);
    }
}

void equal(String subject, long expected, long actual) {
    if (expected != actual) {
        throw new AssertionError(subject + ": expected " + expected + " but was " + actual);
    }
}
