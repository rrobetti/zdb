import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;

void main() throws Exception {
    for (var count : List.of(1_000, 2_000, 10_000, 20_000, 100_000)) {
        insertion(count, false);
    }
    insertion(100_000, true);
    incrementalCommits();
    primaryKeyMembershipIsIncremental();
    foreignKeyLookupsAreTargeted();
    for (var unrelated : List.of(0, 100, 1_000)) {
        unrelatedConstraints(unrelated);
    }
    long perThousand = 0;
    for (var size : List.of(1_000, 2_000, 10_000)) {
        var visits = cascadingDeletes(size);
        if (perThousand == 0) {
            perThousand = visits;
        } else {
            equal("cascade delta scaling", perThousand * size, visits * 1_000);
        }
    }
}

void unrelatedConstraints(int count) throws Exception {
    var databases = new Databases();
    var name = "complexity-unrelated-" + count;
    var running = databases.startDatabase(name).running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:" + name);
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE TARGET (ID INT PRIMARY KEY)");
        statement.executeUpdate("CREATE TABLE OTHER_PARENT (ID INT PRIMARY KEY)");
        for (var index = 0; index < count; index++) {
            statement.executeUpdate("CREATE TABLE U" + index + " (ID INT PRIMARY KEY, P INT, CONSTRAINT F"
                    + index + " FOREIGN KEY (P) REFERENCES OTHER_PARENT (ID))");
        }
        var before = running.storedRows().statistics();
        for (var index = 0; index < 10; index++) {
            statement.executeUpdate("INSERT INTO TARGET VALUES (" + index + ")");
        }
        var after = running.storedRows().statistics();
        equal("DML reconciliations", 0L, after.indexReconciliations() - before.indexReconciliations());
        equal("DML reconciliation tables", 0L, after.reconciliationTables() - before.reconciliationTables());
        equal("DML reconciliation definitions", 0L, after.reconciliationConstraints() - before.reconciliationConstraints());
        equal("DML unrelated relationship visits", 0L, after.relationshipVisits() - before.relationshipVisits());
        equal("DML index rebuilds", 0L, after.constraintIndexRebuilds() - before.constraintIndexRebuilds());
        equal("DML exact lookups", 10L, after.exactKeyLookups() - before.exactKeyLookups());
    } finally {
        databases.stopDatabase(running);
    }
}

long cascadingDeletes(int count) throws Exception {
    var databases = new Databases();
    var name = "complexity-cascade-" + count;
    var running = databases.startDatabase(name).running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:" + name);
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE P (ID INT PRIMARY KEY)");
        statement.executeUpdate("CREATE TABLE C (ID INT PRIMARY KEY, P INT, "
                + "CONSTRAINT FK FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE)");
        connection.setAutoCommit(false);
        for (var start = 0; start < count; start += 1_000) {
            var parents = new StringJoiner(", ", "INSERT INTO P VALUES ", "");
            var children = new StringJoiner(", ", "INSERT INTO C VALUES ", "");
            for (var id = start; id < Math.min(start + 1_000, count); id++) {
                parents.add("(" + id + ")");
                children.add("(" + id + ", " + id + ")");
            }
            statement.executeUpdate(parents.toString());
            statement.executeUpdate(children.toString());
        }
        connection.commit();
        var savepoint = connection.setSavepoint("BEFORE_DELETE");
        var before = running.storedRows().statistics();
        equal("deleted parents", count, statement.executeUpdate("DELETE FROM P"));
        var after = running.storedRows().statistics();
        equal("reverse candidates", 3L * count, after.reverseRowsVisited() - before.reverseRowsVisited());
        equal("cascade reconciliations", 0L, after.indexReconciliations() - before.indexReconciliations());
        equal("cascade rebuilds", 0L, after.constraintIndexRebuilds() - before.constraintIndexRebuilds());
        var visits = after.deltaEntriesExamined() - before.deltaEntriesExamined();
        if (visits > 40L * count) {
            throw new AssertionError("cascade delta work not linear: " + count + " rows, " + visits + " visits");
        }
        connection.rollback(savepoint);
        try (var rows = statement.executeQuery("SELECT COUNT(*) FROM C")) {
            rows.next();
            equal("savepoint restores children", count, rows.getLong(1));
        }
        statement.executeUpdate("DELETE FROM P");
        connection.rollback();
        try (var rows = statement.executeQuery("SELECT COUNT(*) FROM C")) {
            rows.next();
            equal("rollback restores children", count, rows.getLong(1));
        }
        return visits;
    } finally {
        databases.stopDatabase(running);
    }
}

void foreignKeyLookupsAreTargeted() throws Exception {
    var databases = new Databases();
    var name = "complexity-foreign-key";
    var running = databases.startDatabase(name).running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:" + name);
            var statement = connection.createStatement();
            var child = connection.prepareStatement("INSERT INTO C VALUES (?, 1)")) {
        statement.executeUpdate("CREATE TABLE P (ID INT PRIMARY KEY)");
        statement.executeUpdate("CREATE TABLE C (ID INT PRIMARY KEY, P INT, "
                + "CONSTRAINT FK FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE)");
        statement.executeUpdate("INSERT INTO P VALUES (1), (2)");
        for (var row = 0; row < 500; row++) {
            child.setInt(1, row);
            child.executeUpdate();
        }
        var before = running.storedRows().statistics().reverseRowsVisited();
        statement.executeUpdate("DELETE FROM P WHERE ID = 2");
        var unreferenced = running.storedRows().statistics().reverseRowsVisited();
        equal("unrelated child rows visited", 0L, unreferenced - before);
        statement.executeUpdate("DELETE FROM P WHERE ID = 1");
        var referenced = running.storedRows().statistics().reverseRowsVisited();
        if (referenced - unreferenced < 500) {
            throw new AssertionError("reverse index did not visit the affected children: "
                    + (referenced - unreferenced));
        }
        try (var result = statement.executeQuery("SELECT COUNT(*) FROM C")) {
            result.next();
            equal("cascaded child rows", 0L, result.getLong(1));
        }
    } finally {
        databases.stopDatabase(running);
    }
}

void primaryKeyMembershipIsIncremental() throws Exception {
    var databases = new Databases();
    var name = "complexity-primary-key";
    var running = databases.startDatabase(name).running();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:" + name);
            var statement = connection.createStatement();
            var insert = connection.prepareStatement("INSERT INTO T VALUES (?)")) {
        statement.executeUpdate("CREATE TABLE T (ID INT PRIMARY KEY, CONSTRAINT NONNEGATIVE CHECK (ID >= 0))");
        connection.setAutoCommit(false);
        var before = running.storedRows().statistics();
        for (var row = 0; row < 10_000; row++) {
            insert.setInt(1, row);
            insert.executeUpdate();
        }
        var changed = running.storedRows().statistics();
        equal("primary-key exact lookups", 10_000L, changed.exactKeyLookups() - before.exactKeyLookups());
        equal("primary-key exact inserts", 10_000L, changed.exactKeyInsertions() - before.exactKeyInsertions());
        equal("ordinary DML index rebuilds", 0L,
                changed.constraintIndexRebuilds() - before.constraintIndexRebuilds());
        equal("row-local check evaluations", 10_000L, changed.checkEvaluations() - before.checkEvaluations());
        var lookupsBefore = running.storedRows().statistics();
        try (var found = statement.executeQuery("SELECT ID FROM T WHERE ID = 4321")) {
            if (!found.next() || found.getInt(1) != 4321 || found.next()) {
                throw new AssertionError("primary-key index did not return one row");
            }
        }
        try (var missing = statement.executeQuery("SELECT ID FROM T WHERE ID = 20000")) {
            if (missing.next()) throw new AssertionError("missing key returned a row");
        }
        var lookupsAfter = running.storedRows().statistics();
        equal("physical index lookups", 2L,
                lookupsAfter.physicalIndexLookups() - lookupsBefore.physicalIndexLookups());
        equal("primary-key candidate row IDs", 1L,
                lookupsAfter.candidateRowIds() - lookupsBefore.candidateRowIds());
        equal("primary-key query full scans", 0L,
                lookupsAfter.fullTableScans() - lookupsBefore.fullTableScans());
        connection.commit();
    } finally {
        databases.stopDatabase(running);
    }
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
