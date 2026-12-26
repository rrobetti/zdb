import module java.sql;
import airhacks.zdb.recovery.boundary.Databases;
import airhacks.zdb.recovery.control.RunningDatabases;
import airhacks.zdb.recovery.entity.Database;

void main(String[] args) throws Exception {
    if (args.length != 1) {
        throw new IllegalArgumentException("Expected a new database path");
    }
    var place = Path.of(args[0]).toAbsolutePath();
    try (var connection = DriverManager.getConnection("jdbc:zdb:" + place + ";create=true");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (ID INT, DATA BLOB(8))");
        connection.setAutoCommit(false);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?, ?)")) {
            for (var index = 0; index < 520; index++) {
                insert.setInt(1, index);
                insert.setBytes(2, bytes(index));
                insert.executeUpdate();
            }
        }
        connection.commit();
        statement.executeUpdate("DELETE FROM T WHERE ID = 2");
        try (var update = connection.prepareStatement("UPDATE T SET DATA = ? WHERE ID = 1")) {
            update.setBytes(1, bytes(900));
            update.executeUpdate();
        }
        connection.commit();
        statement.executeUpdate("INSERT INTO T (ID) VALUES (999)");
    }
    new Databases().stopDatabase(RunningDatabases.find(Database.at(place)).orElseThrow());
}

byte[] bytes(int value) {
    return new byte[] { (byte) value, (byte) (value >>> 8), 0, -1, 42, -128, 127, 3 };
}
