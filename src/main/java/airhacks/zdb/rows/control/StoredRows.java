package airhacks.zdb.rows.control;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.entity.Column;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.transactions.entity.UnitOfWork;
import airhacks.zdb.query.control.Expression;

/// The rows of every table of one database. Published snapshots are immutable; the single writer
/// owns the editors and their undo records until its unit of work ends.
public class StoredRows {

    volatile Map<String, PagedRows.Snapshot> confirmed = Map.of();
    Map<String, PagedRows.Editor> current = new HashMap<>();
    Set<String> dropped = new HashSet<>();
    Map<String, Long> nextSlots = new HashMap<>();
    volatile UnitOfWork writer;
    volatile UnitOfWork indexWriter;
    Map<String, Long> lastNumbers = new HashMap<>();
    volatile Definitions definitions;
    long createdPages;
    long copiedPages;
    long copiedRowReferences;
    long copiedDirectoryNodes;
    long undoRecords;
    long undoPayloadRows;
    long fullTableMaterializations;
    static final class QueryMetrics {
        final java.util.concurrent.atomic.LongAdder scans = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder rowsExamined = new java.util.concurrent.atomic.LongAdder();
    }

    QueryMetrics queryMetrics;
    ConstraintIndexes constraintIndexes = new ConstraintIndexes();
    PhysicalIndexes physicalIndexes = new PhysicalIndexes();
    Map<String, PhysicalIndexes.Root> capturedIndexes;

    /// Slot numbers are scoped by the table's non-reusable identifier.
    public record RowId(String tableId, long slot) {
        public RowId {
            Objects.requireNonNull(tableId);
            if (slot < 0) {
                throw new IllegalArgumentException("negative row slot");
            }
        }
    }

    /// Counts copied storage work cumulatively and retained undo/editor state for the active writer.
    public record Statistics(long createdPages, long copiedPages, long copiedRowReferences, long copiedDirectoryNodes,
            long retainedPageVersions, long undoRecords, long undoPayloadRows, long fullTableMaterializations,
            int committedTables, int allocatedTableIds, long exactKeyLookups, long exactKeyInsertions,
            long exactKeyRemovals, long constraintIndexRebuilds, long checkEvaluations, long reverseRowsVisited,
            long indexReconciliations, long reconciliationTables, long reconciliationConstraints,
            long relationshipVisits, long deltaEntriesExamined, long physicalIndexLookups,
            long candidateRowIds, long fullTableScans, long rowsExamined,
            long indexSnapshotCaptures, long indexPageVisits, long indexPagesCreated, long indexEntriesCopied) {
    }

    public StoredRows() {
        this.queryMetrics = new QueryMetrics();
    }

    private StoredRows(Map<String, PagedRows.Snapshot> confirmed, ConstraintIndexes indexes,
            Map<String, PhysicalIndexes.Root> capturedIndexes, QueryMetrics queryMetrics) {
        this.confirmed = confirmed;
        this.constraintIndexes = indexes;
        this.capturedIndexes = capturedIndexes;
        this.queryMetrics = queryMetrics;
    }

    /// Captures a reader's immutable committed directory; a writer keeps its own live editors.
    public StoredRows seenBy(UnitOfWork viewer) {
        return viewer != null && (this.writer == viewer || this.indexWriter == viewer) ? this
                : new StoredRows(this.confirmed, this.constraintIndexes, this.physicalIndexes.capture(), this.queryMetrics);
    }

    /// Called by the writer or after it ends, not concurrently with mutation.
    public Statistics statistics() {
        var created = this.createdPages;
        var copied = this.copiedPages;
        var references = this.copiedRowReferences;
        var directory = this.copiedDirectoryNodes;
        long retained = 0;
        for (var editor : this.current.values()) {
            var accounting = editor.accounting();
            created += accounting.createdPages();
            copied += accounting.copiedPages();
            references += accounting.copiedRowReferences();
            directory += accounting.copiedDirectoryNodes();
            retained += editor.pages.size();
        }
        long indexVisits = 0, indexPages = 0, indexEntries = 0;
        var indexRoots = this.indexWriter == null ? this.physicalIndexes.committed : this.physicalIndexes.working;
        for (var root : indexRoots.values()) {
            var stats = root.tree().statistics();
            indexVisits += stats.pageVisits();
            indexPages += stats.pagesCreated();
            indexEntries += stats.entriesCopied();
        }
        return new Statistics(created, copied, references, directory, retained, this.undoRecords, this.undoPayloadRows,
                this.fullTableMaterializations, this.confirmed.size(), this.nextSlots.size(),
                this.constraintIndexes.lookups, this.constraintIndexes.insertions, this.constraintIndexes.removals,
                this.constraintIndexes.rebuilds, this.constraintIndexes.checkEvaluations,
                this.constraintIndexes.reverseRowsVisited, this.constraintIndexes.reconciliations,
                this.constraintIndexes.reconciliationTables, this.constraintIndexes.reconciliationConstraints,
                this.constraintIndexes.relationshipVisits, this.constraintIndexes.deltaEntries,
                this.constraintIndexes.queryIndexLookups.sum(), this.constraintIndexes.candidateRowIds.sum(),
                this.queryMetrics.scans.sum(), this.queryMetrics.rowsExamined.sum(), this.physicalIndexes.captures.sum(),
                indexVisits, indexPages, indexEntries);
    }

    public synchronized void follow(Definitions definitions) {
        if (this.definitions == definitions) {
            return;
        }
        if (this.definitions != null) {
            throw new IllegalStateException("Row storage already belongs to another database");
        }
        this.constraintIndexes.reconcile(definitions, this, null);
        this.physicalIndexes.reconcile(definitions, this, null);
        definitions.constraintIndexesChangedWith(this::reconcileConstraintIndexes);
        definitions.discardRemovedRowsWith(this::discard);
        this.definitions = definitions;
    }

    void reconcileConstraintIndexes(UnitOfWork unit, Definitions definitions) {
        if (unit != null) markIndexWriter(unit);
        this.constraintIndexes.reconcile(definitions, this, unit);
        this.physicalIndexes.reconcile(definitions, this, unit);
    }

    void requireValidConstraintDelta(Table table, List<ConstraintIndexes.Change> changes) {
        this.constraintIndexes.requireValidDelta(table, changes);
    }

    void applyConstraintDelta(UnitOfWork unit, Table table, List<ConstraintIndexes.Change> changes) {
        markIndexWriter(unit);
        this.constraintIndexes.apply(unit, table, changes);
        this.physicalIndexes.apply(unit, table, changes);
    }

    void markIndexWriter(UnitOfWork unit) {
        if (this.indexWriter == unit) return;
        this.indexWriter = unit;
        this.physicalIndexes.changing(unit);
        unit.onEnd(() -> {
            if (this.indexWriter == unit) this.indexWriter = null;
        });
    }

    RowId exactOwner(String indexId, List<Object> key) {
        var index = this.constraintIndexes.indexes.get(indexId);
        if (index == null) {
            throw new IllegalStateException("Missing constraint index: " + indexId);
        }
        var rows = index.entries.get(key);
        return rows == null || rows.isEmpty() ? null : rows.iterator().next();
    }

    void exactKeyLookup() {
        this.constraintIndexes.lookups++;
    }

    Set<RowId> referencingRows(String foreignKeyId, List<Object> key) {
        var index = this.constraintIndexes.foreignIndexes.get(foreignKeyId);
        if (index == null) {
            throw new IllegalStateException("Missing foreign-key index: " + foreignKeyId);
        }
        var rows = index.entries.getOrDefault(key, Set.of());
        this.constraintIndexes.reverseRowsVisited += rows.size();
        return rows;
    }

    void checkEvaluated() {
        this.constraintIndexes.checkEvaluations++;
    }

    public RowStorage.View view(Table table, UnitOfWork viewer) {
        return view(table.id(), viewer);
    }

    RowStorage.View view(String tableId, UnitOfWork viewer) {
        if (viewer != null && this.writer == viewer) {
            if (this.dropped.contains(tableId)) {
                return PagedRows.Snapshot.empty();
            }
            var editor = this.current.get(tableId);
            if (editor != null) {
                return editor;
            }
        }
        return this.confirmed.getOrDefault(tableId, PagedRows.Snapshot.empty());
    }

    public Row get(RowId id, UnitOfWork viewer) {
        return view(id.tableId(), viewer).get(id.slot());
    }

    /// Returns candidate stable row IDs for one safe physical-index predicate, or null when no index applies.
    public List<RowId> indexedRows(Table table, UnitOfWork viewer, Expression condition, List<Object> parameters) {
        var roots = this.capturedIndexes != null ? this.capturedIndexes : this.physicalIndexes.view(viewer);
        var ids = this.constraintIndexes.search(table, condition, parameters, roots);
        if (ids == null) return null;
        return ids.stream()
                .filter(id -> view(table, viewer).get(id.slot()) != null)
                .sorted(java.util.Comparator.comparingLong(RowId::slot))
                .toList();
    }

    public void fullTableScan(Table table, UnitOfWork viewer) {
        this.queryMetrics.scans.increment();
        this.queryMetrics.rowsExamined.add(view(table, viewer).size());
    }

    /// Returns stable row IDs in the declared order for an existing index hint.
    public List<RowId> hintedRows(Table table, UnitOfWork viewer, List<String> columns) {
        var roots = this.capturedIndexes != null ? this.capturedIndexes : this.physicalIndexes.view(viewer);
        var positions = columns.stream().map(column -> table.position(column) - 1).toList();
        for (var spec : ConstraintIndexes.specs(table)) {
            if (!spec.positions().equals(positions)) continue;
            var index = roots.get(spec.id());
            if (index == null) continue;
            return PhysicalIndexes.ordered(index);
        }
        return null;
    }

    /// A sequential logical view; obtaining it does not copy the table.
    public List<Row> of(Table table, UnitOfWork viewer) {
        return rows(view(table, viewer));
    }

    static List<Row> rows(RowStorage.View view) {
        return rows(view::size, view::entries);
    }

    static List<Row> rows(Supplier<Integer> size, Supplier<Iterable<RowStorage.Entry>> entries) {
        return new AbstractList<>() {
            @Override
            public int size() {
                return size.get();
            }

            @Override
            public Iterator<Row> iterator() {
                var iterator = entries.get().iterator();
                return new Iterator<>() {
                    public boolean hasNext() { return iterator.hasNext(); }
                    public Row next() { return iterator.next().row(); }
                };
            }

            @Override
            public Row get(int index) {
                if (index < 0 || index >= size()) {
                    throw new IndexOutOfBoundsException(index);
                }
                var iterator = iterator();
                for (var position = 0; iterator.hasNext(); position++) {
                    var row = iterator.next();
                    if (position == index) {
                        return row;
                    }
                }
                throw new NoSuchElementException();
            }
        };
    }

    void changing(UnitOfWork unit) {
        unit.reserveWriterRole();
        if (this.writer != unit) {
            this.current = new HashMap<>();
            this.dropped = new HashSet<>();
            this.writer = unit;
            unit.onEnd(() -> publish(unit));
        }
    }

    long allocate(UnitOfWork unit, Table table) {
        changing(unit);
        var next = this.nextSlots.getOrDefault(table.id(), 0L);
        if (next == Long.MAX_VALUE) {
            throw new IllegalStateException("row identifiers exhausted");
        }
        this.nextSlots.put(table.id(), next + 1);
        return next;
    }

    void set(UnitOfWork unit, String tableId, long slot, Row value) {
        changing(unit);
        var editor = this.current.computeIfAbsent(tableId,
                id -> this.confirmed.getOrDefault(id, PagedRows.Snapshot.empty()).edit());
        var previous = editor.set(slot, value);
        this.undoRecords++;
        if (previous != null) {
            this.undoPayloadRows++;
        }
        unit.onUndo(() -> {
            editor.restore(slot, previous);
            this.undoRecords--;
            if (previous != null) {
                this.undoPayloadRows--;
            }
        });
    }

    public void discard(UnitOfWork unit, String tableId) {
        changing(unit);
        if (this.dropped.add(tableId)) {
            unit.onUndo(() -> this.dropped.remove(tableId));
        }
    }

    void publish(UnitOfWork unit) {
        var next = new HashMap<>(this.confirmed);
        var live = this.definitions == null ? null : this.definitions.seenBy(unit).schemas().stream()
                .flatMap(schema -> schema.tables().values().stream()).map(Table::id).collect(java.util.stream.Collectors.toSet());
        this.current.forEach((id, editor) -> {
            if (!this.dropped.contains(id) && (live == null || live.contains(id))) {
                next.put(id, editor.freeze());
            }
            var accounting = editor.accounting();
            this.createdPages += accounting.createdPages();
            this.copiedPages += accounting.copiedPages();
            this.copiedRowReferences += accounting.copiedRowReferences();
            this.copiedDirectoryNodes += accounting.copiedDirectoryNodes();
        });
        this.dropped.forEach(id -> {
            next.remove(id);
            this.nextSlots.remove(id);
        });
        if (live != null) {
            next.keySet().retainAll(live);
            this.nextSlots.keySet().retainAll(live);
        }
        this.confirmed = Map.copyOf(next);
        this.current = new HashMap<>();
        this.dropped = new HashSet<>();
        this.undoRecords = 0;
        this.undoPayloadRows = 0;
        this.writer = null;
    }

    public Map<String, List<Row>> changedBy(UnitOfWork unit) {
        if (unit == null || this.writer != unit) {
            return Map.of();
        }
        var changed = new HashMap<String, List<Row>>();
        this.current.forEach((id, editor) -> {
            if (!this.dropped.contains(id)) {
                changed.put(id, rows(editor));
            }
        });
        return Map.copyOf(changed);
    }

    public Map<String, List<Row>> confirmed() {
        var rows = new HashMap<String, List<Row>>();
        this.confirmed.forEach((id, snapshot) -> rows.put(id, rows(snapshot)));
        return Map.copyOf(rows);
    }

    public synchronized Map<String, Long> lastNumbers() {
        return Map.copyOf(this.lastNumbers);
    }

    public synchronized void restore(Map<String, List<Row>> rows, Map<String, Long> numbers) {
        var restored = new HashMap<String, PagedRows.Snapshot>();
        var slots = new HashMap<String, Long>();
        rows.forEach((id, values) -> {
            var editor = PagedRows.Snapshot.empty().edit();
            long slot = 0;
            for (var value : values) {
                editor.set(slot++, value);
            }
            restored.put(id, editor.freeze());
            this.createdPages += editor.accounting().createdPages();
            this.copiedDirectoryNodes += editor.accounting().copiedDirectoryNodes();
            slots.put(id, slot);
        });
        this.confirmed = Map.copyOf(restored);
        this.current = new HashMap<>();
        this.dropped = new HashSet<>();
        this.nextSlots = slots;
        this.lastNumbers = new HashMap<>(numbers);
        this.fullTableMaterializations += rows.size();
    }

    /// As in Derby, an undone unit of work does not give its automatic numbers back.
    public synchronized long nextNumber(Table table, Column column) {
        return this.lastNumbers.merge(table.id() + "." + column.name(), 1L, Long::sum);
    }
}
