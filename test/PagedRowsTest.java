import airhacks.zdb.rows.control.PagedRows;
import airhacks.zdb.rows.entity.Row;

void main() {
    var editor = PagedRows.Snapshot.empty().edit();
    var size = 100_000;
    for (var slot = 0; slot < size; slot++) {
        equal(null, editor.set(slot, Row.of(slot)));
    }
    equal(size, editor.size());
    equal(0L, editor.accounting().copiedPages());
    equal(0L, editor.accounting().copiedRowReferences());
    equal((size + 255L) / 256, editor.accounting().createdPages());
    equal(0L, editor.accounting().copiedDirectoryNodes());

    var original = editor.freeze();
    equal(((size + 255L) / 256) * 11, editor.accounting().copiedDirectoryNodes());
    equal(Row.of(255), original.get(255));
    equal(Row.of(256), original.get(256));
    equal(Row.of(99_999), original.get(99_999));
    equal(null, original.get(100_000));
    var later = original.edit();
    equal(Row.of(0), later.set(0, Row.of("changed")));
    equal(Row.of("changed"), later.set(0, Row.of("changed again")));
    equal(Row.of(256), later.set(256, null));
    equal(Row.of(99_999), later.set(99_999, null));
    equal(Row.of(50_000), later.set(50_000, null));
    equal(null, later.set(100_000, Row.of("new")));
    equal(4L, later.accounting().copiedPages());
    equal(4L * PagedRows.PAGE_SIZE, later.accounting().copiedRowReferences());
    equal(0L, later.accounting().copiedDirectoryNodes());
    var changed = later.freeze();
    equal(Row.of(0), original.get(0));
    equal(Row.of(256), original.get(256));
    equal(Row.of(99_999), original.get(99_999));
    equal(Row.of("changed again"), changed.get(0));
    equal(null, changed.get(256));
    equal(null, changed.get(50_000));
    equal(null, changed.get(99_999));
    equal(Row.of("new"), changed.get(100_000));
    equal(size - 2, changed.size());
    var last = -1L;
    var count = 0;
    for (var entry : changed.entries()) {
        if (entry.slot() <= last || entry.row() == null) {
            throw new AssertionError("iteration lost slot order or included a deleted row");
        }
        last = entry.slot();
        count++;
    }
    equal(changed.size(), count);

    var removed = changed.edit();
    for (var entry : changed.entries()) {
        removed.set(entry.slot(), null);
    }
    var empty = removed.freeze();
    equal(0, empty.size());
    equal(false, empty.entries().iterator().hasNext());
    equal(Row.of("changed again"), changed.get(0));
    var reinserted = empty.edit();
    reinserted.set(100_001, Row.of("new"));
    var finalSnapshot = reinserted.freeze();
    equal(Row.of("new"), finalSnapshot.get(100_001));
    equal(null, finalSnapshot.get(0));
    var sparse = finalSnapshot.edit();
    var distant = 1L << 48;
    sparse.set(distant, Row.of("distant"));
    var distantSnapshot = sparse.freeze();
    equal(Row.of("distant"), distantSnapshot.get(distant));
    var sparseSlots = new ArrayList<Long>();
    distantSnapshot.entries().forEach(entry -> sparseSlots.add(entry.slot()));
    equal(List.of(100_001L, distant), sparseSlots);
    var upper = PagedRows.Snapshot.empty().edit();
    upper.set(0, Row.of("first"));
    upper.set(Long.MAX_VALUE - 1, Row.of("last"));
    var upperSlots = new ArrayList<Long>();
    upper.freeze().entries().forEach(entry -> upperSlots.add(entry.slot()));
    equal(List.of(0L, Long.MAX_VALUE - 1), upperSlots);
    try {
        reinserted.set(0, Row.of("illegal"));
        throw new AssertionError("frozen editor accepted an update");
    } catch (IllegalStateException expected) {
    }
}

void equal(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) {
        throw new AssertionError("expected " + expected + " but was " + actual);
    }
}
