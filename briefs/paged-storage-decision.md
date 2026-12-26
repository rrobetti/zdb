# ADR: Use paged transaction storage

**Status:** Accepted

In the context of transactions that change many rows, we have decided to
store rows in copy-on-write pages and keep undo records for individual row
changes, to reduce whole-table copying and retained history, accepting the
extra implementation complexity and page copies. Queries and some constraint
checks still scan rows, and commit still journals whole changed tables.

[Back to reads and changes](incremental-storage.md)
