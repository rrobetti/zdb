import module java.sql;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import airhacks.zdb.query.control.QuestionReader;
import airhacks.zdb.recovery.boundary.Databases;

void main() throws Exception {
    var databases = new Databases();
    var running = databases.startDatabase("physical-visibility").running();
    try (var writer = DriverManager.getConnection("jdbc:zdb:memory:physical-visibility");
            var statement = writer.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (ID INT PRIMARY KEY, V INT)");
        statement.executeUpdate("INSERT INTO T VALUES (100, 1)");
        var oldTable = running.definitions().seenBy(null).schema("APP").tables().get("T");
        var oldRows = running.work().betweenPublications(() -> running.storedRows().seenBy(null));
        var oldCondition = QuestionReader.of("ID = 100").wholeExpression();
        writer.setAutoCommit(false);
        statement.executeUpdate("UPDATE T SET ID = 200 WHERE ID = 100");
        for (var workers : List.of(1, 2, 4, 8)) {
            var ready = new CountDownLatch(workers);
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(workers)) {
                var tasks = new ArrayList<java.util.concurrent.Future<?>>();
                for (var i = 0; i < workers; i++) {
                    tasks.add(pool.submit(() -> {
                        try (var reader = DriverManager.getConnection("jdbc:zdb:memory:physical-visibility");
                                var query = reader.createStatement()) {
                            ready.countDown();
                            if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                            for (var attempt = 0; attempt < 20; attempt++) {
                                equal("old committed key", 1, count(query, "SELECT COUNT(*) FROM T WHERE ID = 100"));
                                equal("uncommitted key", 0, count(query, "SELECT COUNT(*) FROM T WHERE ID = 200"));
                            }
                        }
                        return null;
                    }));
                }
                if (!ready.await(10, TimeUnit.SECONDS)) throw new AssertionError("reader startup timeout");
                start.countDown();
                for (var task : tasks) task.get(30, TimeUnit.SECONDS);
            }
        }
        equal("writer sees new key", 1, count(statement, "SELECT COUNT(*) FROM T WHERE ID = 200"));
        writer.commit();
        var oldIds = oldRows.indexedRows(oldTable, null, oldCondition, List.of());
        equal("old snapshot index", 1, oldIds.size());
        equal("old snapshot row", 100, ((Number) oldRows.get(oldIds.getFirst(), null).values().getFirst()).longValue());
        equal("new committed key", 1, count(statement, "SELECT COUNT(*) FROM T WHERE ID = 200"));
        equal("old key after commit", 0, count(statement, "SELECT COUNT(*) FROM T WHERE ID = 100"));
        statement.executeUpdate("UPDATE T SET ID = 300 WHERE ID = 200");
        running.work().keepChangesIn(_ -> {
            throw airhacks.zdb.schema.control.Rejection.Reason.STORAGE_FAILED.of();
        });
        try {
            writer.commit();
            throw new AssertionError("journal failure was not reported");
        } catch (SQLException expected) {
            if (!"XSLA4".equals(expected.getSQLState())) throw expected;
        }
        try (var reader = DriverManager.getConnection("jdbc:zdb:memory:physical-visibility");
                var query = reader.createStatement()) {
            equal("journal failure retains committed root", 1, count(query, "SELECT COUNT(*) FROM T WHERE ID = 200"));
            equal("journal failure hides private root", 0, count(query, "SELECT COUNT(*) FROM T WHERE ID = 300"));
            equal("writer retains private root", 1, count(statement, "SELECT COUNT(*) FROM T WHERE ID = 300"));
            running.work().keepChangesIn(_ -> {});
            writer.commit();
            equal("retry publishes root", 1, count(query, "SELECT COUNT(*) FROM T WHERE ID = 300"));
        }
        for (var id = 1_000; id < 1_128; id++) {
            statement.executeUpdate("INSERT INTO T VALUES (" + id + ", 1)");
        }
        writer.commit();
        statement.executeUpdate("DELETE FROM T WHERE ID >= 1000");
        writer.commit();
        var afterSplitsAndMerges = oldRows.indexedRows(oldTable, null, oldCondition, List.of());
        equal("old snapshot after splits and merges", 1, afterSplitsAndMerges.size());
        equal("old row after splits and merges", 100,
                ((Number) oldRows.get(afterSplitsAndMerges.getFirst(), null).values().getFirst()).longValue());
        var startReplacement = new CountDownLatch(1);
        var replacementFinished = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var concurrentReader = pool.submit(() -> {
                try (var reader = DriverManager.getConnection("jdbc:zdb:memory:physical-visibility");
                        var query = reader.createStatement()) {
                    startReplacement.countDown();
                    while (replacementFinished.getCount() != 0) {
                        equal("committed row during replacement", 1,
                                count(query, "SELECT COUNT(*) FROM T WHERE ID = 300"));
                        equal("private row during replacement", 0,
                                count(query, "SELECT COUNT(*) FROM T WHERE ID = 400"));
                    }
                }
                return null;
            });
            try {
                if (!startReplacement.await(10, TimeUnit.SECONDS)) throw new AssertionError("replacement reader timeout");
                statement.executeUpdate("DELETE FROM T");
                for (var id = 400; id < 528; id++) {
                    statement.executeUpdate("INSERT INTO T VALUES (" + id + ", 2)");
                }
            } finally {
                replacementFinished.countDown();
            }
            concurrentReader.get(30, TimeUnit.SECONDS);
        }
        writer.rollback();
        equal("replacement rollback", 1, count(statement, "SELECT COUNT(*) FROM T WHERE ID = 300"));
    } finally {
        databases.stopDatabase(running);
    }
}

long count(Statement statement, String sql) throws SQLException {
    try (var result = statement.executeQuery(sql)) {
        if (!result.next()) throw new AssertionError("missing count");
        return result.getLong(1);
    }
}

void equal(String subject, long expected, long actual) {
    if (expected != actual) throw new AssertionError(subject + ": expected " + expected + " but was " + actual);
}
