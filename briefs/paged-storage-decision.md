# ADR: Use paged transaction storage

**Status:** Accepted

In the context of transactions that change many rows, we have decided to
store rows in copy-on-write pages and keep undo records for individual row
changes, to reduce whole-table copying and retained history, accepting the
extra implementation complexity and page copies. Queries and some constraint
checks still scan rows, and commit still journals whole changed tables.

[Back to reads and changes](incremental-storage.md)

## ADR: Use exact indexes for constraint checks

**Status:** Accepted

In the context of writes that repeatedly scan existing keys and child rows,
we have decided to keep exact constraint indexes beside database row storage,
to make constraint checks proportional to changed keys and matching child
rows, accepting extra retained memory and keeping the indexes private to the
single writer.

## ADR: Version physical query indexes

**Status:** Accepted

In the context of primary and unique lookups, non-unique SQL indexes, and
range predicates, we have decided to evolve `ConstraintIndexes` into the
logical-index registry. Its hash maps preserve exact constraint equality and
duplicate-owner lookup. A separate immutable paged B+ tree supplies ordered
query access; both structures retain row-ID references and their memory cost
has not yet been measured. Constraint maps exclude NULL keys; physical trees
include them. A row ID breaks ties between duplicate physical keys.

The query and mutation selectors use an index only for a supported
equality, range or leftmost-prefix predicate.  Every returned candidate row is
checked by the original WHERE expression before it is changed or returned.
Unsupported expressions and joins continue to use the existing scan path.
Readers capture committed roots with schema and rows under the publication
monitor. The writer uses private roots and records prior roots for undo and
savepoints. Before journaling, it prepares an immutable root directory; after
the journal succeeds, the existing publication lock protects the root, row,
and schema publication. Abort and failed-statement cleanup discard private
roots. Recovery rebuilds derived roots from restored rows and schema.

### Alternatives considered

| Structure | Equality | Range | Mutation | Snapshot/memory trade-off | Complexity |
|---|---|---|---|---|---|
| SQLite-style B-tree | logarithmic | logarithmic seek plus matching entries | logarithmic | compact pages; page-level copy/write | mature, higher implementation scope |
| H2 MVStore/MVMap-style persistent tree | logarithmic | logarithmic seek plus matching entries | logarithmic path copy | immutable shared nodes fit reader snapshots | moderate/high |
| ART | near-constant for short keys | ordered traversal | key-length dependent | pointer-heavy nodes; good prefix behavior | high |
| Java hash map | expected constant | full scan | expected constant | cheap exact structure; snapshot needs isolation | low |
| Paged copy-on-write B+ tree (chosen query path) | logarithmic | logarithmic seek plus matching entries | logarithmic path copy | shares unchanged pages; duplicates row-ID references beside exact maps | moderate |

Tree pages hold at most 32 entries or children. Immutable pages are shared
between versions; traversal uses an ancestor stack rather than sibling links.
Writer-only exact and reverse foreign-key maps remain in place to preserve
constraint equality. Floating-point bounds conservatively fall back to scans.
