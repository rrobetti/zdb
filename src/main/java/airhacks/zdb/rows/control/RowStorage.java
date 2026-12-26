package airhacks.zdb.rows.control;

import airhacks.zdb.rows.entity.Row;

/// Logical table slots, independent of the physical page layout.
public interface RowStorage {

    record Entry(long slot, Row row) {
    }

    interface View {
        int size();
        Row get(long slot);
        Iterable<Entry> entries();
    }

    interface Writable extends View {
        Row set(long slot, Row value);
    }
}
