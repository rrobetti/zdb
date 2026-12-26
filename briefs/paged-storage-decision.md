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
