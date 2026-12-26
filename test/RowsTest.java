import static airhacks.zdb.rows.Requirement.Rn.*;
import airhacks.zdb.query.boundary.QueryStatements;
import airhacks.zdb.query.control.OpenCursors;
import airhacks.zdb.recovery.boundary.Databases;
import airhacks.zdb.recovery.control.RunningDatabase;
import airhacks.zdb.rows.Requirement.Rn;
import airhacks.zdb.rows.control.Outcome;
import airhacks.zdb.rows.boundary.RowStatements;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.boundary.SchemaStatements;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection;
import airhacks.zdb.transactions.boundary.TransactionStatements;
import airhacks.zdb.transactions.control.RunningWork;
import airhacks.zdb.transactions.control.Session;
import airhacks.zdb.transactions.entity.UnitOfWork;

static final String OK = "OK";
static final String OFF = "AUTOCOMMIT OFF";
static final String P = "CREATE TABLE P (ID INT NOT NULL PRIMARY KEY, NAME VARCHAR(5) DEFAULT 'none')";
static final String NO_VALUE = "23502";
static final String NO_SUCH_ROW = "23503";
static final String SHARED_KEY = "23505";
static final String SYNTAX = "42X01";
static final String NO_ROW_FOUND = "02000: No row was found for FETCH, UPDATE or DELETE; or the result of a query is an empty table.";
static final String P_ROWS = "INSERT INTO P VALUES (1, 'a'), (2, 'b'), (3, 'c')";
static final List<String> UNFINISHED = List.of(P, P_ROWS, OFF, "INSERT INTO P VALUES (4, 'd')", "UPDATE P SET NAME = 'x' WHERE ID = 1",
        "DELETE FROM P WHERE ID = 2");
static final String OPEN_C = "OPEN C SELECT ID, NAME FROM P FOR UPDATE";
static final String NO_CURRENT_ROW = "24000";
static final String NO_SUCH_CURSOR = "42X30";

record Client(Session session, TransactionStatements transactions, SchemaStatements schema, RowStatements rows,
        QueryStatements query) {

    static Client of(Database database) {
        var session = new Session(database.work());
        var cursors = new OpenCursors();
        return new Client(session, new TransactionStatements(session, database.definitions()),
                new SchemaStatements(database.definitions()), new RowStatements(database.definitions(), database.stored(), cursors),
                new QueryStatements(session, database.definitions(), database.stored(), cursors));
    }

    /// The answer of a statement: the number of rows for a statement of `rows`, OK for any other.
    String run(String sql) {
        var words = sql.strip().toUpperCase().split("\\s+");
        return switch (words[0]) {
            case "INSERT" -> rows(session.ask(unit -> rows.addRows(unit, sql)));
            case "UPDATE" -> rows(session.ask(unit -> sql.toUpperCase().contains("CURRENT OF")
                    ? rows.changeCurrentRow(unit, sql) : rows.changeRows(unit, sql)));
            case "DELETE" -> rows(session.ask(unit -> sql.toUpperCase().contains("CURRENT OF")
                    ? rows.removeCurrentRow(unit, sql) : rows.removeRows(unit, sql)));
            case "TRUNCATE" -> rows(session.ask(unit -> rows.emptyTable(unit, sql)));
            case "OPEN", "STEP", "CLOSE" -> cursor(words, sql);
            default -> other(words, sql);
        };
    }

    /// The number of rows, then each note that came with it.
    static String rows(Outcome outcome) {
        return Stream.concat(Stream.of(outcome.rows() + " rows"), outcome.notes().stream().map(note -> note.sqlState() + ": " + note.text()))
                .collect(Collectors.joining(", "));
    }

    /// A cursor has no SQL of its own here: OPEN name question, STEP name, CLOSE name.
    String cursor(String[] words, String sql) {
        switch (words[0]) {
            case "OPEN" -> query.openCursor(words[1], sql.strip().substring("OPEN ".length() + words[1].length()));
            case "STEP" -> {
                return query.stepCursor(words[1]).map(String::valueOf).orElse("no more rows");
            }
            default -> query.closeCursor(words[1]);
        }
        return OK;
    }

    String other(String[] words, String sql) {
        switch (words[0] + " " + words[1]) {
            case "AUTOCOMMIT OFF" -> transactions.chooseConfirmation(sql);
            case "COMMIT WORK" -> transactions.confirmWork(sql);
            case "ROLLBACK WORK" -> transactions.undoWork(sql);
            case "CREATE TABLE" -> session.run(unit -> schema.defineTable(unit, sql));
            case "DROP TABLE" -> session.run(unit -> schema.removeTable(unit, sql));
            case "CREATE VIEW" -> session.run(unit -> schema.defineView(unit, sql));
            case "CREATE UNIQUE" -> session.run(unit -> schema.defineIndex(unit, sql));
            default -> throw new IllegalArgumentException("no operation for: " + sql);
        }
        return OK;
    }

    String outcome(String sql) {
        try {
            return run(sql);
        } catch (Rejection rejection) {
            return rejection.sqlState();
        } catch (airhacks.zdb.transactions.control.Rejection rejection) {
            return rejection.sqlState();
        }
    }

    String rejection(String sql) {
        try {
            return run(sql);
        } catch (Rejection rejection) {
            return rejection.toString();
        }
    }
}

record Database(Definitions definitions, RunningWork work, StoredRows stored, Map<String, Client> clients) {

    static Database create() {
        return new Database(new Definitions(), new RunningWork(), new StoredRows(), new HashMap<>());
    }

    static Database of(RunningDatabase running) {
        return new Database(running.definitions(), running.work(), running.storedRows(), new HashMap<>());
    }

    Client client(String name) {
        return clients.computeIfAbsent(name, _ -> Client.of(this));
    }

    /// The rows of a table as the unit of work of the client sees them.
    List<List<Object>> rowsSeenBy(String client, String table) {
        return client(client).session().ask(unit -> rows(unit, table));
    }

    List<List<Object>> rows(UnitOfWork unit, String tableName) {
        var table = definitions.seenBy(unit).schema(Definitions.DEFAULT_SCHEMA).tables().get(tableName);
        return stored.of(table, unit).stream().map(Row::values).toList();
    }

    boolean isWriter(String client) {
        return client(client).session().unit().map(UnitOfWork::holdsWriterRole).orElse(false);
    }
}

sealed interface Step {
}

record Run(String client, String statement, String outcome) implements Step {
}

record Check(String subject, Function<Database, Object> actual, Object expected) implements Step {
}

record Case(Rn req, List<Step> steps) {

    Case(Rn req, Step... steps) {
        this(req, List.of(steps));
    }
}

static Step a(String statement) {
    return new Run("A", statement, OK);
}

static Step a(String statement, int rows) {
    return new Run("A", statement, rows == 0 && !statement.startsWith("TRUNCATE") ? "0 rows, " + NO_ROW_FOUND : rows + " rows");
}

static Step stepped(String cursor, String row) {
    return new Run("A", "STEP " + cursor, row);
}

static Step aRejected(String statement, String sqlState) {
    return new Run("A", statement, sqlState);
}

static Step shows(String table, List<?>... rows) {
    return seenBy("A", table, rows);
}

static Step seenBy(String client, String table, List<?>... rows) {
    return new Check("rows of %s seen by %s".formatted(table, client), database -> database.rowsSeenBy(client, table), List.of(rows));
}

static Step writer(String client, boolean expected) {
    return new Check("writer role of " + client, database -> database.isWriter(client), expected);
}

static Step rejection(String statement, String expected) {
    return new Check("rejection of `%s`".formatted(statement), database -> database.client("A").rejection(statement), expected);
}

static Step afterStop(String table, List<String> statements, List<?>... rows) {
    return new Check("rows of %s after a stop and a start".formatted(table), _ -> rowsAfterStop(table, statements), List.of(rows));
}

static Step afterCrash(String table, List<String> statements, List<?>... rows) {
    return new Check("rows of %s after an end without a stop".formatted(table), _ -> rowsAfterCrash(table, statements), List.of(rows));
}

static Path emptyPlace() {
    try {
        return Files.createTempDirectory("zdb-rows-").resolve("db");
    } catch (IOException failure) {
        throw new UncheckedIOException(failure);
    }
}

/// The application runs the statements, stops the database, and starts it again.
static Object rowsAfterStop(String table, List<String> statements) {
    var place = emptyPlace();
    var databases = new Databases();
    var running = databases.startDatabase(place).running();
    var client = Database.of(running).client("A");
    var failed = statements.stream().filter(sql -> !client.outcome(sql).matches("OK|\\d+ rows")).toList();
    databases.stopDatabase(running);
    return failed.isEmpty() ? Database.of(databases.startDatabase(place).running()).rowsSeenBy("A", table) : failed;
}

/// Another application runs the statements and ends without a stop; this application then starts the database.
static Object rowsAfterCrash(String table, List<String> statements) {
    var place = emptyPlace();
    var command = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), "-ea", "--source", "25",
            "--class-path", System.getProperty("java.class.path"), "test/OtherApplication.java", place.toString()));
    command.addAll(statements);
    command.add("HALT");
    try {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var said = process.inputReader().readLine();
        process.waitFor();
        return "ready".equals(said) ? Database.of(new Databases().startDatabase(place).running()).rowsSeenBy("A", table) : String.valueOf(said);
    } catch (IOException failure) {
        throw new UncheckedIOException(failure);
    } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        return "interrupted";
    }
}

static List<Object> row(Object... values) {
    return Arrays.asList(values);
}

void main() {
    for (var c : cases()) {
        var database = Database.create();
        for (var step : c.steps()) {
            verify(c, step, database);
        }
    }
}

static void verify(Case c, Step step, Database database) {
    switch (step) {
        case Run run -> {
            var outcome = database.client(run.client()).outcome(run.statement());
            assert run.outcome().equals(outcome) : failure(c, "%s: `%s`".formatted(run.client(), run.statement()), run.outcome(), outcome);
        }
        case Check check -> {
            var actual = check.actual().apply(database);
            assert check.expected().equals(actual) : failure(c, check.subject(), check.expected(), actual);
        }
    }
}

static String failure(Case c, String subject, Object expected, Object actual) {
    return "%s — %s — %s expected %s but was %s".formatted(c.req(), c.req().statement(), subject, expected, actual);
}

static List<Case> cases() {
    return Stream.of(addRows(), definition(), changeRows(), removeRows(), emptyTable(), answers(), unitOfWork(), withQuery(), currentRow())
            .flatMap(List::stream).toList();
}

static List<Case> addRows() {
    return List.of(
        new Case(R1_1, a(P), a(OFF), a("INSERT INTO P VALUES (1, 'a'), (2, 'b')", 2), a("INSERT INTO APP.P (NAME, ID) VALUES ('c', 3)", 1),
            shows("P", row(1L, "a"), row(2L, "b"), row(3L, "c")), a("COMMIT WORK"), seenBy("B", "P", row(1L, "a"), row(2L, "b"), row(3L, "c"))),
        new Case(R1_2, a(P), a("INSERT INTO P (ID) VALUES (1)", 1), a("CREATE TABLE Q (A INT, B INT DEFAULT -7, C INT)"),
            a("INSERT INTO Q (A) VALUES 5", 1), shows("P", row(1L, "none")), shows("Q", row(5L, -7L, null))),
        new Case(R1_3, a("CREATE TABLE N (ID INT GENERATED ALWAYS AS IDENTITY, NAME VARCHAR(5))"),
            a("INSERT INTO N (NAME) VALUES ('a'), ('b')", 2), a("INSERT INTO N (NAME) VALUES ('c')", 1),
            shows("N", row(1L, "a"), row(2L, "b"), row(3L, "c"))),
        new Case(R1_4, a(P), a("CREATE TABLE N (ID INT GENERATED ALWAYS AS IDENTITY, NAME VARCHAR(5))"),
            a("INSERT INTO P VALUES (1, DEFAULT)", 1), a("INSERT INTO N VALUES (DEFAULT, 'a')", 1),
            shows("P", row(1L, "none")), shows("N", row(1L, "a"))),
        new Case(R1_6, a("CREATE TABLE N (ID INT GENERATED ALWAYS AS IDENTITY, NAME VARCHAR(5))"),
            a("CREATE TABLE M (ID INT GENERATED BY DEFAULT AS IDENTITY, NAME VARCHAR(5))"),
            aRejected("INSERT INTO N VALUES (7, 'a')", "42Z23"), a("INSERT INTO M VALUES (7, 'a')", 1),
            a("INSERT INTO M (NAME) VALUES ('b')", 1), shows("N"), shows("M", row(7L, "a"), row(1L, "b"))),
        new Case(R1_7, a(P), aRejected("INSERT INTO P VALUES (1, 'a', 2)", "42802"), aRejected("INSERT INTO P (ID) VALUES (1, 'a')", "42802"),
            aRejected("INSERT INTO P (NOPE) VALUES (1)", "42X14"), aRejected("INSERT INTO P (ID, ID) VALUES (1, 2)", "42X13"),
            aRejected("INSERT P VALUES (1)", SYNTAX), aRejected("INSERT INTO P VALUES (1, 'a'", SYNTAX), shows("P")));
}

static List<Case> definition() {
    var child = "CREATE TABLE C (ID INT, P INT, CONSTRAINT F FOREIGN KEY (P) REFERENCES P (ID))";
    return List.of(
        new Case(R2_1, a(P), aRejected("INSERT INTO P VALUES (NULL, 'a')", NO_VALUE), aRejected("INSERT INTO P (NAME) VALUES ('a')", NO_VALUE),
            a("INSERT INTO P VALUES (1, 'a')", 1), aRejected("UPDATE P SET ID = NULL", NO_VALUE), shows("P", row(1L, "a"))),
        new Case(R2_2, a(P), a("CREATE TABLE K (A INT, B INT, CONSTRAINT U UNIQUE (A, B))"), a("INSERT INTO P VALUES (1, 'a')", 1),
            aRejected("INSERT INTO P VALUES (1, 'b')", SHARED_KEY), aRejected("INSERT INTO P VALUES (2, 'b'), (2, 'c')", SHARED_KEY),
            a("INSERT INTO P VALUES (2, 'b')", 1), aRejected("UPDATE P SET ID = 3", SHARED_KEY),
            a("INSERT INTO K VALUES (1, 1), (1, 2), (1, NULL), (1, NULL)", 4), aRejected("INSERT INTO K VALUES (1, 2)", SHARED_KEY),
            shows("P", row(1L, "a"), row(2L, "b"))),
        new Case(R2_3, a("CREATE TABLE K (A INT, B INT)"), a("CREATE UNIQUE INDEX I ON K (A)"), a("INSERT INTO K VALUES (1, 1)", 1),
            aRejected("INSERT INTO K VALUES (1, 2)", SHARED_KEY), a("INSERT INTO K VALUES (2, 1)", 1),
            aRejected("UPDATE K SET A = 5", SHARED_KEY), shows("K", row(1L, 1L), row(2L, 1L))),
        new Case(R2_3, a("CREATE TABLE K (A INT PRIMARY KEY)"), a("INSERT INTO K VALUES (1), (2)", 2),
            a("UPDATE K SET A = 3 - A", 2), shows("K", row(2L), row(1L))),
        new Case(R2_3, a("CREATE TABLE K (A INT)"), a("INSERT INTO K VALUES (1), (1)", 2),
            aRejected("CREATE UNIQUE INDEX I ON K (A)", SHARED_KEY), a("INSERT INTO K VALUES (2)", 1)),
        new Case(R2_3, a("CREATE TABLE K (A VARCHAR(8))"), a("CREATE UNIQUE INDEX I ON K (A)"),
            a("INSERT INTO K VALUES ('Aa'), ('BB')", 2), aRejected("INSERT INTO K VALUES ('Aa')", SHARED_KEY),
            shows("K", row("Aa"), row("BB"))),
        new Case(R2_4, a(P), a(child), a("INSERT INTO P VALUES (1, 'a')", 1), aRejected("INSERT INTO C VALUES (1, 2)", NO_SUCH_ROW),
            a("INSERT INTO C VALUES (1, 1), (2, NULL)", 2), aRejected("UPDATE C SET P = 9", NO_SUCH_ROW),
            shows("C", row(1L, 1L), row(2L, null))),
        new Case(R2_6, a("CREATE TABLE K (A INT NOT NULL, CONSTRAINT PK PRIMARY KEY (A))"), a("INSERT INTO K VALUES (1)", 1),
            rejection("INSERT INTO K VALUES (1)", "ERROR 23505: The statement was aborted because it would have caused a duplicate key value in a unique or primary key constraint or unique index identified by 'PK' defined on 'K'."),
            rejection("INSERT INTO K VALUES (NULL)", "ERROR 23502: Column 'A'  cannot accept a NULL value.")),
        new Case(R2_7, a("CREATE TABLE V (W INT, D DECIMAL(5,2), F DOUBLE, C CHAR(4), S VARCHAR(3), B BOOLEAN, T DATE)"),
            a("INSERT INTO V VALUES (1.9, 5, 2, 'ab', 'abc  ', TRUE, '2026-12-17')", 1),
            shows("V", row(1L, new BigDecimal("5.00"), 2.0, "ab  ", "abc", true, LocalDate.of(2026, 12, 17)))),
        new Case(R2_8, a("CREATE TABLE V (W SMALLINT, D DECIMAL(5,2), C CHAR(4), S VARCHAR(3), T DATE)"),
            aRejected("INSERT INTO V (W) VALUES (40000)", "22003"), aRejected("INSERT INTO V (D) VALUES (1000)", "22003"),
            aRejected("INSERT INTO V (S) VALUES ('abcd')", "22001"), aRejected("INSERT INTO V (C) VALUES ('abcde')", "22001"),
            aRejected("INSERT INTO V (W) VALUES ('1')", "42821"), aRejected("INSERT INTO V (S) VALUES (1)", "42821"),
            aRejected("INSERT INTO V (T) VALUES ('tomorrow')", "22007"), shows("V")));
}

static List<Case> changeRows() {
    return List.of(
        new Case(R3_2, a("CREATE TABLE K (A INT, B VARCHAR(3))"), a("INSERT INTO K VALUES (1, 'a'), (2, 'b')", 2),
            a("UPDATE K SET B = 'x'", 2), shows("K", row(1L, "x"), row(2L, "x")), a("UPDATE APP.K SET A = 0, B = NULL", 2),
            shows("K", row(0L, null), row(0L, null))),
        new Case(R3_4, a(P), a("INSERT INTO P VALUES (1, 'a')", 1), a("UPDATE P SET NAME = DEFAULT", 1), shows("P", row(1L, "none"))),
        new Case(R3_5, a(P), a("CREATE TABLE C (ID INT, P INT, CONSTRAINT F FOREIGN KEY (P) REFERENCES P (ID))"),
            a("INSERT INTO P VALUES (1, 'a')", 1), a("INSERT INTO C VALUES (1, 1)", 1), aRejected("UPDATE P SET ID = 2", NO_SUCH_ROW),
            shows("P", row(1L, "a")), a("DELETE FROM C", 1), a("UPDATE P SET ID = 2", 1), shows("P", row(2L, "a"))),
        new Case(R3_5, a("CREATE TABLE R (ID INT PRIMARY KEY, P INT, "
                + "CONSTRAINT SELF FOREIGN KEY (P) REFERENCES R (ID))"),
            a("INSERT INTO R VALUES (1, NULL), (2, 1)", 2),
            a("UPDATE R SET ID = ID + 1, P = P + 1", 2), shows("R", row(2L, null), row(3L, 2L))),
        new Case(R3_6, a(P), aRejected("UPDATE P SET NOPE = 1", "42X14"), aRejected("UPDATE P ID = 1", SYNTAX),
            aRejected("UPDATE P SET ID 1", SYNTAX), aRejected("UPDATE P SET NAME = 1", "42821")));
}

static List<Case> removeRows() {
    var cascade = "CREATE TABLE C (ID INT, P INT, CONSTRAINT F FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE)";
    var setNull = "CREATE TABLE D (ID INT, P INT, CONSTRAINT G FOREIGN KEY (P) REFERENCES P (ID) ON DELETE SET NULL)";
    var forbid = "CREATE TABLE C (ID INT, P INT, CONSTRAINT F FOREIGN KEY (P) REFERENCES P (ID))";
    return List.of(
        new Case(R4_2, a(P), a("INSERT INTO P VALUES (1, 'a'), (2, 'b')", 2), a("DELETE FROM P", 2), shows("P")),
        new Case(R4_3, a(P), a(cascade), a(setNull), a("INSERT INTO P VALUES (1, 'a'), (2, 'b')", 2),
            a("INSERT INTO C VALUES (1, 1), (2, 2), (3, NULL)", 3), a("INSERT INTO D VALUES (1, 1), (2, NULL)", 2),
            a("DELETE FROM P", 2), shows("C", row(3L, null)), shows("D", row(1L, null), row(2L, null))),
        new Case(R4_3, a("CREATE TABLE R (ID INT PRIMARY KEY, P INT, CONSTRAINT SELF FOREIGN KEY (P) REFERENCES R (ID) ON DELETE CASCADE)"),
            a("INSERT INTO R VALUES (1, NULL), (2, 1)", 2), a("DELETE FROM R WHERE ID = 1", 1), shows("R")),
        new Case(R4_3, a("CREATE TABLE P (ID INT PRIMARY KEY)"),
            a("CREATE TABLE C (ID INT, P INT, CONSTRAINT N FOREIGN KEY (P) REFERENCES P (ID) ON DELETE SET NULL, "
                    + "CONSTRAINT D FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE)"),
            a("INSERT INTO P VALUES (1)", 1), a("INSERT INTO C VALUES (2, 1)", 1),
            a("DELETE FROM P", 1), shows("C", row(2L, null))),
        new Case(R4_3, a("CREATE TABLE P (ID INT PRIMARY KEY)"),
            a("CREATE TABLE C (ID INT, P INT, CONSTRAINT D FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE, "
                    + "CONSTRAINT N FOREIGN KEY (P) REFERENCES P (ID) ON DELETE SET NULL)"),
            a("INSERT INTO P VALUES (1)", 1), a("INSERT INTO C VALUES (2, 1)", 1),
            a("DELETE FROM P", 1), shows("C")),
        new Case(R4_3, a("CREATE TABLE P (ID INT PRIMARY KEY)"),
            a("CREATE TABLE C (ID INT PRIMARY KEY, P INT, CONSTRAINT CP FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE)"),
            a("CREATE TABLE G (C INT, CONSTRAINT GC FOREIGN KEY (C) REFERENCES C (ID))"),
            a("INSERT INTO P VALUES (1)", 1), a("INSERT INTO C VALUES (2, 1)", 1), a("INSERT INTO G VALUES (2)", 1),
            aRejected("DELETE FROM P", NO_SUCH_ROW), shows("P", row(1L)), shows("C", row(2L, 1L)), shows("G", row(2L))),
        new Case(R4_3, a("CREATE TABLE P (ID INT PRIMARY KEY)"),
            a("CREATE TABLE C (ID INT PRIMARY KEY, P INT, CONSTRAINT CP FOREIGN KEY (P) REFERENCES P (ID) ON DELETE CASCADE)"),
            a("CREATE TABLE G (ID INT PRIMARY KEY, C INT, CONSTRAINT GC FOREIGN KEY (C) REFERENCES C (ID) ON DELETE CASCADE)"),
            a("INSERT INTO P VALUES (1)", 1), a("INSERT INTO C VALUES (2, 1)", 1),
            a("INSERT INTO G VALUES (3, 2)", 1), a("DELETE FROM P", 1), shows("P"), shows("C"), shows("G")),
        new Case(R4_4, a(P), a(forbid), a("INSERT INTO P VALUES (1, 'a')", 1), a("INSERT INTO C VALUES (1, 1)", 1),
            aRejected("DELETE FROM P", NO_SUCH_ROW), shows("P", row(1L, "a")), shows("C", row(1L, 1L))),
        new Case(R4_5, a(P), aRejected("DELETE P", SYNTAX), aRejected("DELETE FROM P P2 P3", SYNTAX)));
}

static List<Case> emptyTable() {
    return List.of(
        new Case(R5_1, a(P), a("INSERT INTO P VALUES (1, 'a'), (2, 'b')", 2), a("TRUNCATE TABLE P", 0), shows("P"),
            a("INSERT INTO P VALUES (1, 'a')", 1)),
        new Case(R5_2, a(P), a("CREATE TABLE C (ID INT, P INT, CONSTRAINT F FOREIGN KEY (P) REFERENCES P (ID))"),
            a("INSERT INTO P VALUES (1, 'a')", 1), aRejected("TRUNCATE TABLE P", "XCL48"), shows("P", row(1L, "a")),
            a("TRUNCATE TABLE C", 0)),
        new Case(R5_3, a(P), aRejected("TRUNCATE P", SYNTAX), aRejected("TRUNCATE TABLE NOPE", "42X05")));
}

static List<Case> answers() {
    return List.of(
        new Case(R7_1, a(P), a("INSERT INTO P VALUES (1, 'a'), (2, 'b'), (3, 'c')", 3), a("UPDATE P SET NAME = 'x'", 3),
            a("DELETE FROM P", 3), a("DELETE FROM P", 0)),
        new Case(R7_3, aRejected("INSERT INTO NOPE VALUES (1)", "42X05"), aRejected("UPDATE NOPE SET A = 1", "42X05"),
            aRejected("DELETE FROM NOPE", "42X05"), aRejected("DELETE FROM NOPE.T", "42Y07")),
        new Case(R7_4, a(P), a("CREATE VIEW W AS SELECT ID FROM P"), aRejected("INSERT INTO W VALUES (1)", "42Y24"),
            aRejected("DELETE FROM W", "42Y24"), aRejected("DELETE FROM SYS.SYSTABLES", "42Y25"),
            aRejected("UPDATE SYS.SYSTABLES SET TABLENAME = 'X'", "42Y25")),
        new Case(R7_5, a("CREATE TABLE K (A INT)"), a("INSERT INTO K VALUES (1)", 1), a("INSERT INTO K VALUES (1)", 1),
            shows("K", row(1L), row(1L)), a("DELETE FROM K", 2), a("DELETE FROM K", 0)));
}

static List<Case> unitOfWork() {
    return List.of(
        new Case(R8_1, a(P), a(OFF), writer("A", false), a("INSERT INTO P VALUES (1, 'a')", 1), writer("A", true),
            seenBy("B", "P")),
        new Case(R8_2, a(P), a("INSERT INTO P VALUES (1, 'a'), (2, 'b')", 2), a(OFF), a("INSERT INTO P VALUES (3, 'c')", 1),
            a("UPDATE P SET NAME = 'x'", 3), a("DELETE FROM P", 3), a("ROLLBACK WORK"), shows("P", row(1L, "a"), row(2L, "b")),
            a("TRUNCATE TABLE P", 0), shows("P"), a("ROLLBACK WORK"), shows("P", row(1L, "a"), row(2L, "b"))),
        new Case(R8_3, afterStop("P", UNFINISHED, row(1L, "a"), row(2L, "b"), row(3L, "c")),
            afterCrash("P", UNFINISHED, row(1L, "a"), row(2L, "b"), row(3L, "c")),
            afterCrash("P", List.of(P, P_ROWS, OFF, "TRUNCATE TABLE P"), row(1L, "a"), row(2L, "b"), row(3L, "c"))),
        new Case(R8_4, a(P), a(OFF), a("INSERT INTO P VALUES (1, 'a')", 1), aRejected("INSERT INTO P VALUES (2, 'b'), (1, 'c')", SHARED_KEY),
            aRejected("INSERT INTO P VALUES (3, 'c'), (4, 'toolong')", "22001"), shows("P", row(1L, "a"))),
        new Case(R8_5, a(P), a("INSERT INTO P VALUES (1, 'a')", 1), a("DROP TABLE P"), a(P), shows("P")));
}

/// The statements that rely on `query` for a condition, a computed value or the answer of a question.
static List<Case> withQuery() {
    return List.of(
        new Case(R1_5, a(P), a(P_ROWS, 3), a("CREATE TABLE Q (ID INT, NAME VARCHAR(5))"),
            a("INSERT INTO Q SELECT ID, NAME FROM P WHERE ID > 1", 2), a("INSERT INTO Q (ID) SELECT ID + 10 FROM P WHERE NAME = 'a'", 1),
            a("INSERT INTO Q SELECT ID, NAME FROM P WHERE ID > 9", 0),
            shows("Q", row(2L, "b"), row(3L, "c"), row(11L, null))),
        new Case(R2_5, a("CREATE TABLE H (A INT, CONSTRAINT POSITIVE CHECK (A > 0))"), a("INSERT INTO H VALUES (1), (NULL)", 2),
            aRejected("INSERT INTO H VALUES (5), (0)", "23513"), aRejected("UPDATE H SET A = A - 1", "23513"),
            rejection("INSERT INTO H VALUES (-1)", "ERROR 23513: The check constraint 'POSITIVE' was violated while performing an INSERT or UPDATE on table 'APP.H'."),
            shows("H", row(1L), row((Object) null))),
        new Case(R3_1, a(P), a(P_ROWS, 3), a("UPDATE P SET NAME = 'x' WHERE ID > 1", 2),
            a("UPDATE P SET NAME = 'y' WHERE ID IN (SELECT ID FROM P WHERE NAME = 'a')", 1),
            shows("P", row(1L, "y"), row(2L, "x"), row(3L, "x"))),
        new Case(R3_3, a("CREATE TABLE Q (A INT, B INT)"), a("INSERT INTO Q VALUES (1, 10), (2, 5 * 4)", 2),
            a("UPDATE Q SET A = B + A, B = A * 2", 2), shows("Q", row(11L, 2L), row(22L, 4L)),
            a("UPDATE Q SET B = (SELECT MAX(A) FROM Q) WHERE Q.A < 20", 1), shows("Q", row(11L, 22L), row(22L, 4L)),
            aRejected("UPDATE Q SET B = 1 / (A - 11)", "22012"), aRejected("UPDATE Q SET B = NOPE + 1", "42X04"),
            shows("Q", row(11L, 22L), row(22L, 4L))),
        new Case(R4_1, a(P), a(P_ROWS, 3), a("DELETE FROM P WHERE NAME = 'b' OR ID = 3", 2), shows("P", row(1L, "a")),
            aRejected("DELETE FROM P WHERE NOPE = 1", "42X04"), shows("P", row(1L, "a"))),
        new Case(R7_2, a(P), a(P_ROWS, 3), a("UPDATE P SET NAME = 'x' WHERE ID = 9", 0), a("DELETE FROM P WHERE ID = 9", 0),
            a("UPDATE P SET NAME = 'x' WHERE ID = 1", 1), shows("P", row(1L, "x"), row(2L, "b"), row(3L, "c"))));
}

/// The statements on the row that a cursor of `query` is on.
static List<Case> currentRow() {
    return List.of(
        new Case(R6_1, a(P), a(P_ROWS, 3), a(OFF), a(OPEN_C), stepped("C", "[1, a]"), a("UPDATE P SET NAME = 'x' WHERE CURRENT OF C", 1),
            stepped("C", "[2, b]"), a("UPDATE P SET NAME = NAME || '!' WHERE CURRENT OF C", 1),
            a("UPDATE P SET NAME = NAME || '!' WHERE CURRENT OF C", 1),
            shows("P", row(1L, "x"), row(2L, "b!!"), row(3L, "c"))),
        new Case(R6_2, a(P), a(P_ROWS, 3), a(OFF), a(OPEN_C), stepped("C", "[1, a]"), stepped("C", "[2, b]"),
            a("DELETE FROM P WHERE CURRENT OF C", 1), stepped("C", "[3, c]"), shows("P", row(1L, "a"), row(3L, "c"))),
        new Case(R6_3, a(P), a(P_ROWS, 3), a(OFF), aRejected("DELETE FROM P WHERE CURRENT OF NOPE", NO_SUCH_CURSOR),
            a(OPEN_C), aRejected("UPDATE P SET NAME = 'x' WHERE CURRENT OF C", NO_CURRENT_ROW), stepped("C", "[1, a]"),
            a("DELETE FROM P WHERE CURRENT OF C", 1), aRejected("UPDATE P SET NAME = 'x' WHERE CURRENT OF C", NO_CURRENT_ROW),
            aRejected("DELETE FROM P WHERE CURRENT OF C", NO_CURRENT_ROW), stepped("C", "[2, b]"), stepped("C", "[3, c]"),
            stepped("C", "no more rows"), aRejected("DELETE FROM P WHERE CURRENT OF C", NO_CURRENT_ROW), a("CLOSE C"),
            aRejected("DELETE FROM P WHERE CURRENT OF C", NO_SUCH_CURSOR), shows("P", row(2L, "b"), row(3L, "c"))),
        new Case(R6_3, a("CREATE TABLE Q (ID INT)"), a("INSERT INTO Q VALUES (1), (1)", 2), a(OFF), a("OPEN E SELECT ID FROM Q FOR UPDATE"),
            stepped("E", "[1]"), a("DELETE FROM Q WHERE CURRENT OF E", 1), aRejected("DELETE FROM Q WHERE CURRENT OF E", NO_CURRENT_ROW),
            shows("Q", row(1L))),
        new Case(R6_4, a(P), a(P_ROWS, 3), a("CREATE TABLE Q (ID INT)"), a(OFF), a(OPEN_C), stepped("C", "[1, a]"),
            aRejected("UPDATE Q SET ID = 1 WHERE CURRENT OF C", "42X29"), aRejected("DELETE FROM Q WHERE CURRENT OF C", "42X28"),
            aRejected("UPDATE P SET ID = 2 WHERE CURRENT OF C", SHARED_KEY), aRejected("UPDATE P SET NOPE = 1 WHERE CURRENT OF C", "42X14"),
            aRejected("UPDATE P SET NAME = 'toolong' WHERE CURRENT OF C", "22001"),
            shows("P", row(1L, "a"), row(2L, "b"), row(3L, "c"))));
}
