import module java.sql;

static final long SEED = 42L;
static final int OPERATIONS = 3000;

record Snapshot(Savepoint savepoint, List<Integer> first, List<Integer> second) {
}

void main() throws Exception {
    var steps = new ArrayList<String>();
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:storage-model;create=true")) {
        execute(connection, "CREATE TABLE A (V INT)");
        execute(connection, "CREATE TABLE B (V INT)");
        connection.setAutoCommit(false);
        var random = new Random(SEED);
        var tables = List.of(new ArrayList<Integer>(), new ArrayList<Integer>());
        var committed = copy(tables);
        var savepoints = new ArrayList<Snapshot>();
        try {
            for (var operation = 0; operation < OPERATIONS; operation++) {
                var which = random.nextInt(2);
                var table = which == 0 ? "A" : "B";
                var values = tables.get(which);
                var match = random.nextInt(6);
                var replacement = random.nextInt(5) == 0 ? null : random.nextInt(6);
                switch (random.nextInt(7)) {
                    case 0 -> {
                        var sql = "INSERT INTO " + table + " VALUES (" + literal(replacement) + ")";
                        steps.add(sql);
                        execute(connection, sql);
                        values.add(replacement);
                    }
                    case 1 -> {
                        var sql = "UPDATE " + table + " SET V = " + literal(replacement) + " WHERE V = " + match;
                        steps.add(sql);
                        execute(connection, sql);
                        values.replaceAll(value -> Objects.equals(value, match) ? replacement : value);
                    }
                    case 2 -> {
                        var sql = "DELETE FROM " + table + " WHERE V = " + match;
                        steps.add(sql);
                        execute(connection, sql);
                        values.removeIf(value -> Objects.equals(value, match));
                    }
                    case 3 -> {
                        steps.add("COMMIT");
                        connection.commit();
                        committed = copy(tables);
                        savepoints.clear();
                    }
                    case 4 -> {
                        steps.add("ROLLBACK");
                        connection.rollback();
                        restore(tables, committed);
                        savepoints.clear();
                    }
                    case 5 -> {
                        steps.add("SAVEPOINT S" + operation);
                        var savepoint = connection.setSavepoint("S" + operation);
                        savepoints.add(new Snapshot(savepoint, new ArrayList<>(tables.get(0)), new ArrayList<>(tables.get(1))));
                    }
                    case 6 -> {
                        if (!savepoints.isEmpty()) {
                            var index = random.nextInt(savepoints.size());
                            var snapshot = savepoints.get(index);
                            steps.add("ROLLBACK TO " + snapshot.savepoint().getSavepointName());
                            connection.rollback(snapshot.savepoint());
                            restore(tables, List.of(snapshot.first(), snapshot.second()));
                            savepoints.subList(index + 1, savepoints.size()).clear();
                        }
                    }
                }
                verify(connection, "A", tables.get(0));
                verify(connection, "B", tables.get(1));
            }
        } catch (Exception | AssertionError failure) {
            throw new AssertionError("seed=" + SEED + ", operations=" + steps, failure);
        }
    }
}

String literal(Integer value) {
    return value == null ? "NULL" : value.toString();
}

List<List<Integer>> copy(List<ArrayList<Integer>> tables) {
    return List.of(new ArrayList<>(tables.get(0)), new ArrayList<>(tables.get(1)));
}

void restore(List<ArrayList<Integer>> tables, List<? extends List<Integer>> saved) {
    for (var index = 0; index < tables.size(); index++) {
        tables.get(index).clear();
        tables.get(index).addAll(saved.get(index));
    }
}

void execute(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
        statement.executeUpdate(sql);
    }
}

void verify(Connection connection, String table, List<Integer> expected) throws SQLException {
    var actual = new ArrayList<Integer>();
    try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT V FROM " + table)) {
        while (rows.next()) {
            var value = rows.getObject(1);
            actual.add(value == null ? null : ((Number) value).intValue());
        }
    }
    var sorted = new ArrayList<>(expected);
    var order = Comparator.nullsFirst(Comparator.<Integer>naturalOrder());
    sorted.sort(order);
    actual.sort(order);
    if (!sorted.equals(actual)) {
        throw new AssertionError(table + ": expected " + sorted + " but was " + actual);
    }
}
