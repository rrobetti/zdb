import module java.sql;

void main() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:physical-differential;create=true");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE I (ID INT, A INT, B INT, V INT)");
        statement.executeUpdate("CREATE TABLE S (ID INT, A INT, B INT, V INT)");
        statement.executeUpdate("CREATE INDEX I_AB ON I (A, B)");
        connection.setAutoCommit(false);
        for (var id = 0; id < 80; id++) {
            var values = "(" + id + ", " + (id % 7) + ", " + (id % 3 == 0 ? "NULL" : id % 5) + ", 0)";
            statement.executeUpdate("INSERT INTO I VALUES " + values);
            statement.executeUpdate("INSERT INTO S VALUES " + values);
        }
        connection.commit();
        var random = new Random(0x51a7);
        try (var indexedUpdate = connection.prepareStatement("UPDATE I SET V = ? WHERE A = ?");
                var scanUpdate = connection.prepareStatement("UPDATE S SET V = ? WHERE A = ?");
                var indexedDelete = connection.prepareStatement("DELETE FROM I WHERE ID = ?");
                var scanDelete = connection.prepareStatement("DELETE FROM S WHERE ID = ?");
                var indexedQuery = connection.prepareStatement("SELECT ID, A, B, V FROM I WHERE A BETWEEN ? AND ? ORDER BY ID");
                var scanQuery = connection.prepareStatement("SELECT ID, A, B, V FROM S WHERE A BETWEEN ? AND ? ORDER BY ID")) {
            for (var operation = 0; operation < 10_000; operation++) {
                var a = random.nextInt(9) - 1;
                var value = random.nextInt(1_000);
                indexedUpdate.setInt(1, value);
                indexedUpdate.setInt(2, a);
                scanUpdate.setInt(1, value);
                scanUpdate.setInt(2, a);
                equal("update count", indexedUpdate.executeUpdate(), scanUpdate.executeUpdate());
                if (operation % 100 == 0) {
                    var id = random.nextInt(80);
                    indexedDelete.setInt(1, id);
                    scanDelete.setInt(1, id);
                    equal("delete count", indexedDelete.executeUpdate(), scanDelete.executeUpdate());
                    var values = "(" + id + ", " + (id % 7) + ", "
                            + (operation % 200 == 0 ? "NULL" : id % 5) + ", " + value + ")";
                    statement.executeUpdate("INSERT INTO I VALUES " + values);
                    statement.executeUpdate("INSERT INTO S VALUES " + values);
                    var high = a + 2;
                    indexedQuery.setInt(1, a);
                    indexedQuery.setInt(2, high);
                    scanQuery.setInt(1, a);
                    scanQuery.setInt(2, high);
                    equal("range rows", rows(indexedQuery), rows(scanQuery));
                    equal("all rows", rows(statement, "I"), rows(statement, "S"));
                    connection.commit();
                }
            }
        }
    }
}

List<List<Object>> rows(PreparedStatement statement) throws SQLException {
    try (var result = statement.executeQuery()) {
        return rows(result);
    }
}

List<List<Object>> rows(Statement statement, String table) throws SQLException {
    try (var result = statement.executeQuery("SELECT ID, A, B, V FROM " + table + " ORDER BY ID")) {
        return rows(result);
    }
}

List<List<Object>> rows(ResultSet result) throws SQLException {
    var rows = new ArrayList<List<Object>>();
    while (result.next()) rows.add(Arrays.asList(result.getObject(1), result.getObject(2), result.getObject(3), result.getObject(4)));
    return rows;
}

void equal(String subject, Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) throw new AssertionError(subject + ": expected " + expected + " but was " + actual);
}
