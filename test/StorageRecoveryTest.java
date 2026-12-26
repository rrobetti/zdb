import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;
import airhacks.zdb.recovery.control.RunningDatabases;
import airhacks.zdb.recovery.entity.Database;

void main() throws Exception {
    var folder = Files.createTempDirectory("zdb-paged-recovery-");
    var place = folder.resolve("original");
    Files.createDirectories(place);
    Files.copy(Path.of("test/fixtures/pr2-baseline/zdb.log"), place.resolve("zdb.log"));
    var url = "jdbc:zdb:" + place;
    try (var connection = DriverManager.getConnection(url)) {
        baseline(connection);
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE COMMITTED_EXTRA (V INT UNIQUE)");
        }
        var running = RunningDatabases.find(Database.at(place)).orElseThrow();
        var committedNames = running.definitions().seenBy(null).generatedNames();
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM T WHERE ID = 4");
            statement.executeUpdate("INSERT INTO T (ID) VALUES (999)");
            statement.executeUpdate("CREATE TABLE UNCOMMITTED_EXTRA (V INT UNIQUE)");
        }
        var backup = folder.resolve("backup");
        new Databases().copyDatabase(running, backup);
        try (var copied = DriverManager.getConnection("jdbc:zdb:" + backup)) {
            baseline(copied);
            try (var tables = copied.getMetaData().getTables(null, "APP", "UNCOMMITTED_EXTRA", null)) {
                equal(false, tables.next());
            }
            equal(committedNames, RunningDatabases.find(Database.at(backup)).orElseThrow()
                    .definitions().seenBy(null).generatedNames());
        }
        stop(backup);
        connection.rollback();
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM T WHERE ID = 3");
        }
        try (var update = connection.prepareStatement("UPDATE T SET DATA = ? WHERE ID = 4")) {
            update.setBytes(1, bytes(901));
            update.executeUpdate();
        }
        connection.commit();
    }
    stop(place);
    try (var reopened = DriverManager.getConnection(url)) {
        equal(518L, scalar(reopened, "SELECT COUNT(*) FROM T"));
        equal(0L, scalar(reopened, "SELECT COUNT(*) FROM T WHERE ID = 3"));
        equal(bytes(901), blob(reopened, 4));
    }
    stop(place);

    var command = List.of(ProcessHandle.current().info().command().orElse("java"), "-ea", "--source", "25",
            "--class-path", System.getProperty("java.class.path"), "test/OtherApplication.java", place.toString(),
            "AUTOCOMMIT OFF", "DELETE FROM T WHERE ID = 4", "INSERT INTO T (ID) VALUES (998)", "HALT");
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    equal("ready", process.inputReader().readLine());
    equal(0, process.waitFor());
    try (var recovered = DriverManager.getConnection(url)) {
        equal(518L, scalar(recovered, "SELECT COUNT(*) FROM T"));
        equal(bytes(901), blob(recovered, 4));
        equal(0L, scalar(recovered, "SELECT COUNT(*) FROM T WHERE ID = 998"));
    }
    stop(place);
}

void baseline(Connection connection) throws SQLException {
    equal(519L, scalar(connection, "SELECT COUNT(*) FROM T"));
    try (var statement = connection.createStatement();
            var rows = statement.executeQuery("SELECT ID, DATA FROM T ORDER BY ID")) {
        for (var index = 0; index < 520; index++) {
            if (index == 2) {
                continue;
            }
            if (!rows.next()) {
                throw new AssertionError("missing baseline row " + index);
            }
            equal((long) index, rows.getLong(1));
            equal(bytes(index == 1 ? 900 : index), rows.getBytes(2));
        }
        if (rows.next()) {
            throw new AssertionError("unexpected baseline row");
        }
    }
}

long scalar(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
        if (!rows.next()) {
            throw new AssertionError("missing scalar result");
        }
        return rows.getLong(1);
    }
}

byte[] blob(Connection connection, int id) throws SQLException {
    try (var query = connection.prepareStatement("SELECT DATA FROM T WHERE ID = ?")) {
        query.setInt(1, id);
        try (var rows = query.executeQuery()) {
            if (!rows.next()) {
                throw new AssertionError("missing row " + id);
            }
            return rows.getBytes(1);
        }
    }
}

byte[] bytes(int value) {
    return new byte[] { (byte) value, (byte) (value >>> 8), 0, -1, 42, -128, 127, 3 };
}

void stop(Path place) {
    new Databases().stopDatabase(RunningDatabases.find(Database.at(place)).orElseThrow());
}

void equal(Object expected, Object actual) {
    var equal = expected instanceof byte[] left && actual instanceof byte[] right
            ? Arrays.equals(left, right) : Objects.equals(expected, actual);
    if (!equal) {
        throw new AssertionError("expected " + expected + " but was " + actual);
    }
}
