# How ZDB reads and changes rows

ZDB keeps rows in memory in pages. A writer changes its own view; other
connections read committed data. For a persistent database, the journal
keeps committed changes on disk.

## Locks at a glance

**There is one exclusive writer role per database**, not one per table, page,
or row. Even writes to different tables must take turns. The first change
reserves this role until the transaction commits or rolls back. Another writer
waits, then gets a lock-timeout error if the configured limit expires
(60 seconds by default, configurable with `zdb.wait.limit`).

This design keeps transactions simple: there are no competing row-level
writers or row-lock deadlocks. The trade-off is that writes cannot run in
parallel, even on unrelated tables. Readers can use committed data while the
writer works.

An explicit `LOCK TABLE ... IN EXCLUSIVE MODE` also reserves the
database-wide writer role; it does not create independent table-level write
concurrency. `LOCK TABLE ... IN SHARE MODE` is accepted but has no effect.
The lock diagnostic table can still report an explicit table lock.

## Update: exclusive write flow

This shows an update with automatic commit disabled. Inserts and deletes
follow the same pattern.

```mermaid
flowchart TD
    A["UPDATE requested"] --> B["Reserve database-wide writer role"]
    B --> C["Draft changes and check constraints"]
    C --> D["Change private pages and record undo"]
    D --> E["Return row count; transaction stays open"]
    E --> F["COMMIT requested"]
    F --> G["Write and force journal to disk"]
    G --> H["Lock publication and publish schema + rows"]
    H --> I["Release writer role"]
```

- A failed statement leaves earlier successful statements in the transaction
  intact. Rollback uses undo records to reverse changes; rollback to a
  savepoint reverses only later changes.
- With automatic commit on, commit happens before the statement returns.
- The journal step applies to persistent databases. The existing journal format
  records the logical contents of changed tables, not individual page edits.
  Recovery reads the journal and rebuilds the pages. A journal failure does
  not publish the new view; a manual transaction remains open.
- Journal writing happens **before and outside** the publication lock, so
  ordinary readers do not wait for disk I/O. Backup captures committed data,
  not the writer's uncommitted changes.

## Read: a committed view

```mermaid
flowchart TD
    A["SELECT requested"] --> B["Acquire exclusive publication lock"]
    B --> C["Pick matching schema and row views"]
    C --> D["Release publication lock"]
    D --> E["Scan rows and return results"]
```

The publication lock is **exclusive**: only one reader or publisher can hold
it at a time. Readers take turns briefly to choose their views, then can scan
the same committed pages at the same time without holding that lock.

The schema describes the tables and columns; the row view points to their
data. Picking both while holding the same lock prevents a commit from
publishing between those choices. For example, a reader won't pair a table
definition from before a commit with rows from after it. This picks existing
views; it does not copy every row.

An ordinary read does not acquire the writer role or hold table, page, or
row locks. It can briefly wait for another reader to pick its views or for a
commit to publish, but not for the journal write. A later statement can see
a newer commit. A writer reads its own uncommitted changes. A read that marks
rows for later updates reserves the writer role instead.

For examples of reads and writes happening together, supported isolation, and
how long each control is held, see [reads, writes, and locks](storage-concurrency.md).
Publication includes transaction-end work and has no fixed time limit.

## Pages and ownership

A page holds up to 256 row slots. Published pages are not changed. When the
writer first changes an existing page, it copies that page and edits its
private copy; unchanged pages are shared.

For example, a table with 512 rows can fit in two full pages. Suppose one
transaction updates three rows on page 2, one statement at a time:

- **Before:** each update made a new list for all 512 rows. The transaction
  kept earlier lists so it could undo the updates.
- **Now:** the first update copies only page 2 (256 slots). The next two
  updates reuse that copy. Page 1 is shared, not copied. For each update,
  an undo record remembers the changed slot and its previous row.

The page copy contains references to rows; it does not duplicate every row's
contents. Keeping one page copy and three undo records can use much less
memory than keeping several whole-table lists. A long transaction still
accumulates undo records, and changing many pages still requires copies.

```mermaid
flowchart LR
    R["Reader: committed view"] --> P1["Page 1: unchanged"]
    W["Writer: private view"] --> P1
    R --> P2["Page 2: original"]
    W --> P3["Page 2: edited copy"]
    P2 -.->|copy on first change| P3
```

Other readers continue to see the original page 2 until commit. On commit,
the edited page becomes part of the new committed view. On rollback, undo
restores the writer's changes; unused copies can be discarded. Old pages
remain available while a reader or backup still needs them. Each row has a
table-scoped internal ID, so identical row values remain distinct.

### How a page is found

Each table has a page directory: an in-memory lookup structure that links
page numbers to pages, like a table of contents. It is not a folder or file
on disk. ZDB follows the links in the directory to find a page.

An internal row ID contains the table ID and a slot number. Divide the slot
number by 256 to get the page number; the remainder is its position on that
page. For example, slot 260 is on page 1 at position 4 (counting from zero).
The directory leads to page 1. A writer checks its edited pages first and
uses the committed directory if it has no edited copy.

An SQL value such as `id = 260` is **not** the internal slot number.

### Query indexes

The existing exact hash maps were **not replaced**. Each primary key, UNIQUE
constraint, and SQL index also has a paged, copy-on-write B+ tree ordered by
its indexed values. Both structures hold row IDs, not copies of rows. The hash
map keeps the existing exact constraint checks; the tree finds query candidates.
Keeping both costs extra memory, which has not yet been measured.

For example:

```sql
CREATE INDEX I ON T (A, B);
SELECT * FROM T WHERE A = 1 AND B = 2;
SELECT * FROM T WHERE A BETWEEN 1 AND 5;
```

An equality lookup can use the whole key `(A, B)` or its leftmost prefix
`(A)`, but not `B` alone. A supported range such as `BETWEEN` or `A > 1`
uses the first indexed column. Later columns do not narrow that range.
For a given index, an available equality prefix is tried before a range;
remaining conditions are checked afterwards. Some compound ranges and other
expressions fall back to a scan. SELECT, UPDATE, and DELETE recheck the
original WHERE condition on each candidate. Joins and subqueries use the
existing path.

An index hint names an existing index or key, for example:

```sql
SELECT * FROM T --DERBY-PROPERTIES index=I
WHERE A = 1;
```

The hint traverses the named index in index order; a separate eligible index
may first find WHERE candidates, which are then filtered in the hinted order.
If index traversal is unavailable, ZDB scans and sorts instead. An unknown
hint is rejected. Use `ORDER BY` when a particular result order is required.

Physical entries include NULL components; constraint maps still exclude them.
Readers keep the committed tree roots while a writer changes private roots.
Floating-point bounds and some unsupported comparisons use a scan to avoid
missing rows when SQL comparison differs from index ordering.

## Constraint checks

Before, every write rebuilt key sets and scanned referencing rows. Ten
thousand separate inserts could examine about 50 million earlier keys.
Now exact hash maps check primary keys, UNIQUE constraints, and unique SQL
indexes. Each entry points to a stable row ID; it does not keep another copy
of the row. Foreign keys use the parent's exact key map, and parent changes
use a reverse map to find only child row IDs that refer to that key.

### A small example

Imagine a parent table `P` and a child table `C`:

```sql
CREATE TABLE P (ID INT PRIMARY KEY);
CREATE TABLE C (ID INT PRIMARY KEY, P_ID INT,
    CONSTRAINT F FOREIGN KEY (P_ID) REFERENCES P (ID));
INSERT INTO P VALUES (1);
INSERT INTO C VALUES (10, 1), (11, 1);
```

Alongside the rows, ZDB keeps lookups like these (the row labels below stand
for internal row IDs, not copies of the rows):

| Lookup | Key | Points to |
|---|---|---|
| `P` primary key | `1` | parent row `1` |
| `C` primary key | `10` or `11` | the corresponding child row |
| `C` foreign key, in reverse | `1` | child rows `10` and `11` |

If another parent with ID `1` is inserted, ZDB finds `1` in the parent
lookup and rejects the duplicate. If a child references parent `2`, ZDB
looks for `2` in the parent lookup and rejects the insert if it is absent.
If parent `1` is deleted, the reverse lookup finds its two children so ZDB
can apply the foreign key's delete rule; here, the delete is rejected while
they still reference it.

When a write succeeds, ZDB updates the affected lookup entries as well as
the rows. A rollback or savepoint rollback reverses both together. The
lookups are shared by constraint checks and supported query execution.  Exact
hash entries preserve duplicate detection and point to stable row IDs; an
ordered view supports range and leftmost-prefix traversal.  Non-unique indexes
store sets of row IDs for one logical key.

### Keeping the lookups in step

The maps belong to the database. The existing one-writer rule protects them;
each row and map change adds a small undo action to the same transaction.
Savepoint rollback reverses only later actions. CHECK expressions that are
safe to compute from one row are parsed once and checked only for changed
rows. Expressions that may depend on other rows or the current time still
use the full-table check.

Indexes are initialized when the database starts or recovers, and reconciled
when their schema definitions change, not on every write. Ordered lookups
by table ID find incoming and outgoing foreign keys without searching unrelated
tables. Schema and index metadata roll back together.

```mermaid
flowchart LR
    D["Changed row slots"] --> U["Exact key maps"]
    D --> F["Parent key lookup"]
    D --> C["Changed-row CHECK"]
    F --> R["Reverse map: matching child row IDs"]
    U --> A["Apply row and map changes"]
    C --> A
    R --> A
    A --> X["Transaction undo"]
```

### INSERT with a primary and foreign key

```mermaid
flowchart TD
    A["INSERT"] --> B["Take database writer role"]
    B --> C["Check primary key in exact map"]
    C --> D["Find parent key in exact map"]
    D --> E["Check row-local CHECK"]
    E --> F["Write row slot and index entries"]
    F --> G["Register undo; commit or rollback"]
```

Rollback to a savepoint uses the same undo stack as row storage:

```mermaid
flowchart LR
    A["Earlier row and index changes"] --> S["Savepoint position"]
    S --> B["Later row and index changes"]
    B --> R["Rollback to savepoint"]
    R --> S
    S --> C["Keep earlier changes"]
```

The indexes use `StoredRows.RowId` so equal row values remain distinct. The
current `Row.key()` equality is unchanged; BLOB keys are still rejected.
These are constraint indexes only: SELECT and other query predicates still
scan rows. See [measurements and remaining limits](storage-measurements.md)
for deterministic work counts and benchmark status.

## More

- [Previous design and its problems](storage-before-paging.md)
- [Decision: paged storage](paged-storage-decision.md)
- [Measurements and limits](storage-measurements.md)

## Code

- [Writer role and publication](../src/main/java/airhacks/zdb/transactions/control/RunningWork.java)
- [Changes and validation](../src/main/java/airhacks/zdb/rows/control/Changes.java)
- [Constraint indexes](../src/main/java/airhacks/zdb/rows/control/ConstraintIndexes.java)
- [Pages and undo](../src/main/java/airhacks/zdb/rows/control/StoredRows.java)
- [Journal](../src/main/java/airhacks/zdb/recovery/control/StoredJournal.java)
