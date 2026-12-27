package airhacks.zdb.rows.control;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// Immutable query roots are published separately from writer-only constraint maps.
final class PhysicalIndexes {
    record Key(List<Object> values, long slot) {}
    record Root(ConstraintIndexes.Spec spec, PagedIndex<Key, StoredRows.RowId> tree) {}

    volatile Map<String, Root> committed = Map.of();
    Map<String, Root> working;
    Map<String, Root> prepared;
    UnitOfWork writer;
    final java.util.concurrent.atomic.LongAdder captures = new java.util.concurrent.atomic.LongAdder();

    static int compare(Key left, Key right) {
        var comparison = ConstraintIndexes.compareIndexKeys(left.values(), right.values());
        return comparison != 0 ? comparison : Long.compare(left.slot(), right.slot());
    }

    static Key key(Row row, ConstraintIndexes.Spec spec, long slot) {
        return new Key(spec.positions().stream().map(row.values()::get).toList(), slot);
    }

    Map<String, Root> view(UnitOfWork unit) {
        return unit != null && unit == writer ? working : committed;
    }

    Map<String, Root> capture() {
        captures.increment();
        return committed;
    }

    void changing(UnitOfWork unit) {
        if (writer == unit) return;
        if (writer != null) throw new IllegalStateException("Another index writer is active");
        writer = unit;
        working = new HashMap<>(committed);
        unit.onEnd(() -> {
            if (unit.confirming()) committed = prepared;
            writer = null;
            working = null;
            prepared = null;
        });
        unit.onPrepare(() -> prepared = Map.copyOf(working));
    }

    void reconcile(Definitions definitions, StoredRows rows, UnitOfWork unit) {
        var current = unit == null ? committed : working;
        var next = new HashMap<String, Root>();
        for (var schema : definitions.schemas()) {
            for (var table : schema.tables().values()) {
                for (var spec : ConstraintIndexes.specs(table)) {
                    var old = current.get(spec.id());
                    if (old != null && old.spec().tableId().equals(spec.tableId())
                            && old.spec().positions().equals(spec.positions())) {
                        next.put(spec.id(), new Root(spec, old.tree()));
                    } else {
                        var tree = new PagedIndex<Key, StoredRows.RowId>(PhysicalIndexes::compare);
                        for (var entry : rows.view(spec.tableId(), unit).entries()) {
                            var id = new StoredRows.RowId(spec.tableId(), entry.slot());
                            tree = tree.put(key(entry.row(), spec, entry.slot()), id);
                        }
                        next.put(spec.id(), new Root(spec, tree));
                    }
                }
            }
        }
        if (unit == null) {
            committed = Map.copyOf(next);
        } else {
            var old = working;
            unit.onUndo(() -> working = old);
            working = next;
        }
    }

    void apply(UnitOfWork unit, Table table, List<ConstraintIndexes.Change> changes) {
        for (var spec : ConstraintIndexes.specs(table)) {
            var old = Objects.requireNonNull(working.get(spec.id()), "Missing physical index");
            var tree = old.tree();
            for (var change : changes) {
                var previous = change.previous() == null ? null : key(change.previous(), spec, change.slot());
                var next = change.next() == null ? null : key(change.next(), spec, change.slot());
                if (Objects.equals(previous, next)) continue;
                if (previous != null) tree = tree.remove(previous);
                if (next != null) tree = tree.put(next, new StoredRows.RowId(spec.tableId(), change.slot()));
            }
            if (tree != old.tree()) {
                unit.onUndo(() -> working.put(spec.id(), old));
                working.put(spec.id(), new Root(spec, tree));
            }
        }
    }

    static List<StoredRows.RowId> ordered(Root root) {
        var result = new ArrayList<StoredRows.RowId>();
        root.tree().iteratorFrom(null).forEachRemaining(entry -> result.add(entry.getValue()));
        return result;
    }
}
