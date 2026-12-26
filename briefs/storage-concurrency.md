# Reads, writes, and locks

ZDB supports **READ COMMITTED** only. A query sees committed changes captured
when it starts, plus its own transaction's changes. Another query in the same
transaction can see newer changes that another transaction has committed.
READ UNCOMMITTED, REPEATABLE READ, and SERIALIZABLE are not supported;
requesting one is rejected.

## Two different controls

| Control | What it does | How long it is held |
|---|---|---|
| Publication lock | Keeps the schema and row views consistent when a query captures them or a commit publishes them. Only one capture or publication uses it at a time. | For the capture or publication work, not the whole query or journal write. There is no fixed time limit; publication includes transaction-end work and can take longer for more changes. |
| Writer role | Allows only one transaction to change data at a time. Readers do not need this role. | From the first change until the transaction commits or rolls back. An explicit exclusive table lock or a query marking rows for update can reserve it earlier. |

With automatic commit, each statement is its own transaction. With automatic
commit off, the writer role stays reserved across statements until the
application commits or rolls back. A failed manual commit caused by a journal
error leaves the transaction open and its writer role reserved.

The publication lock is **not** a shared read lock: even two captures take turns.
It is released before a query reads its rows. During commit, the journal write
happens before and outside this lock. The writer role is not a lock held by
readers while they read.

## What is a snapshot?

A snapshot records references to the committed schema and row storage at a
point in time; taking it does **not** copy all the rows. The committed pages
are not changed in place. If a writer changes a row on a committed page, it
makes a private copy of that page and changes the copy. An existing reader can
keep using the old page; after commit, a new reader can use the new one.

```mermaid
flowchart LR
    reader["Existing query"] --> old["Old committed page<br/>value: 10"]
    writer["Writer"] --> new["Writer's page copy<br/>value: 20"]
    old -.->|"writer copies page"| new
    later["Query after commit"] --> new
```

The old page can be reclaimed when no reader, cursor, backup, or other active
view needs it. A snapshot therefore avoids copying all rows for a read, but
old pages may stay in memory while they are still needed.

## Examples

Each example starts with a committed value of `10` and separate connections,
unless stated otherwise.

1. **A query starts before a commit.** The reader captures its snapshot and
   releases the publication lock. A writer changes `10` to `20` and commits.
   The running query still sees `10`; a query started after the commit sees
   `20`. The writer holds its role until commit and the publication lock during
   publication.
2. **A query starts before the writer commits.** The writer changes `10` to
   `20` but has not committed. Another connection captures a snapshot and sees
   `10`. The writer's own query sees its uncommitted `20`. The reader does not
   wait for the writer role.
3. **A query starts during publication.** The reader waits for the publication
   lock. Once publication finishes and the reader captures its snapshot, it
   sees `20`. The reader does not wait for the journal write itself.
4. **Two writers try to change data.** Writer A has made a change and holds
   the writer role. Writer B waits until A commits or rolls back, or receives
   the existing writer timeout. Readers can continue to capture committed
   views, except while another capture or publication holds the publication
   lock.
5. **The writer rolls back.** The writer has changed `10` to `20` without
   committing. Other connections still see `10`. Rollback discards the change
   and releases the writer role; later queries still see `10`.

These are not guarantees about a fixed lock duration or a performance
comparison with shared read locks. See [how ZDB reads and changes rows](incremental-storage.md)
for the wider storage picture.

## Source checkpoints

- [Publication, journal ordering, and writer-role waits](../src/main/java/airhacks/zdb/transactions/control/RunningWork.java).
- [Query snapshot capture](../src/main/java/airhacks/zdb/query/control/StatedQuestions.java).
- [Committed views, writer pages, and publication](../src/main/java/airhacks/zdb/rows/control/StoredRows.java).
- [Supported isolation levels](../src/main/java/airhacks/zdb/transactions/control/StatedWork.java).
