import module java.sql;
import java.lang.management.ManagementFactory;

void main(String[] args) throws Exception {
    if (args.length != 3 || !List.of("individual", "batch", "incremental", "update", "delete").contains(args[1])
            || !List.of("commit", "rollback").contains(args[2])
            || args[1].equals("incremental") && args[2].equals("rollback")) {
        throw new IllegalArgumentException("Usage: StorageWorkloads <rows> <individual|batch|incremental|update|delete> <commit|rollback>");
    }
    var count = Integer.parseInt(args[0]);
    var workload = args[1];
    var ending = args[2];
    if (count < 1) {
        throw new IllegalArgumentException("rows must be positive");
    }
    var threadBean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    if (!threadBean.isThreadAllocatedMemorySupported()) {
        throw new IllegalStateException("Thread allocation accounting is unavailable");
    }
    threadBean.setThreadAllocatedMemoryEnabled(true);
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:storage-workloads;create=true");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (V INT)");
        connection.setAutoCommit(false);
        if (workload.equals("update") || workload.equals("delete")) {
            seed(connection, count);
        }
        var thread = Thread.currentThread().threadId();
        var allocation = threadBean.getThreadAllocatedBytes(thread);
        var gcCount = gcCount();
        var gcMillis = gcMillis();
        var start = System.nanoTime();
        switch (workload) {
            case "individual" -> insert(connection, count, 1, 0);
            case "batch" -> insert(connection, count, 500, 0);
            case "incremental" -> insert(connection, count, 500, 10_000);
            case "update" -> change(connection, count, true);
            case "delete" -> change(connection, count, false);
            default -> throw new IllegalArgumentException(workload);
        }
        var operationsEnd = System.nanoTime();
        var operationAllocation = threadBean.getThreadAllocatedBytes(thread) - allocation;
        if (ending.equals("commit")) {
            connection.commit();
        } else {
            connection.rollback();
        }
        var end = System.nanoTime();
        var totalAllocation = threadBean.getThreadAllocatedBytes(thread) - allocation;
        var heapUsed = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        var collections = delta(gcCount, gcCount());
        var collectionMillis = delta(gcMillis, gcMillis());
        var expected = switch (workload) {
            case "individual", "batch" -> ending.equals("commit") ? count : 0;
            case "incremental", "update" -> count;
            case "delete" -> ending.equals("commit") ? 0 : count;
            default -> throw new IllegalArgumentException(workload);
        };
        try (var rows = statement.executeQuery("SELECT COUNT(*) FROM T")) {
            if (!rows.next() || rows.getLong(1) != expected) {
                throw new AssertionError("incorrect row count");
            }
        }
        if (workload.equals("update")) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM T WHERE V = 0")) {
                if (!rows.next() || rows.getLong(1) != (ending.equals("commit") ? 0 : 1)) {
                    throw new AssertionError("incorrect update result");
                }
            }
        }
        System.out.printf(Locale.ROOT,
                "rows=%d workload=%s end=%s operation_ms=%.3f end_ms=%.3f rows_per_second=%.1f "
                        + "operation_alloc_bytes=%d total_alloc_bytes=%d heap_used_bytes=%d gc_count=%d gc_ms=%d peak_rss_kib=%s%n",
                count, workload, ending, (operationsEnd - start) / 1_000_000.0, (end - operationsEnd) / 1_000_000.0,
                count * 1_000_000_000.0 / (operationsEnd - start), operationAllocation, totalAllocation, heapUsed,
                collections, collectionMillis, peakRss());
    }
}

void seed(Connection connection, int count) throws SQLException {
    insert(connection, count, 500, 500);
    connection.commit();
}

void insert(Connection connection, int count, int batch, int interval) throws SQLException {
    try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?)")) {
        for (var index = 0; index < count; index++) {
            insert.setInt(1, index);
            if (batch == 1) {
                insert.executeUpdate();
            } else {
                insert.addBatch();
                if ((index + 1) % batch == 0 || index + 1 == count) {
                    insert.executeBatch();
                }
            }
            if (interval > 0 && (index + 1) % interval == 0) {
                connection.commit();
            }
        }
    }
}

void change(Connection connection, int count, boolean update) throws SQLException {
    var sql = update ? "UPDATE T SET V = V + 1 WHERE V = ?" : "DELETE FROM T WHERE V = ?";
    try (var statement = connection.prepareStatement(sql)) {
        for (var index = count - 1; index >= 0; index--) {
            statement.setInt(1, index);
            if (statement.executeUpdate() != 1) {
                throw new AssertionError("expected one affected row");
            }
        }
    }
}

long gcCount() {
    var counts = ManagementFactory.getGarbageCollectorMXBeans().stream()
            .mapToLong(bean -> bean.getCollectionCount()).toArray();
    return Arrays.stream(counts).anyMatch(value -> value < 0) ? -1 : Arrays.stream(counts).sum();
}

long gcMillis() {
    var times = ManagementFactory.getGarbageCollectorMXBeans().stream()
            .mapToLong(bean -> bean.getCollectionTime()).toArray();
    return Arrays.stream(times).anyMatch(value -> value < 0) ? -1 : Arrays.stream(times).sum();
}

long delta(long before, long after) {
    return before < 0 || after < 0 ? -1 : after - before;
}

String peakRss() throws IOException {
    var status = Path.of("/proc/self/status");
    if (!Files.isRegularFile(status)) {
        return "unavailable";
    }
    try (var lines = Files.lines(status)) {
        return lines.filter(line -> line.startsWith("VmHWM:"))
                .map(line -> line.substring("VmHWM:".length()).strip().split("\\s+")[0])
                .findFirst().orElse("unavailable");
    }
}
