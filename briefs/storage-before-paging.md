# Before paged storage

Each row-changing statement built a new list for the whole table. To support
rollback, the transaction kept the earlier list.

For example, inserting one row at a time kept a list of one row, then two,
then three, and so on until commit or rollback. The repeated copies took more
memory and work as the table grew. A long transaction could run out of memory.

Now ZDB changes pages and keeps an undo record for each changed row instead
of retaining earlier whole-table lists. It still scans rows for queries and
some constraint checks, and writes whole changed tables to the journal at
commit. See [measurements](storage-measurements.md).

[Back to reads and changes](incremental-storage.md)
