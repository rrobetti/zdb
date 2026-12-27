# Storage measurements and limits

Tests insert rows into an empty table and count the work ZDB does. They check
that each insert adds one undo record without copying earlier rows. They
also check that inserts use at most one page per 256 rows and that updating
the directory at commit takes at most 11 steps per changed page. These counts
do not measure how many bytes stay in memory.

## Isolated workload

Each result below is the median of three fresh JVM runs with a 768 MiB heap.
Allocation is all memory allocated by the calling thread during the
operations, including SQL and JDBC work, not just storage or undo.

| Workload | Before: allocation | Paged: allocation | Before: operation time | Paged: operation time |
|---|---:|---:|---:|---:|
| 10,000 individual inserts, commit | 711.3 MiB | 138.8 MiB | 2,099.6 ms | 788.2 ms |
| 10,000 individual inserts, rollback | 711.1 MiB | 138.8 MiB | 1,715.5 ms | 951.6 ms |
| 1,000 individual updates, commit | 462.7 MiB | 515.3 MiB | 822.1 ms | 1,300.2 ms |
| 20,000 inserts, incremental commits | 2,560.7 MiB | 273.1 MiB | 4,629.0 ms | 1,077.4 ms |

The insert allocation difference does **not** establish the 80%
storage-and-undo-only target. Updates allocated more with pages in these
samples. Other work ran on the shared machine, so times are not controlled
speedup comparisons. See [all samples](../benchmarks/results/incremental-storage-isolated.txt)
for ranges, heap, GC and RSS data. The paged 100,000-insert commit and
rollback cases also completed with the fixed heap; there was no corresponding
100,000-row baseline sample.

## External benchmark

- Three paged runs in each transaction mode loaded and validated 70,000
  physical rows. The baseline single-transaction attempt ran out of memory
  after the supervisor last observed 39,000 rows.
- At 70,000 rows with incremental commits, median load time was 389.10 seconds
  before and 412.78 seconds with pages; median peak loading RSS was 874.2 MiB
  before and 380.8 MiB with pages.
- The baseline incremental 350,000-row attempt ran out of memory after
  27,500 rows were last observed. Paged 350,000-row attempts reached the
  1,800-second deadline after 53,500 rows in single-transaction mode and
  56,500 in incremental mode were last observed.
- Further repetitions at the failed size and the 700,000-row cases were
  skipped. The shared machine makes times and RSS unsuitable for controlled
  speedup comparisons. These reports do not measure heap allocation, GC,
  or undo-history bytes. See the [raw results](../benchmarks/results/).

## Reproduce

Build the revision under test with `java -jar zb.jar`, then run each isolated
sample in a fresh JVM:

```sh
java -Xms768m -Xmx768m --source 25 --class-path /path/to/zdb.jar \
  benchmarks/StorageWorkloads.java 10000 individual commit
```

Workloads are `individual`, `batch`, `incremental`, `update`, or `delete`;
the ending is `commit` or `rollback` (incremental commits every 10,000 rows).
The external benchmark uses `rrobetti/java-embedded-db-benchmark` at
`4306b500efee2c3ee05f21f3ace31da1e2cb11e5`. Set `ZDB_JAR` to the absolute
path of the built revision:

```sh
python3 scripts/scenarios/ingestion_comparison.py --engines zdb \
  --sizes 1000,10000,50000,100000 --repetitions 3 \
  --payload 128 --batch-size 500 --incremental-interval 10000 \
  --memory-budget 4g --jvm-heap 768m --child-deadline 1800 --seed 42 \
  --output /path/to/new-results-directory
```

Base-row counts correspond to 7,000, 70,000, 350,000 and 700,000 physical
rows.

## Constraint-index work counts

The added complexity test performs 10,000 individual inserts with one
primary key and a row-local CHECK. It verifies 10,000 exact key lookups,
10,000 key insertions, 10,000 CHECK evaluations, and no index rebuilds
during those writes. A reverse-index test deletes an unreferenced parent
beside 500 unrelated children and verifies that none of those children are
visited. These counts show the work grows with changed and matching rows;
they are not timing or memory measurements.

With 0, 100, and 1,000 unrelated foreign keys, individual inserts perform no
database-wide reconciliation, unrelated relationship visits, or index
rebuilds. Deleting 1,000, 2,000, and 10,000 parents with one cascading child
each shows linear reverse-candidate and draft-delta visits; tests also roll the
deletes back fully and to a savepoint. These are operation counts, not timing
or memory measurements.

No controlled PR #3 comparison or external benchmark was run for constraint
indexes. Peak RSS, retained index memory, allocations, GC, and the 100,000
constrained-row heap target remain unmeasured. The earlier paging measurements
above are not evidence of constraint-index speedup.

The paged physical query-index changes have not been benchmarked
against PR #4. In particular, the retained-memory overhead of the B+ tree
(including its duplicate row-ID references beside the exact
constraint map), insertion throughput, lookup latency, range traversal, GC,
and snapshot retention have not been measured.

A Java 25 thread-allocation probe used a 768 MiB heap, five warm-up point
queries, and three repetitions of 20 queries. Per SELECT, PR #4 allocated
491–565 KB at 1,000 rows and about 4,740 KB at 10,000 rows. PR #6 before
integration allocated about 2,837 KB and 38,848 KB. The paged tree allocated
23–25 KB and 23–28 KB respectively. These are allocated bytes, not retained
heap, RSS, or throughput measurements.

Unmet work includes the full randomized type/equality matrix, transactional
DDL, recovery, savepoint, and concurrency interleavings;
and counters for hash collisions/resizing and index undo. Existing tests cover
the current INSERT/UPDATE/DELETE, cascade, rollback, recovery, and writer-role
regressions, but do not replace that full matrix.

[Back to reads and changes](incremental-storage.md)
