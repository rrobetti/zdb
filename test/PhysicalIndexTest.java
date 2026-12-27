import java.sql.Connection;
import java.sql.DriverManager;
import java.math.BigDecimal;
import java.sql.Date;

void main() throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:zdb:memory:physical-index-test;create=true");
            var statement = connection.createStatement();
            Connection reader = DriverManager.getConnection("jdbc:zdb:memory:physical-index-test;create=true");
            var readerStatement = reader.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (A INT, B INT, C INT)");
        statement.executeUpdate("CREATE INDEX I_FIRST ON T (A)");
        statement.executeUpdate("CREATE INDEX I_LAST ON T (C)");
        statement.executeUpdate("CREATE INDEX I_COMPOSITE ON T (A, C)");
        statement.executeUpdate("INSERT INTO T VALUES (1, 10, 100), (2, 20, 200), (1, 11, 300)");

        try (var found = statement.executeQuery("SELECT C FROM T WHERE A = 1 ORDER BY C")) {
            assert found.next() && found.getInt(1) == 100;
            assert found.next() && found.getInt(1) == 300;
            assert !found.next();
        }
        try (var found = statement.executeQuery("SELECT A FROM T WHERE C >= 200 ORDER BY C DESC")) {
            assert found.next() && found.getInt(1) == 1;
            assert found.next() && found.getInt(1) == 2;
            assert !found.next();
        }
        try (var found = statement.executeQuery("SELECT B FROM T WHERE A = 1 AND C BETWEEN 200 AND 400")) {
            assert found.next() && found.getInt(1) == 11;
            assert !found.next();
        }
        try (var found = statement.executeQuery("SELECT C FROM T WHERE C >= 100 AND C <= 200 ORDER BY C")) {
            assert found.next() && found.getInt(1) == 100;
            assert found.next() && found.getInt(1) == 200;
            assert !found.next();
        }

        connection.setAutoCommit(false);
        equal("indexed update", 1, statement.executeUpdate("UPDATE T SET C = 400 WHERE A = 2"));
        try (var found = readerStatement.executeQuery("SELECT COUNT(*) FROM T WHERE C = 400")) {
            found.next();
            equal("reader cannot see uncommitted index/row", 0, found.getLong(1));
        }
        connection.commit();
        try (var found = readerStatement.executeQuery("SELECT COUNT(*) FROM T WHERE C = 400")) {
            found.next();
            equal("reader sees committed index/row", 1, found.getLong(1));
        }
        equal("indexed delete", 1, statement.executeUpdate("DELETE FROM T WHERE C = 400"));
        try (var found = statement.executeQuery("SELECT COUNT(*) FROM T")) {
            found.next();
            equal("remaining rows", 2L, found.getLong(1));
        }
        statement.executeUpdate("CREATE TABLE N (V DECIMAL(10,2))");
        statement.executeUpdate("CREATE INDEX N_I ON N (V)");
        statement.executeUpdate("INSERT INTO N VALUES (1.20)");
        try (var query = connection.prepareStatement("SELECT COUNT(*) FROM N WHERE V = ?")) {
            query.setBigDecimal(1, new BigDecimal("1.2000"));
            try (var found = query.executeQuery()) {
                found.next();
                equal("decimal scale equality", 1L, found.getLong(1));
            }
        }
        statement.executeUpdate("CREATE TABLE S (V VARCHAR(20))");
        statement.executeUpdate("CREATE INDEX S_I ON S (V)");
        statement.executeUpdate("INSERT INTO S VALUES ('alpha')");
        equal("trailing-space equality", 1,
                statement.executeUpdate("UPDATE S SET V = 'beta' WHERE V = 'alpha   '"));
        statement.executeUpdate("CREATE TABLE D (V DATE)");
        statement.executeUpdate("CREATE INDEX D_I ON D (V)");
        try (var insert = connection.prepareStatement("INSERT INTO D VALUES (?)");
                var query = connection.prepareStatement("SELECT COUNT(*) FROM D WHERE V = ?")) {
            var date = Date.valueOf("2020-01-02");
            insert.setDate(1, date);
            insert.executeUpdate();
            query.setDate(1, date);
            try (var found = query.executeQuery()) {
                found.next();
                equal("prepared date equality", 1L, found.getLong(1));
            }
        }
        statement.executeUpdate("CREATE TABLE P (ID INT PRIMARY KEY, V INT)");
        statement.executeUpdate("INSERT INTO P VALUES (1, 10), (2, 20)");
        try (var update = connection.prepareStatement("UPDATE P SET V = ? WHERE ID = ?")) {
            update.setInt(1, 100);
            update.setInt(2, 1);
            update.addBatch();
            update.setInt(1, 200);
            update.setInt(2, 2);
            update.addBatch();
            var counts = update.executeBatch();
            equal("first prepared batch update", 1, counts[0]);
            equal("second prepared batch update", 1, counts[1]);
            update.setInt(1, 300);
            update.setInt(2, 3);
            equal("missing prepared update", 0, update.executeUpdate());
        }
        try (var query = statement.executeQuery("SELECT V FROM P ORDER BY ID")) {
            assert query.next();
            equal("first updated value", 100, query.getInt(1));
            assert query.next();
            equal("second updated value", 200, query.getInt(1));
            assert !query.next();
        }
        statement.executeUpdate("CREATE TABLE R (A INT NOT NULL, B INT NOT NULL)");
        statement.executeUpdate("CREATE INDEX R_I ON R (A, B)");
        statement.executeUpdate("INSERT INTO R VALUES (1, 10), (3, 30), (5, 50), (5, 51), (7, 70)");
        try (var found = statement.executeQuery("SELECT COUNT(*) FROM R WHERE A > 2 AND A < 6")) {
            assert found.next();
            equal("exclusive bounds between composite keys", 3, found.getLong(1));
        }
        try (var found = statement.executeQuery("SELECT COUNT(*) FROM R WHERE A BETWEEN 3 AND 5")) {
            assert found.next();
            equal("inclusive composite upper bound", 3, found.getLong(1));
        }
        try (var found = statement.executeQuery("SELECT COUNT(*) FROM R WHERE A > 5")) {
            assert found.next();
            equal("exclusive composite lower bound", 1, found.getLong(1));
        }
        try (var found = statement.executeQuery("SELECT COUNT(*) FROM R WHERE A < 5")) {
            assert found.next();
            equal("exclusive composite upper bound", 2, found.getLong(1));
        }
        try (var query = connection.prepareStatement("SELECT COUNT(*) FROM R WHERE A >= ? AND A <= ?")) {
            query.setInt(1, 3);
            query.setInt(2, 5);
            try (var found = query.executeQuery()) {
                assert found.next();
                equal("prepared composite range", 3, found.getLong(1));
            }
        }
        equal("exclusive range update", 3, statement.executeUpdate("UPDATE R SET B = B + 1 WHERE A > 2 AND A < 6"));
        equal("empty contradictory range", 0, statement.executeUpdate("DELETE FROM R WHERE A > 6 AND A < 2"));
        statement.executeUpdate("CREATE TABLE NULLS_T (ID INT PRIMARY KEY, A INT, B INT)");
        statement.executeUpdate("CREATE INDEX NULLS_AB ON NULLS_T (A, B)");
        statement.executeUpdate("INSERT INTO NULLS_T VALUES (1, 10, NULL), (2, 10, 20)");
        connection.commit();
        try (var found = readerStatement.executeQuery("SELECT COUNT(*) FROM NULLS_T WHERE A = 10")) {
            assert found.next();
            equal("nullable composite prefix", 2, found.getLong(1));
        }
        equal("nullable suffix range", 2,
                count(readerStatement, "SELECT COUNT(*) FROM NULLS_T WHERE A BETWEEN 9 AND 11"));
        equal("nullable suffix residual", 1,
                count(readerStatement, "SELECT COUNT(*) FROM NULLS_T WHERE A = 10 AND B IS NULL"));
        try (var found = readerStatement.executeQuery(
                "SELECT ID FROM NULLS_T --DERBY-PROPERTIES index=NULLS_AB\n")) {
            assert found.next();
            equal("hint places non-null suffix first", 2, found.getLong(1));
            assert found.next();
            equal("hint includes null suffix", 1, found.getLong(1));
            assert !found.next();
        }
        statement.executeUpdate("UPDATE NULLS_T SET A = 11 WHERE ID = 1");
        try (var found = readerStatement.executeQuery("SELECT COUNT(*) FROM NULLS_T WHERE A = 10")) {
            assert found.next();
            equal("reader retains committed index", 2, found.getLong(1));
        }
        connection.rollback();
        equal("update nullable suffix", 1,
                statement.executeUpdate("UPDATE NULLS_T SET B = 30 WHERE ID = 1"));
        var savepoint = connection.setSavepoint("INDEX_SAVEPOINT");
        equal("move indexed prefix", 1,
                statement.executeUpdate("UPDATE NULLS_T SET A = 11 WHERE ID = 1"));
        equal("writer sees private root", 1, count(statement, "SELECT COUNT(*) FROM NULLS_T WHERE A = 11"));
        equal("reader sees old root", 0, count(readerStatement, "SELECT COUNT(*) FROM NULLS_T WHERE A = 11"));
        connection.rollback(savepoint);
        equal("savepoint restores index", 2, count(statement, "SELECT COUNT(*) FROM NULLS_T WHERE A = 10"));
        connection.commit();
        equal("commit publishes changed nullable key", 1,
                count(readerStatement, "SELECT COUNT(*) FROM NULLS_T WHERE A = 10 AND B = 30"));
        equal("delete nullable prefix", 2, statement.executeUpdate("DELETE FROM NULLS_T WHERE A = 10"));
        equal("reader sees deleted rows until commit", 2,
                count(readerStatement, "SELECT COUNT(*) FROM NULLS_T WHERE A = 10"));
        connection.rollback();
        equal("rollback restores physical entries", 2,
                count(statement, "SELECT COUNT(*) FROM NULLS_T WHERE A = 10"));
        statement.executeUpdate("CREATE INDEX NULLS_B ON NULLS_T (B)");
        connection.commit();
        equal("DDL-only commit publishes index", 1,
                count(readerStatement, "SELECT COUNT(*) FROM NULLS_T --DERBY-PROPERTIES index=NULLS_B\nWHERE B = 30"));
        statement.executeUpdate("DROP INDEX NULLS_B");
        connection.rollback();
        equal("DDL rollback restores index", 1,
                count(readerStatement, "SELECT COUNT(*) FROM NULLS_T --DERBY-PROPERTIES index=NULLS_B\nWHERE B = 30"));
        statement.executeUpdate("CREATE TABLE BIG_T (V BIGINT PRIMARY KEY)");
        statement.executeUpdate("INSERT INTO BIG_T VALUES (9007199254740993)");
        try (var query = connection.prepareStatement("SELECT COUNT(*) FROM BIG_T WHERE V = ?")) {
            query.setDouble(1, 9007199254740992d);
            try (var found = query.executeQuery()) {
                assert found.next();
                equal("floating comparison rounding", 1, found.getLong(1));
            }
        }
        statement.executeUpdate("CREATE TABLE UN_T (A INT, B INT, V INT)");
        statement.executeUpdate("CREATE UNIQUE INDEX UN_AB ON UN_T (A, B)");
        statement.executeUpdate("INSERT INTO UN_T VALUES (1, NULL, 0), (1, NULL, 1)");
        equal("nullable unique prefix", 2, count(statement, "SELECT COUNT(*) FROM UN_T WHERE A = 1"));
        equal("nullable unique update", 2, statement.executeUpdate("UPDATE UN_T SET V = 2 WHERE A = 1"));
        equal("nullable unique delete", 2, statement.executeUpdate("DELETE FROM UN_T WHERE A = 1"));
    }
}

static long count(java.sql.Statement statement, String sql) throws Exception {
    try (var rows = statement.executeQuery(sql)) {
        if (!rows.next()) throw new AssertionError("missing count");
        return rows.getLong(1);
    }
}

static void equal(String subject, long expected, long actual) {
    if (expected != actual) {
        throw new AssertionError(subject + " expected " + expected + " but was " + actual);
    }
}
