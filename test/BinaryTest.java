import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;
import airhacks.zdb.recovery.control.RunningDatabases;
import airhacks.zdb.recovery.entity.Database;
import airhacks.zdb.sessions.boundary.Sessions;

void main() throws Exception {
    var place = Files.createTempDirectory("zdb-binary-").resolve("db");
    var url = "jdbc:zdb:" + place;
    var expected = new byte[] { 0, 1, -1, -128, 127 };
    try (var connection = DriverManager.getConnection(url + ";create=true")) {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE T (ID INT PRIMARY KEY, DATA BLOB(5))");
            try {
                statement.executeUpdate("CREATE UNIQUE INDEX BINARY_KEY ON T(DATA)");
                throw new AssertionError("BLOB index was accepted");
            } catch (SQLFeatureNotSupportedException expectedFailure) {
                assert "0A000".equals(expectedFailure.getSQLState()) : expectedFailure;
            }
        }
        connection.setAutoCommit(false);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?, ?)")) {
            var input = expected.clone();
            insert.setInt(1, 1);
            insert.setBytes(2, input);
            input[0] = 9;
            insert.addBatch();
            insert.setInt(1, 2);
            insert.setBytes(2, null);
            insert.addBatch();
            insert.setInt(1, 3);
            insert.setBytes(2, new byte[0]);
            insert.addBatch();
            assert Arrays.equals(new int[] { 1, 1, 1 }, insert.executeBatch());
        }
        connection.commit();
        try (var update = connection.prepareStatement("UPDATE T SET DATA = ? WHERE ID = 1")) {
            update.setBytes(1, new byte[] { 42 });
            update.executeUpdate();
        }
        try (var other = DriverManager.getConnection(url)) {
            checkRows(other, expected);
        }
        connection.rollback();
        checkRows(connection, expected);
        try (var comparison = connection.prepareStatement("SELECT ID FROM T WHERE DATA = ?")) {
            comparison.setBytes(1, expected);
            try {
                comparison.executeQuery();
                throw new AssertionError("BLOB comparison was accepted");
            } catch (SQLException expectedFailure) {
                assert "42818".equals(expectedFailure.getSQLState()) : expectedFailure;
            }
        }
        var session = Sessions.openSession(RunningDatabases.find(Database.at(place)).orElseThrow());
        var answer = Sessions.runStatement(session, "SELECT DATA FROM T WHERE ID = 1");
        ((byte[]) answer.rows().getFirst().getFirst())[0] = 77;
        Sessions.closeSession(session);
        checkRows(connection, expected);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (4, ?)")) {
            insert.setBytes(1, new byte[6]);
            try {
                insert.executeUpdate();
                throw new AssertionError("oversized BLOB was accepted");
            } catch (SQLException expectedFailure) {
                assert "22001".equals(expectedFailure.getSQLState()) : expectedFailure;
            }
        }
        connection.rollback();
    }
    new Databases().stopDatabase(RunningDatabases.find(Database.at(place)).orElseThrow());
    try (var connection = DriverManager.getConnection(url)) {
        checkRows(connection, expected);
    }
    new Databases().stopDatabase(RunningDatabases.find(Database.at(place)).orElseThrow());
    largeValue();
}

void largeValue() throws SQLException {
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:binary-large;create=true");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (DATA BINARY LARGE OBJECT)");
        var bytes = new byte[131072];
        new Random(42).nextBytes(bytes);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?)")) {
            insert.setBytes(1, bytes);
            insert.executeUpdate();
        }
        try (var rows = statement.executeQuery("SELECT DATA FROM T")) {
            assert rows.next();
            assert Arrays.equals(bytes, rows.getBytes(1));
        }
    }
}

void checkRows(Connection connection, byte[] expected) throws SQLException {
    try (var statement = connection.createStatement();
            var rows = statement.executeQuery("SELECT ID, DATA FROM T ORDER BY ID")) {
        assert rows.next();
        var first = rows.getBytes(2);
        assert Arrays.equals(expected, first);
        first[0] = 99;
        assert Arrays.equals(expected, rows.getBytes("DATA"));
        var object = (Blob) rows.getObject(2);
        object.setBytes(1, new byte[] { 99 });
        assert Arrays.equals(expected, rows.getBlob("DATA").getBytes(1, expected.length));
        assert Arrays.equals(expected, rows.getObject("DATA", byte[].class));
        assert !rows.wasNull();
        assert rows.next();
        assert rows.getBytes("DATA") == null;
        assert rows.wasNull();
        assert rows.next();
        assert rows.getBytes(2).length == 0;
        assert !rows.wasNull();
        assert !rows.next();
    }
}
