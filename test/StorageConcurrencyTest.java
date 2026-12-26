import module java.sql;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import airhacks.zdb.query.boundary.QueryStatements;
import airhacks.zdb.recovery.boundary.Databases;
import airhacks.zdb.schema.boundary.SchemaStatements;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection;
import airhacks.zdb.transactions.control.RunningWork;
import airhacks.zdb.transactions.control.Session;

void main() throws Exception {
    var databases = new Databases();
    var running = databases.startDatabase("storage-concurrency").running();
    try (var writer = DriverManager.getConnection("jdbc:zdb:memory:storage-concurrency");
            var reader = DriverManager.getConnection("jdbc:zdb:memory:storage-concurrency");
            var executor = Executors.newFixedThreadPool(2)) {
        run(writer, "CREATE TABLE T (V INT)");
        run(writer, "CREATE TABLE NAMED_BASE (V INT UNIQUE)");
        run(writer, "INSERT INTO T VALUES (1), (2)");
        writer.setAutoCommit(false);
        reader.setAutoCommit(false);
        run(writer, "INSERT INTO T VALUES (3)");
        run(writer, "UPDATE T SET V = 4 WHERE V = 1");
        run(writer, "DELETE FROM T WHERE V = 2");
        equal("[[3], [4]]", rows(writer, "SELECT V FROM T ORDER BY V"));
        equal("[[1], [2]]", rows(reader, "SELECT V FROM T ORDER BY V"));

        var journalEntered = new CountDownLatch(1);
        var finishJournal = new CountDownLatch(1);
        running.work().keepChangesIn(_ -> {
            journalEntered.countDown();
            await(finishJournal);
        });
        try {
            var committed = executor.submit(() -> {
                writer.commit();
                return null;
            });
            reached(journalEntered);
            var query = executor.submit(() -> rows(reader, "SELECT V FROM T ORDER BY V"));
            equal("[[1], [2]]", query.get(5, TimeUnit.SECONDS));
            finishJournal.countDown();
            committed.get(5, TimeUnit.SECONDS);
        } finally {
            finishJournal.countDown();
        }
        equal("[[3], [4]]", rows(reader, "SELECT V FROM T ORDER BY V"));

        running.work().keepChangesIn(_ -> {
            throw Rejection.Reason.STORAGE_FAILED.of();
        });
        run(writer, "INSERT INTO T VALUES (5)");
        run(writer, "CREATE TABLE FAILED_TABLE (V INT)");
        run(writer, "INSERT INTO FAILED_TABLE VALUES (6)");
        try {
            writer.commit();
            throw new AssertionError("journal failure was not reported");
        } catch (SQLException expected) {
            equal("XSLA4", expected.getSQLState());
        }
        equal("[[3], [4]]", rows(reader, "SELECT V FROM T ORDER BY V"));
        equal("[[3], [4], [5]]", rows(writer, "SELECT V FROM T ORDER BY V"));
        equal("[[6]]", rows(writer, "SELECT V FROM FAILED_TABLE"));
        try (var tables = reader.getMetaData().getTables(null, "APP", "FAILED_TABLE", null)) {
            equal(false, tables.next());
        }
        running.work().keepChangesIn(_ -> {});
        writer.rollback();
        equal("[[3], [4]]", rows(reader, "SELECT V FROM T ORDER BY V"));
        try (var tables = reader.getMetaData().getTables(null, "APP", "FAILED_TABLE", null)) {
            equal(false, tables.next());
        }

        var oldTable = running.definitions().seenBy(null).schema("APP").tables().get("T");
        var oldView = running.storedRows().view(oldTable, null);
        var oldDefinitions = running.definitions().seenBy(null);
        var oldGeneratedNames = oldDefinitions.generatedNames();
        if (oldGeneratedNames == 0) {
            throw new AssertionError("expected a generated constraint name");
        }
        run(writer, "CREATE TABLE NEW_TABLE (V INT UNIQUE)");
        equal(false, oldDefinitions.schema("APP").tables().containsKey("NEW_TABLE"));
        equal(oldGeneratedNames, running.definitions().seenBy(null).generatedNames());
        var publishing = new CountDownLatch(1);
        var finishPublication = new CountDownLatch(1);
        running.work().writer().orElseThrow().onEnd(() -> {
            publishing.countDown();
            await(finishPublication);
        });
        run(writer, "INSERT INTO NEW_TABLE VALUES (7)");
        run(writer, "UPDATE T SET V = 8 WHERE V = 3");
        try {
            var committed = executor.submit(() -> {
                writer.commit();
                return null;
            });
            reached(publishing);
            var readerStarted = new CountDownLatch(1);
            var query = executor.submit(() -> {
                readerStarted.countDown();
                return rows(reader, "SELECT V FROM NEW_TABLE");
            });
            reached(readerStarted);
            try {
                query.get(200, TimeUnit.MILLISECONDS);
                throw new AssertionError("reader captured a partially published state");
            } catch (TimeoutException expected) {
            }
            finishPublication.countDown();
            committed.get(5, TimeUnit.SECONDS);
            equal("[[7]]", query.get(5, TimeUnit.SECONDS));
        } finally {
            finishPublication.countDown();
        }
        var old = new ArrayList<Long>();
        oldView.entries().forEach(entry -> old.add((Long) entry.row().value(0)));
        equal(List.of(4L, 3L), old);
        equal("[[4], [8]]", rows(reader, "SELECT V FROM T ORDER BY V"));

        var cursorSession = new Session(running.work());
        cursorSession.chooseConfirmation(false);
        var cursors = new QueryStatements(cursorSession, running.definitions(), running.storedRows());
        run(writer, "UPDATE T SET V = 11 WHERE V = 4");
        var cursorStarted = new CountDownLatch(1);
        var cursorThread = new AtomicReference<Thread>();
        var opened = executor.submit(() -> {
            cursorThread.set(Thread.currentThread());
            cursorStarted.countDown();
            cursors.openCursor("C", "SELECT V FROM T WHERE V = ? FOR UPDATE", 11);
            return null;
        });
        try {
            reached(cursorStarted);
            awaitWriterWait(cursorThread.get(), opened);
            writer.commit();
            opened.get(5, TimeUnit.SECONDS);
            equal(List.of(11L), cursors.stepCursor("C").orElseThrow());
            equal(true, cursorSession.unit().orElseThrow().holdsWriterRole());
        } finally {
            writer.rollback();
            cursorSession.undo();
        }

        run(writer, "UPDATE T SET V = 12 WHERE V = 11");
        try (var jdbcCursor = reader.createStatement()) {
            jdbcCursor.setCursorName("JDBC_CURSOR");
            var jdbcStarted = new CountDownLatch(1);
            var jdbcThread = new AtomicReference<Thread>();
            var jdbcOpened = executor.submit(() -> {
                jdbcThread.set(Thread.currentThread());
                jdbcStarted.countDown();
                return jdbcCursor.executeQuery("SELECT V FROM T WHERE 10 / (V - 11) > 0 FOR UPDATE");
            });
            try {
                reached(jdbcStarted);
                awaitWriterWait(jdbcThread.get(), jdbcOpened);
                writer.commit();
                try (var result = jdbcOpened.get(5, TimeUnit.SECONDS)) {
                    equal(true, result.next());
                    equal(12L, result.getLong(1));
                    equal(false, result.next());
                }
            } finally {
                writer.rollback();
                reader.rollback();
            }
        }
    } finally {
        databases.stopDatabase(running);
    }
    contention();
    ddlAfterRollback();
    failedWriterWakesWaiter();
    failedWriterWaitsForConfirmation();
}

void failedWriterWaitsForConfirmation() throws Exception {
    var work = new RunningWork();
    var definitions = new Definitions();
    var schema = new SchemaStatements(definitions);
    var session = new Session(work);
    session.chooseConfirmation(false);
    var entered = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    var changed = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
        var snapshot = executor.submit(() -> work.betweenConfirmations(() -> {
            entered.countDown();
            await(finish);
            return null;
        }));
        reached(entered);
        var failed = executor.submit(() -> {
            try {
                session.run(unit -> {
                    schema.defineTable(unit, "CREATE TABLE S.A (V INT)");
                    changed.countDown();
                    throw new IllegalStateException("statement failed");
                });
            } catch (IllegalStateException expected) {
                equal("statement failed", expected.getMessage());
                return null;
            }
            throw new AssertionError("statement succeeded");
        });
        try {
            reached(changed);
            try {
                failed.get(200, TimeUnit.MILLISECONDS);
                throw new AssertionError("cleanup overlapped a confirmation snapshot");
            } catch (TimeoutException expected) {
            }
        } finally {
            finish.countDown();
        }
        snapshot.get(5, TimeUnit.SECONDS);
        failed.get(5, TimeUnit.SECONDS);
        equal(true, work.writer().isEmpty());
    } finally {
        finish.countDown();
        session.undo();
    }
}

void failedWriterWakesWaiter() throws Exception {
    var work = new RunningWork(Duration.ofSeconds(5));
    var definitions = new Definitions();
    var schema = new SchemaStatements(definitions);
    var first = new Session(work);
    var second = new Session(work);
    first.chooseConfirmation(false);
    second.chooseConfirmation(false);
    var changed = new CountDownLatch(1);
    var fail = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    var thread = new AtomicReference<Thread>();
    try (var executor = Executors.newFixedThreadPool(2)) {
        var failed = executor.submit(() -> {
            try {
                first.run(unit -> {
                    schema.defineTable(unit, "CREATE TABLE S.A (V INT)");
                    changed.countDown();
                    await(fail);
                    throw new IllegalStateException("statement failed");
                });
                throw new AssertionError("statement succeeded");
            } catch (IllegalStateException expected) {
                equal("statement failed", expected.getMessage());
            }
        });
        reached(changed);
        var waiting = executor.submit(() -> {
            thread.set(Thread.currentThread());
            started.countDown();
            second.run(unit -> schema.defineTable(unit, "CREATE TABLE S.B (V INT)"));
            return null;
        });
        try {
            reached(started);
            awaitWriterWait(thread.get(), waiting);
        } finally {
            fail.countDown();
        }
        failed.get(5, TimeUnit.SECONDS);
        waiting.get(5, TimeUnit.SECONDS);
        first.undo();
        equal(second.unit().orElseThrow(), work.writer().orElseThrow());
        second.confirm();
        equal(true, definitions.seenBy(null).schema("S").tables().containsKey("B"));
        equal(false, definitions.seenBy(null).schema("S").tables().containsKey("A"));
    } finally {
        fail.countDown();
        first.undo();
        second.undo();
    }
}

void ddlAfterRollback() throws Exception {
    var databases = new Databases();
    var running = databases.startDatabase("ddl-rollback").running();
    try (var writer = DriverManager.getConnection("jdbc:zdb:memory:ddl-rollback");
            var other = DriverManager.getConnection("jdbc:zdb:memory:ddl-rollback");
            var executor = Executors.newSingleThreadExecutor()) {
        run(writer, "CREATE TABLE T (V INT)");
        run(writer, "INSERT INTO T VALUES (42)");
        writer.setAutoCommit(false);
        other.setAutoCommit(false);

        afterRollback(writer, other, executor, "CREATE TABLE PENDING (V INT)", "DROP TABLE T");
        other.rollback();
        equal("[[42]]", rows(other, "SELECT V FROM T"));

        afterRollback(writer, other, executor, "CREATE TABLE PENDING (V INT)", "DROP TABLE T");
        other.commit();
        try (var tables = other.getMetaData().getTables(null, "APP", "T", null)) {
            equal(false, tables.next());
        }

        run(writer, "CREATE TABLE T (V INT)");
        writer.commit();
        afterRollback(writer, other, executor, "CREATE TABLE CREATED (V INT)", "CREATE TABLE CREATED (V INT)");
        other.commit();
        run(other, "INSERT INTO CREATED VALUES (7)");
        other.commit();
        equal("[[7]]", rows(other, "SELECT V FROM CREATED"));

        afterRollback(writer, other, executor, "CREATE TABLE PENDING (V INT)", "ALTER TABLE T ADD COLUMN W INT");
        other.commit();
        run(other, "INSERT INTO T (V, W) VALUES (1, 2)");
        other.commit();

        afterRollback(writer, other, executor, "DROP TABLE T", "CREATE VIEW V AS SELECT V FROM T");
        other.commit();
        equal("[[1]]", rows(other, "SELECT V FROM V"));
    } finally {
        databases.stopDatabase(running);
    }
}

void afterRollback(Connection writer, Connection other, java.util.concurrent.ExecutorService executor,
        String pending, String waiting) throws Exception {
    run(writer, pending);
    var started = new CountDownLatch(1);
    var thread = new AtomicReference<Thread>();
    var result = executor.submit(() -> {
        thread.set(Thread.currentThread());
        started.countDown();
        run(other, waiting);
        return null;
    });
    try {
        reached(started);
        awaitWriterWait(thread.get(), result);
    } finally {
        writer.rollback();
    }
    result.get(5, TimeUnit.SECONDS);
}

void awaitWriterWait(Thread thread, java.util.concurrent.Future<?> result) throws Exception {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (Arrays.stream(thread.getStackTrace())
            .noneMatch(frame -> frame.getClassName().equals(RunningWork.class.getName())
                    && frame.getMethodName().equals("waitUpTo"))) {
        if (result.isDone()) {
            result.get();
            throw new AssertionError("operation completed before the writer released its role");
        }
        if (System.nanoTime() >= deadline) {
            throw new AssertionError("operation did not wait for the writer");
        }
        Thread.sleep(5);
    }
}

void contention() throws Exception {
    var work = new RunningWork(Duration.ofMillis(100));
    var first = work.start();
    var second = work.start();
    first.reserveWriterRole();
    try (var executor = Executors.newSingleThreadExecutor()) {
        var attempted = new CountDownLatch(1);
        var result = executor.submit(() -> {
            attempted.countDown();
            try {
                second.reserveWriterRole();
                throw new AssertionError("second writer acquired the role");
            } catch (airhacks.zdb.transactions.control.Rejection expected) {
                return expected.sqlState();
            }
        });
        reached(attempted);
        equal("40XL1", result.get(5, TimeUnit.SECONDS));
    } finally {
        first.undo();
        second.undo();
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
            rows.add(List.of(result.getObject(1)));
        }
        return rows.toString();
    }
}

void reached(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("coordination timed out");
    }
}

void await(CountDownLatch latch) {
    try {
        reached(latch);
    } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(interrupted);
    }
}

void equal(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) {
        throw new AssertionError("expected " + expected + " but was " + actual);
    }
}
