import static airhacks.zdb.query.Requirement.Rn.*;
import java.lang.ref.WeakReference;
import airhacks.zdb.query.Requirement.Rn;
import airhacks.zdb.query.boundary.QueryStatements;
import airhacks.zdb.query.control.Answer;
import airhacks.zdb.query.control.OpenCursors;
import airhacks.zdb.rows.boundary.RowStatements;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.schema.boundary.SchemaStatements;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection;
import airhacks.zdb.transactions.boundary.TransactionStatements;
import airhacks.zdb.transactions.control.RunningWork;
import airhacks.zdb.transactions.control.Session;
import airhacks.zdb.transactions.entity.UnitOfWork;

static final String OK = "OK";
static final String OFF = "AUTOCOMMIT OFF";
static final String NO_MORE_ROWS = "no more rows";
static final String T = "CREATE TABLE T (ID INT NOT NULL PRIMARY KEY, NAME VARCHAR(10), AMOUNT INT)";
static final String T_ROWS = "INSERT INTO T VALUES (3, 'c', 30), (1, 'a', 10), (2, 'b', NULL)";
static final String D = "CREATE TABLE D (ID INT, T_ID INT)";
static final String D_ROWS = "INSERT INTO D VALUES (10, 1), (11, 1), (12, 9)";
static final String BY_ID = "CREATE INDEX T_BY_ID ON T (ID)";
static final String HINT = " --DERBY-PROPERTIES index=T_BY_ID\n";
static final String MARKED = "SELECT ID FROM T FOR UPDATE";
static final Duration WAIT_LIMIT = Duration.ofMillis(200);
static final String NO_SUCH_CURSOR = "42X30";
static final String SYNTAX = "42X01";

record Client(Session session, TransactionStatements transactions, SchemaStatements schema, RowStatements rows,
        QueryStatements query, OpenCursors cursors) {

    static Client of(Database database) {
        var session = new Session(database.work());
        var cursors = new OpenCursors();
        return new Client(session, new TransactionStatements(session, database.definitions()),
                new SchemaStatements(database.definitions()), new RowStatements(database.definitions(), database.stored()),
                new QueryStatements(session, database.definitions(), database.stored(), cursors), cursors);
    }

    String run(String sql) {
        var words = sql.strip().toUpperCase().split("\\s+");
        switch (words[0] + " " + words[1]) {
            case "AUTOCOMMIT OFF" -> transactions.chooseConfirmation(sql);
            case "COMMIT WORK" -> transactions.confirmWork(sql);
            case "ROLLBACK WORK" -> transactions.undoWork(sql);
            case "END SESSION" -> session.end();
            case "CREATE TABLE" -> session.run(unit -> schema.defineTable(unit, sql));
            case "CREATE VIEW" -> session.run(unit -> schema.defineView(unit, sql));
            case "CREATE INDEX" -> session.run(unit -> schema.defineIndex(unit, sql));
            case "INSERT INTO" -> session.run(unit -> rows.addRows(unit, sql));
            default -> throw new IllegalArgumentException("no operation for: " + sql);
        }
        return OK;
    }

    String rows(String question, Object... parameters) {
        return String.valueOf(query.askQuestion(question, parameters).rows());
    }

    String columns(String question) {
        return query.askQuestion(question).columns().stream().map(column -> column.name() + ":" + column.kind())
                .collect(Collectors.joining(", "));
    }

    String open(String cursor, String question) {
        query.openCursor(cursor, question);
        return OK;
    }

    String step(String cursor) {
        return query.stepCursor(cursor).map(String::valueOf).orElse(NO_MORE_ROWS);
    }

    String close(String cursor) {
        query.closeCursor(cursor);
        return OK;
    }

    /// Closes the cursor in an open unit of work and tells whether its rows can leave the memory.
    boolean releases(String cursor) {
        var opened = new WeakReference<>(cursors.open(cursor));
        query.closeCursor(cursor);
        System.gc();
        return opened.get() == null;
    }

    boolean isWriter() {
        return session.unit().map(UnitOfWork::holdsWriterRole).orElse(false);
    }

    /// The answer of the action, or the SQL state of the rejection.
    String outcome(Function<Client, String> action) {
        try {
            return action.apply(this);
        } catch (Rejection rejection) {
            return rejection.sqlState();
        } catch (airhacks.zdb.transactions.control.Rejection rejection) {
            return rejection.sqlState();
        }
    }
}

record Database(Definitions definitions, RunningWork work, StoredRows stored, Map<String, Client> clients) {

    static Database create() {
        return new Database(new Definitions(), new RunningWork(WAIT_LIMIT), new StoredRows(), new HashMap<>());
    }

    Client client(String name) {
        return clients.computeIfAbsent(name, _ -> Client.of(this));
    }
}

/// One action of a client with the outcome the statement under test demands.
record Step(String client, String label, Function<Client, String> action, String outcome) {
}

record Case(Rn req, List<Step> steps) {

    Case(Rn req, Step... steps) {
        this(req, List.of(steps));
    }
}

static Step by(String client, String statement) {
    return new Step(client, statement, c -> c.run(statement), OK);
}

static Step a(String statement) {
    return by("A", statement);
}

static Step b(String statement) {
    return by("B", statement);
}

static Step asked(String client, String question, String outcome, Object... parameters) {
    return new Step(client, question + " " + List.of(parameters), c -> c.rows(question, parameters), outcome);
}

static Step ask(String question, String outcome, Object... parameters) {
    return asked("A", question, outcome, parameters);
}

static Step columns(String question, String outcome) {
    return new Step("A", "columns of " + question, c -> c.columns(question), outcome);
}

static Step open(String cursor, String question, String outcome) {
    return new Step("A", "open %s for %s".formatted(cursor, question), c -> c.open(cursor, question), outcome);
}

static Step step(String cursor, String outcome) {
    return new Step("A", "step " + cursor, c -> c.step(cursor), outcome);
}

static Step released(String cursor) {
    return new Step("A", "memory released by closing " + cursor, c -> String.valueOf(c.releases(cursor)), "true");
}

static Step close(String cursor, String outcome) {
    return new Step("A", "close " + cursor, c -> c.close(cursor), outcome);
}

static Step writer(String client, boolean expected) {
    return new Step(client, client + " holds the writer role", c -> String.valueOf(c.isWriter()), String.valueOf(expected));
}

static List<Step> steps(List<Step> first, Step... more) {
    return Stream.concat(first.stream(), Stream.of(more)).toList();
}

static List<Step> filled(Step... more) {
    return steps(List.of(a(T), a(T_ROWS), a(D), a(D_ROWS)), more);
}

/// Client A works in a unit of work that stays open, as a cursor needs.
static List<Step> open(Step... more) {
    return steps(filled(a(OFF)), more);
}

/// Client B holds the writer role with one unfinished row.
static List<Step> otherWriter(Step... more) {
    return steps(filled(b(OFF), b("INSERT INTO T VALUES (4, 'd', 40)")), more);
}

static List<Case> cases() {
    return List.of(
        new Case(R1_1, filled(ask("SELECT ID FROM T", "[[3], [1], [2]]"))),
        new Case(R1_2, filled(
            columns("SELECT ID, NAME AS N, AMOUNT + 1, COUNT(*) FROM T GROUP BY ID, NAME, AMOUNT",
                "ID:WHOLE_NUMBER, N:LIMITED_LENGTH_TEXT, 3:WHOLE_NUMBER, 4:WHOLE_NUMBER"),
            columns("VALUES (1.5, 'a', CAST('2024-03-05' AS DATE))", "1:DECIMAL_NUMBER, 2:LIMITED_LENGTH_TEXT, 3:DATE"))),
        new Case(R1_3, filled(
            ask("VALUES 7 / 2", "[[3]]"),
            ask("SELECT AVG(T_ID) FROM D", "[[3]]"),
            ask("VALUES CASE WHEN 'a  ' = 'a' THEN 1 ELSE 0 END", "[[1]]"),
            ask("SELECT ID FROM T WHERE AMOUNT <> 10", "[[3]]"),
            ask("SELECT ID FROM T WHERE NOT (AMOUNT = 10)", "[[3]]"),
            ask("SELECT ID FROM T WHERE ID NOT IN (1, NULL)", "[]"))),
        new Case(R1_4, filled(
            ask("SELECT ID FROM T ORDER BY ID DESC", "[[3], [2], [1]]"),
            ask("SELECT ID FROM T ORDER BY AMOUNT", "[[1], [3], [2]]"),
            ask("SELECT ID FROM T ORDER BY AMOUNT DESC", "[[2], [3], [1]]"),
            ask("SELECT ID FROM T ORDER BY AMOUNT NULLS FIRST", "[[2], [1], [3]]"),
            ask("SELECT NAME, ID AS K FROM T ORDER BY K", "[[a, 1], [b, 2], [c, 3]]"),
            ask("SELECT NAME, ID FROM T ORDER BY 2 DESC", "[[c, 3], [b, 2], [a, 1]]"),
            ask("SELECT T_ID, ID FROM D ORDER BY T_ID DESC, ID DESC", "[[9, 12], [1, 11], [1, 10]]"))),
        new Case(R1_5, filled(
            ask("SELECT ID FROM T ORDER BY ID OFFSET 1 ROW", "[[2], [3]]"),
            ask("SELECT ID FROM T ORDER BY ID OFFSET 5 ROWS", "[]"))),
        new Case(R1_6, filled(
            ask("SELECT ID FROM T ORDER BY ID FETCH FIRST 2 ROWS ONLY", "[[1], [2]]"),
            ask("SELECT ID FROM T ORDER BY ID OFFSET 1 ROW FETCH NEXT 1 ROW ONLY", "[[2]]"),
            ask("SELECT ID FROM T ORDER BY ID FETCH FIRST 9 ROWS ONLY", "[[1], [2], [3]]"))),
        new Case(R1_7, filled(
            ask("SELECT ID, NAME FROM T WHERE ID > 9", "[]"),
            columns("SELECT ID, NAME FROM T WHERE ID > 9", "ID:WHOLE_NUMBER, NAME:LIMITED_LENGTH_TEXT"))),
        new Case(R1_8, filled(
            ask("SELECT COUNT(*) FROM T", "[[3]]"),
            a("INSERT INTO T VALUES (4, 'd', 40)"),
            ask("SELECT COUNT(*) FROM T", "[[4]]"))),
        new Case(R2_1, filled(
            ask("SELECT ID * 2 + 1, UPPER(NAME) || '!', -AMOUNT FROM T WHERE ID = 1", "[[3, A!, -10]]"),
            ask("SELECT T.*, 1.5 * 2 FROM T WHERE T.ID = 2", "[[2, b, null, 3.0]]"),
            ask("SELECT CASE WHEN AMOUNT > 20 THEN 'high' WHEN AMOUNT IS NULL THEN 'none' ELSE 'low' END FROM T",
                "[[high], [low], [none]]"))),
        new Case(R2_2, filled(
            ask("SELECT ID FROM T WHERE (AMOUNT BETWEEN 5 AND 15 OR NAME LIKE 'c%') AND ID NOT IN (9) ORDER BY ID", "[[1], [3]]"),
            ask("SELECT ID FROM T WHERE AMOUNT IS NULL", "[[2]]"),
            ask("SELECT ID FROM T WHERE NAME LIKE '_' AND AMOUNT IS NOT NULL AND ID >= 3", "[[3]]"))),
        new Case(R2_3, filled(
            ask("SELECT T.ID, D.ID FROM T JOIN D ON D.T_ID = T.ID ORDER BY D.ID", "[[1, 10], [1, 11]]"),
            ask("SELECT T.ID, D.ID FROM T LEFT JOIN D ON D.T_ID = T.ID ORDER BY T.ID, D.ID",
                "[[1, 10], [1, 11], [2, null], [3, null]]"),
            ask("SELECT T.ID, X.ID FROM T RIGHT OUTER JOIN D AS X ON X.T_ID = T.ID ORDER BY X.ID",
                "[[1, 10], [1, 11], [null, 12]]"),
            ask("SELECT COUNT(*) FROM T CROSS JOIN D", "[[9]]"),
            ask("SELECT COUNT(*) FROM T, D WHERE D.T_ID = T.ID", "[[2]]"))),
        new Case(R2_4, filled(
            ask("SELECT T_ID, COUNT(*), SUM(ID) FROM D GROUP BY T_ID", "[[1, 2, 21], [9, 1, 12]]"),
            ask("SELECT COUNT(*), MIN(AMOUNT), MAX(AMOUNT), SUM(AMOUNT), COUNT(AMOUNT) FROM T", "[[3, 10, 30, 40, 2]]"),
            ask("SELECT COUNT(DISTINCT T_ID) FROM D", "[[2]]"),
            ask("SELECT COUNT(*), SUM(ID) FROM T WHERE ID > 9", "[[0, null]]"))),
        new Case(R2_5, filled(
            ask("SELECT T_ID FROM D GROUP BY T_ID HAVING COUNT(*) > 1", "[[1]]"),
            ask("SELECT T_ID FROM D GROUP BY T_ID HAVING SUM(ID) > 99", "[]"))),
        new Case(R2_6, filled(
            ask("SELECT DISTINCT T_ID FROM D", "[[1], [9]]"),
            ask("SELECT ALL T_ID FROM D", "[[1], [1], [9]]"))),
        new Case(R2_7, filled(
            ask("SELECT * FROM (SELECT ROW_NUMBER() OVER () AS R, ID FROM T) AS N WHERE R <= 2", "[[1, 3], [2, 1]]"))),
        new Case(R2_8, filled(
            ask("SELECT ID FROM T UNION SELECT T_ID FROM D", "[[1], [2], [3], [9]]"),
            ask("SELECT ID FROM T UNION ALL SELECT T_ID FROM D", "[[3], [1], [2], [1], [1], [9]]"),
            ask("SELECT ID FROM T EXCEPT SELECT T_ID FROM D", "[[2], [3]]"),
            ask("SELECT T_ID FROM D EXCEPT ALL SELECT ID FROM T", "[[1], [9]]"),
            ask("SELECT ID FROM T INTERSECT SELECT T_ID FROM D", "[[1]]"),
            ask("SELECT ID FROM T UNION SELECT T_ID FROM D ORDER BY 1 DESC FETCH FIRST 1 ROW ONLY", "[[9]]"))),
        new Case(R2_9, filled(
            ask("SELECT ID FROM T WHERE AMOUNT = (SELECT MAX(AMOUNT) FROM T)", "[[3]]"),
            ask("SELECT ID FROM T WHERE ID IN (SELECT T_ID FROM D)", "[[1]]"),
            ask("SELECT ID FROM T WHERE NOT EXISTS (SELECT 1 FROM D WHERE D.T_ID = T.ID) ORDER BY ID", "[[2], [3]]"),
            ask("SELECT ID, (SELECT COUNT(*) FROM D WHERE D.T_ID = T.ID) FROM T ORDER BY ID", "[[1, 2], [2, 0], [3, 0]]"),
            ask("SELECT S.K FROM (SELECT ID AS K FROM T WHERE ID > 1) AS S ORDER BY S.K", "[[2], [3]]"))),
        new Case(R2_10,
            asked("A", "VALUES (1, 'a'), (2, 'b')", "[[1, a], [2, b]]"),
            asked("A", "VALUES 1, 2", "[[1], [2]]")),
        new Case(R2_11, filled(
            asked("A", "VALUES (UPPER('ab'), LOWER('AB'), LENGTH('abc'), SUBSTR('abcdef', 2, 3), SUBSTR('abc', 2))", "[[AB, ab, 3, bcd, bc]]"),
            asked("A", "VALUES (LTRIM('  a') || '|', RTRIM('a  ') || '|', TRIM(' a ') || '|', TRIM(LEADING 'x' FROM 'xxaxx'), LOCATE('c', 'abc'))",
                "[[a|, a|, a|, axx, 3]]"),
            asked("A", "VALUES (ABS(-3), MOD(7, 3), SQRT(16), FLOOR(2.5), CEIL(2.5), SIGN(-4), EXP(0), DEGREES(PI()))", "[[3, 1, 4.0, 2.0, 3.0, -1, 1.0, 180.0]]"),
            asked("A", "VALUES (ROUND(2.5), ROUND(-2.5), ROUND(2.45, 1), ROUND(-2.45, 1), ROUND(125.0, -1), ROUND(-125.0, -1))",
                "[[3, -3, 2.5, -2.5, 130, -130]]"),
            asked("A", "VALUES (ROUND(CAST('12.345' AS DECIMAL(8,3)), 2), ROUND(ROUND(1.2345, 3), 2), CAST(ROUND(12.345, 2) AS DECIMAL(8,2)), ROUND(NULL), ROUND(NULL, 2), ROUND(1234.5, -2))",
                "[[12.35, 1.24, 12.35, null, null, 1200]]"),
            asked("A", "SELECT ROUND(SUM(CAST(AMOUNT AS DECIMAL(8,2))) / 100, 1) FROM T", "[[0.4]]"),
            columns("VALUES (ROUND(1), ROUND(1.2, 1), ROUND(DOUBLE(1.25), 1))",
                "1:WHOLE_NUMBER, 2:DECIMAL_NUMBER, 3:FLOATING_POINT_NUMBER"),
            asked("A", "VALUES (COALESCE(NULL, 5), NULLIF(1, 1), NULLIF(1, 2), CAST('12' AS INTEGER), CAST(3.7 AS INTEGER), CAST(12 AS CHAR(4)) || '|')",
                "[[5, null, 1, 12, 3, 12  |]]"),
            asked("A", "VALUES (YEAR(DATE('2024-03-05')), MONTH(DATE('2024-03-05')), DAY(DATE('2024-03-05')), HOUR(TIME('10:11:12')), MINUTE(TIME('10:11:12')), SECOND(TIME('10:11:12')))",
                "[[2024, 3, 5, 10, 11, 12]]"),
            asked("A", "VALUES (CHAR(12) || '|', INTEGER('7') + 1, DOUBLE(2), CURRENT SCHEMA, YEAR(CURRENT_DATE) > 2000)", "[[12|, 8, 2.0, APP, true]]"))),
        new Case(R2_12, filled(
            a("CREATE VIEW V AS SELECT ID, AMOUNT FROM T WHERE AMOUNT IS NOT NULL"),
            a("CREATE VIEW W (K) AS SELECT ID FROM T"),
            ask("SELECT ID FROM V ORDER BY ID", "[[1], [3]]"),
            ask("SELECT W.K FROM W WHERE K = 2", "[[2]]"),
            ask("SELECT V.ID, D.ID FROM V JOIN D ON D.T_ID = V.ID ORDER BY D.ID", "[[1, 10], [1, 11]]"))),
        new Case(R2_13, filled(
            ask("SELECT TABLENAME FROM SYS.SYSTABLES WHERE TABLENAME IN ('T', 'D') ORDER BY TABLENAME", "[[D], [T]]"),
            ask("SELECT COLUMNNAME FROM SYS.SYSCOLUMNS C JOIN SYS.SYSTABLES S ON C.REFERENCEID = S.TABLEID WHERE S.TABLENAME = 'D' ORDER BY COLUMNNAME",
                "[[ID], [T_ID]]"))),
        new Case(R3_1, filled(
            ask("SELECT ID FROM T WHERE ID > ? AND NAME <> ? ORDER BY ID", "[[2]]", 1L, "c"),
            ask("SELECT ID FROM T WHERE ID > ? AND NAME <> ? ORDER BY ID", "[[3]]", 2L, "a"),
            ask("SELECT ID FROM T ORDER BY ID FETCH FIRST ? ROWS ONLY", "[[1]]", 1L))),
        new Case(R3_2, filled(
            ask("SELECT ID FROM T WHERE ID > ? AND NAME <> ?", "07000", 1L),
            ask("SELECT ID FROM T WHERE ID > ?", "XCL13", 1L, "c"),
            ask("SELECT ID FROM T WHERE ID = ?", "22018", "abc"))),
        new Case(R4_1, filled(
            ask("SELECT * FROM NOPE", "42X05"),
            ask("SELECT ID FROM NOPE.T", "42Y07"),
            ask("SELECT NOPE FROM T", "42X04"),
            ask("SELECT T.NOPE FROM T WHERE ID > 9", "42X04"),
            ask("SELECT ID FROM T WHERE NOPE(ID) = 1", "42Y03"),
            ask("SELECT NOPE.* FROM T", "42X10"))),
        new Case(R4_2, filled(
            ask("INSERT INTO T VALUES (9, 'x', 1)", "X0Y78"),
            ask("DROP TABLE T", "X0Y78"),
            ask("SELECT COUNT(*) FROM T", "[[3]]"))),
        new Case(R4_3, filled(
            ask("SELECT ID FROM T LIMIT 1", SYNTAX),
            ask("SELECT T.ID FROM T FULL OUTER JOIN D ON D.T_ID = T.ID", SYNTAX),
            ask("SELECT ID FROM T WHERE", SYNTAX))),
        new Case(R4_4, filled(
            ask("SELECT 10 / (ID - 1) FROM T", "22012"),
            ask("SELECT CAST(NAME AS INTEGER) FROM T", "22018"),
            ask("SELECT (SELECT ID FROM D) FROM T", "21000"),
            ask("VALUES SUBSTR('abc', 5)", "22011"),
            ask("VALUES ROUND()", "42Y03"),
            ask("VALUES ROUND(1, 2, 3)", "42Y03"),
            ask("VALUES ROUND('1')", "42846"),
            ask("VALUES ROUND(1, 1.5)", "22003"),
            ask("VALUES ROUND(9223372036854775807, -1)", "22003"))),
        new Case(R4_5, filled(
            ask("SELECT 10 / (ID - 2) FROM T", "22012"),
            ask("SELECT 10 / (ID - 2) FROM T WHERE ID <> 2", "[[10], [-10]]"))),
        new Case(R4_6, filled(
            ask("SELECT ID, COUNT(*) FROM T", "42Y35"),
            ask("SELECT NAME, COUNT(*) FROM T GROUP BY ID", "42Y30"),
            ask("SELECT ID FROM T WHERE COUNT(*) > 1", "42903"),
            ask("SELECT ID FROM T UNION SELECT ID, NAME FROM T", "42X58"),
            ask("SELECT ID FROM T, D", "42X03"),
            ask("SELECT ID FROM T WHERE NAME = 1", "42818"),
            ask("SELECT NAME + 1 FROM T", "42Y95"),
            ask("SELECT ID FROM T ORDER BY 5", "42X77"),
            ask("SELECT ? FROM T", "42X34", 1L),
            ask("SELECT ID FROM T WHERE ID IN (SELECT ID, T_ID FROM D)", "42X39"),
            ask("VALUES (1, 2), (3)", "42X59"),
            ask("SELECT ID FROM T FETCH FIRST 0 ROWS ONLY", "2201W"),
            ask("SELECT ID FROM T OFFSET -1 ROWS", "2201X"))),
        new Case(R5_1, otherWriter(
            writer("B", true),
            ask("SELECT COUNT(*) FROM T", "[[3]]"))),
        new Case(R5_2, otherWriter(
            b("CREATE TABLE N (ID INT)"),
            ask("SELECT ID FROM T WHERE ID = 4", "[]"),
            ask("SELECT ID FROM N", "42X05"),
            b("COMMIT WORK"),
            ask("SELECT ID FROM T WHERE ID = 4", "[[4]]"),
            ask("SELECT ID FROM N", "[]"))),
        new Case(R5_3, otherWriter(
            b("CREATE TABLE N (ID INT)"),
            asked("B", "SELECT ID FROM T WHERE ID = 4", "[[4]]"),
            asked("B", "SELECT ID FROM N", "[]"),
            b("ROLLBACK WORK"),
            asked("B", "SELECT ID FROM T WHERE ID = 4", "[]"))),
        new Case(R5_4, open(
            ask("SELECT ID FROM T", "[[3], [1], [2]]"),
            writer("A", false),
            ask("SELECT ID FROM T WHERE ID > 1 FOR UPDATE", "[[3], [2]]"),
            writer("A", true))),
        new Case(R6_1, open(
            open("C", "SELECT ID FROM T WHERE ID < 3 FOR UPDATE", OK),
            step("C", "[1]"))),
        new Case(R6_2, open(
            writer("A", false),
            open("C", MARKED, OK),
            writer("A", true))),
        new Case(R6_3, open(
            open("C", "SELECT ID, NAME FROM T WHERE ID <> 1 FOR UPDATE OF NAME", OK),
            step("C", "[3, c]"),
            step("C", "[2, b]"))),
        new Case(R6_4, open(
            open("C", "SELECT ID FROM T WHERE ID = 2 FOR UPDATE", OK),
            step("C", "[2]"),
            step("C", NO_MORE_ROWS),
            step("C", NO_MORE_ROWS))),
        new Case(R6_5, open(
            open("C", MARKED, OK),
            close("C", OK),
            step("C", NO_SUCH_CURSOR),
            open("C", MARKED, OK),
            released("C"),
            open("C", MARKED, OK),
            step("C", "[3]"))),
        new Case(R6_6, open(
            open("C", MARKED, OK),
            a("COMMIT WORK"),
            step("C", NO_SUCH_CURSOR),
            open("C", MARKED, OK),
            a("ROLLBACK WORK"),
            step("C", NO_SUCH_CURSOR))),
        new Case(R6_7, open(
            open("C", MARKED, OK),
            open("E", MARKED, OK),
            a("END SESSION"),
            step("C", NO_SUCH_CURSOR),
            step("E", NO_SUCH_CURSOR))),
        new Case(R6_8, open(
            open("C", MARKED, OK),
            open("C", "SELECT NAME FROM T FOR UPDATE", "X0X60"),
            step("C", "[3]"))),
        new Case(R6_9, open(
            step("NOPE", NO_SUCH_CURSOR),
            close("NOPE", NO_SUCH_CURSOR))),
        new Case(R6_10, otherWriter(
            a(OFF),
            open("C", MARKED, "40XL1"),
            step("C", NO_SUCH_CURSOR))),
        new Case(R6_11, open(
            open("C", "SELECT T.ID FROM T JOIN D ON D.T_ID = T.ID FOR UPDATE", "42Y90"),
            open("C", "SELECT DISTINCT ID FROM T FOR UPDATE", "42Y90"),
            open("C", "SELECT COUNT(*) FROM T FOR UPDATE", "42Y90"),
            open("C", "SELECT ID FROM NOPE FOR UPDATE", "42X05"),
            step("C", NO_SUCH_CURSOR))),
        new Case(R7_1, filled(
            a(BY_ID),
            ask("SELECT ID FROM T", "[[3], [1], [2]]"),
            ask("SELECT ID FROM T" + HINT, "[[1], [2], [3]]"),
            ask("SELECT X.ID FROM T X" + HINT + "WHERE X.ID > 1", "[[2], [3]]"),
            ask("SELECT ID FROM T --DERBY-PROPERTIES index=null\n", "[[3], [1], [2]]"))),
        new Case(R7_2, filled(
            ask("SELECT D.ID, T.ID FROM --DERBY-PROPERTIES joinOrder=FIXED\n D, T WHERE D.T_ID = T.ID OR D.ID = 12 AND T.ID = 3",
                "[[10, 1], [11, 1], [12, 3]]"),
            ask("SELECT D.ID, T.ID FROM --DERBY-PROPERTIES joinOrder=FIXED\n T, D WHERE D.T_ID = T.ID OR D.ID = 12 AND T.ID = 3",
                "[[12, 3], [10, 1], [11, 1]]"))),
        new Case(R7_3, filled(
            a(BY_ID),
            ask("SELECT ID, NAME FROM T ORDER BY NAME DESC", "[[3, c], [2, b], [1, a]]"),
            ask("SELECT ID, NAME FROM T" + HINT + "ORDER BY NAME DESC", "[[3, c], [2, b], [1, a]]"),
            ask("SELECT COUNT(*) FROM T" + HINT, "[[3]]"))),
        new Case(R7_4, filled(
            ask("SELECT ID FROM T --DERBY-PROPERTIES index=NOPE\n", "42Y46"),
            ask("SELECT ID FROM T --DERBY-PROPERTIES nope=1\n", "42Y44"))));
}

void main() {
    for (var c : cases()) {
        var database = Database.create();
        for (var step : c.steps()) {
            var outcome = database.client(step.client()).outcome(step.action());
            assert step.outcome().equals(outcome) : failure(c, "%s: `%s`".formatted(step.client(), step.label()), step.outcome(), outcome);
        }
    }
}

static String failure(Case c, String subject, Object expected, Object actual) {
    return "%s — %s — %s expected %s but was %s".formatted(c.req(), c.req().statement(), subject, expected, actual);
}
