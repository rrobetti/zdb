import module java.sql;
import java.lang.management.ManagementFactory;

void main(String[] args) throws Exception {
    if (args.length != 2 || !(args[1].equals("commit") || args[1].equals("rollback"))) {
        throw new IllegalArgumentException("Usage: IndividualInserts <rows> <commit|rollback>");
    }
    var count = Integer.parseInt(args[0]);
    if (count < 1) {
        throw new IllegalArgumentException("rows must be positive");
    }
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    if (!bean.isThreadAllocatedMemorySupported()) {
        throw new IllegalStateException("Thread allocation accounting is unavailable");
    }
    bean.setThreadAllocatedMemoryEnabled(true);
    try (var connection = DriverManager.getConnection("jdbc:zdb:memory:individual-inserts;create=true");
            var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE T (V INT)");
        connection.setAutoCommit(false);
        try (var insert = connection.prepareStatement("INSERT INTO T VALUES (?)")) {
            var thread = Thread.currentThread().threadId();
            var startBytes = bean.getThreadAllocatedBytes(thread);
            var start = System.nanoTime();
            for (var index = 0; index < count; index++) {
                insert.setInt(1, index);
                insert.executeUpdate();
            }
            var inserted = System.nanoTime();
            var insertedBytes = bean.getThreadAllocatedBytes(thread) - startBytes;
            if (args[1].equals("commit")) {
                connection.commit();
            } else {
                connection.rollback();
            }
            var ended = System.nanoTime();
            var endBytes = bean.getThreadAllocatedBytes(thread) - startBytes;
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM T")) {
                if (!rows.next() || rows.getLong(1) != (args[1].equals("commit") ? count : 0)) {
                    throw new AssertionError("Unexpected row count after " + args[1]);
                }
            }
            System.out.printf("rows=%d end=%s insert_ms=%.3f end_ms=%.3f insert_alloc_bytes=%d total_alloc_bytes=%d%n",
                    count, args[1], (inserted - start) / 1_000_000.0, (ended - inserted) / 1_000_000.0,
                    insertedBytes, endBytes);
        }
    }
}
