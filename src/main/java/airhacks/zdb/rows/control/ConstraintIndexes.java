package airhacks.zdb.rows.control;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import airhacks.zdb.query.control.Expression;
import airhacks.zdb.query.control.QuestionReader;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Index;
import airhacks.zdb.schema.entity.Constraint;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// Exact, writer-confined indexes used only to enforce primary and unique keys.
final class ConstraintIndexes {

    record Spec(String id, String tableId, String tableName, String name, List<Integer> positions) {
    }

    record Change(long slot, Row previous, Row next) {
    }

    record CheckExpression(String text, Expression expression, boolean rowLocal) {
    }

    record ForeignSpec(String id, String name, String childTableId, String parentTableId, String parentIndexId,
            List<Integer> childPositions, List<Integer> parentPositions, Constraint.RemovalRule removalRule) {
    }

    static final class ExactIndex {
        Spec spec;
        final Map<List<Object>, StoredRows.RowId> entries = new HashMap<>();

        ExactIndex(Spec spec) {
            this.spec = spec;
        }
    }

    static final class ForeignIndex {
        final ForeignSpec spec;
        final Map<List<Object>, Set<StoredRows.RowId>> entries = new HashMap<>();

        ForeignIndex(ForeignSpec spec) {
            this.spec = spec;
        }
    }

    final Map<String, ExactIndex> indexes = new HashMap<>();
    final Map<String, ForeignIndex> foreignIndexes = new HashMap<>();
    final Map<String, CheckExpression> checks = new HashMap<>();
    long lookups;
    long insertions;
    long removals;
    long rebuilds;
    long checkEvaluations;
    long reverseRowsVisited;

    void reconcile(Definitions definitions, StoredRows rows, UnitOfWork unit) {
        var desired = new HashMap<String, Spec>();
        definitions.schemas().stream().flatMap(schema -> schema.tables().values().stream())
                .forEach(table -> specs(table).forEach(spec -> desired.put(spec.id(), spec)));
        var desiredForeign = foreignSpecs(definitions);
        var desiredChecks = new HashMap<String, String>();
        definitions.schemas().stream().flatMap(schema -> schema.tables().values().stream())
                .flatMap(table -> table.constraints().stream()).filter(constraint -> !constraint.isForeignKey())
                .forEach(constraint -> desiredChecks.put(constraint.id(), constraint.check()));
        for (var id : List.copyOf(this.indexes.keySet())) {
            var existing = this.indexes.get(id);
            var next = desired.get(id);
            if (next != null && existing.spec.tableId().equals(next.tableId())
                    && existing.spec.positions().equals(next.positions())) {
                var previous = existing.spec;
                existing.spec = next;
                if (unit != null && !previous.equals(next)) {
                    unit.onUndo(() -> existing.spec = previous);
                }
                desired.remove(id);
                continue;
            }
            this.indexes.remove(id);
            if (unit != null) {
                unit.onUndo(() -> this.indexes.put(id, existing));
            }
        }
        for (var spec : desired.values()) {
            var index = build(spec, rows.view(spec.tableId(), unit));
            this.indexes.put(spec.id(), index);
            this.rebuilds++;
            if (unit != null) {
                unit.onUndo(() -> this.indexes.remove(spec.id()));
            }
        }
        for (var id : List.copyOf(this.foreignIndexes.keySet())) {
            var existing = this.foreignIndexes.get(id);
            if (existing.spec.equals(desiredForeign.get(id))) {
                desiredForeign.remove(id);
                continue;
            }
            this.foreignIndexes.remove(id);
            if (unit != null) {
                unit.onUndo(() -> this.foreignIndexes.put(id, existing));
            }
        }
        for (var spec : desiredForeign.values()) {
            var index = build(spec, rows.view(spec.childTableId(), unit));
            this.foreignIndexes.put(spec.id(), index);
            this.rebuilds++;
            if (unit != null) {
                unit.onUndo(() -> this.foreignIndexes.remove(spec.id()));
            }
        }
        for (var id : List.copyOf(this.checks.keySet())) {
            var existing = this.checks.get(id);
            if (existing.text().equals(desiredChecks.get(id))) {
                desiredChecks.remove(id);
                continue;
            }
            this.checks.remove(id);
            if (unit != null) {
                unit.onUndo(() -> this.checks.put(id, existing));
            }
        }
        desiredChecks.forEach((id, text) -> {
            var expression = QuestionReader.of(text).wholeExpression();
            this.checks.put(id, new CheckExpression(text, expression, rowLocal(expression)));
            if (unit != null) {
                unit.onUndo(() -> this.checks.remove(id));
            }
        });
    }

    CheckExpression check(Constraint constraint) {
        return this.checks.computeIfAbsent(constraint.id(), _ -> {
            var expression = QuestionReader.of(constraint.check()).wholeExpression();
            return new CheckExpression(constraint.check(), expression, rowLocal(expression));
        });
    }

    static boolean rowLocal(Expression expression) {
        return switch (expression) {
            case Expression.Literal _, Expression.Column _ -> true;
            case Expression.Parameter _, Expression.InQuestion _, Expression.Exists _, Expression.Scalar _,
                    Expression.Total _, Expression.RowNumber _, Expression.Star _ -> false;
            case Expression.Negation(var operand) -> rowLocal(operand);
            case Expression.Not(var operand) -> rowLocal(operand);
            case Expression.IsNull(var operand, _) -> rowLocal(operand);
            case Expression.Arithmetic(_, var left, var right) ->
                rowLocal(left) && rowLocal(right);
            case Expression.Comparison(_, var left, var right) ->
                rowLocal(left) && rowLocal(right);
            case Expression.And(var left, var right) ->
                rowLocal(left) && rowLocal(right);
            case Expression.Or(var left, var right) ->
                rowLocal(left) && rowLocal(right);
            case Expression.Between(var operand, var low, var high, _) ->
                rowLocal(operand) && rowLocal(low) && rowLocal(high);
            case Expression.Like(var operand, var pattern, var escape, _) ->
                rowLocal(operand) && rowLocal(pattern) && (escape == null || rowLocal(escape));
            case Expression.InList(var operand, var candidates, _) ->
                rowLocal(operand) && candidates.stream().allMatch(ConstraintIndexes::rowLocal);
            case Expression.Call(var name, var arguments) ->
                !Set.of("CURRENT_DATE", "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER", "USER", "SESSION_USER",
                        "CURRENT_SCHEMA").contains(name)
                        && arguments.stream().allMatch(ConstraintIndexes::rowLocal);
            case Expression.Cast(var operand, _) -> rowLocal(operand);
            case Expression.Case(var whens, var otherwise) ->
                whens.stream().allMatch(when -> rowLocal(when.condition()) && rowLocal(when.result()))
                        && rowLocal(otherwise);
        };
    }

    static List<Spec> specs(Table table) {
        var specs = new ArrayList<Spec>();
        table.keys().forEach(key -> specs.add(spec(key.id(), table, key.name(), key.columns())));
        table.indexes().stream().filter(Index::noSharedValues)
                .forEach(index -> specs.add(spec(index.id(), table, index.name(), index.columns())));
        return specs;
    }

    static Spec spec(String id, Table table, String name, List<String> columns) {
        var positions = columns.stream().map(column -> table.position(column) - 1).toList();
        return new Spec(id, table.id(), table.name(), name, positions);
    }

    static Map<String, ForeignSpec> foreignSpecs(Definitions definitions) {
        var specs = new HashMap<String, ForeignSpec>();
        definitions.schemas().forEach(schema -> schema.tables().values().forEach(child -> child.constraints().stream()
                .filter(Constraint::isForeignKey).forEach(foreignKey -> {
                    var parentSchema = definitions.schema(foreignKey.referencedSchema());
                    var parent = parentSchema.tables().get(foreignKey.referencedTable());
                    var parentKey = parent.keyOver(foreignKey.referencedColumns()).orElseThrow();
                    var childPositions = foreignKey.columns().stream().map(column -> child.position(column) - 1).toList();
                    var parentPositions = foreignKey.referencedColumns().stream()
                            .map(column -> parent.position(column) - 1).toList();
                    specs.put(foreignKey.id(), new ForeignSpec(foreignKey.id(), foreignKey.name(), child.id(), parent.id(),
                            parentKey.id(), childPositions, parentPositions, foreignKey.removalRule()));
                })));
        return specs;
    }

    ForeignIndex build(ForeignSpec spec, RowStorage.View rows) {
        var index = new ForeignIndex(spec);
        for (var entry : rows.entries()) {
            entry.row().key(spec.childPositions()).ifPresent(key -> index.entries
                    .computeIfAbsent(key, _ -> new HashSet<>()).add(new StoredRows.RowId(spec.childTableId(), entry.slot())));
        }
        return index;
    }

    ExactIndex build(Spec spec, RowStorage.View rows) {
        var index = new ExactIndex(spec);
        for (var entry : rows.entries()) {
            var key = entry.row().key(spec.positions());
            if (key.isPresent()) {
                var previous = index.entries.putIfAbsent(key.get(), new StoredRows.RowId(spec.tableId(), entry.slot()));
                if (previous != null) {
                    throw Reason.DUPLICATE_KEY.of(spec.name(), spec.tableName());
                }
            }
        }
        return index;
    }

    void requireValidDelta(Table table, List<Change> changes) {
        var keys = specs(table);
        for (var spec : keys) {
            var index = this.indexes.get(spec.id());
            if (index == null) {
                continue;
            }
            var moving = new HashSet<StoredRows.RowId>();
            var additions = new HashMap<List<Object>, StoredRows.RowId>();
            for (var change : changes) {
                var oldKey = change.previous() == null ? null : change.previous().key(spec.positions()).orElse(null);
                var newKey = change.next() == null ? null : change.next().key(spec.positions()).orElse(null);
                if (oldKey != null && !java.util.Objects.equals(oldKey, newKey)) {
                    moving.add(new StoredRows.RowId(spec.tableId(), change.slot()));
                }
            }
            for (var change : changes) {
                var oldKey = change.previous() == null ? null : change.previous().key(spec.positions()).orElse(null);
                var newKey = change.next() == null ? null : change.next().key(spec.positions()).orElse(null);
                if (java.util.Objects.equals(oldKey, newKey)) {
                    continue;
                }
                if (newKey != null) {
                    lookups++;
                    var owner = index.entries.get(newKey);
                    if (owner != null && !moving.contains(owner)) {
                        throw Reason.DUPLICATE_KEY.of(spec.name(), spec.tableName());
                    }
                    var thisRow = new StoredRows.RowId(spec.tableId(), change.slot());
                    var duplicate = additions.putIfAbsent(newKey, thisRow);
                    if (duplicate != null && !duplicate.equals(thisRow)) {
                        throw Reason.DUPLICATE_KEY.of(spec.name(), spec.tableName());
                    }
                }
            }
        }
    }

    void apply(UnitOfWork unit, Table table, List<Change> changes) {
        for (var spec : specs(table)) {
            var index = this.indexes.get(spec.id());
            if (index == null) {
                continue;
            }
            var removals = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
            var additions = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
            for (var change : changes) {
                var oldKey = change.previous() == null ? null : change.previous().key(spec.positions()).orElse(null);
                var newKey = change.next() == null ? null : change.next().key(spec.positions()).orElse(null);
                if (java.util.Objects.equals(oldKey, newKey)) {
                    continue;
                }
                var rowId = new StoredRows.RowId(spec.tableId(), change.slot());
                if (oldKey != null) {
                    removals.add(Map.entry(oldKey, rowId));
                }
                if (newKey != null) {
                    additions.add(Map.entry(newKey, rowId));
                }
            }
            removals.forEach(entry -> {
                index.entries.remove(entry.getKey());
                this.removals++;
            });
            additions.forEach(entry -> {
                index.entries.put(entry.getKey(), entry.getValue());
                this.insertions++;
            });
            if (!removals.isEmpty() || !additions.isEmpty()) {
                unit.onUndo(() -> {
                    additions.forEach(entry -> index.entries.remove(entry.getKey()));
                    removals.forEach(entry -> index.entries.put(entry.getKey(), entry.getValue()));
                    this.insertions -= additions.size();
                    this.removals -= removals.size();
                });
            }
        }
        this.foreignIndexes.values().stream().filter(index -> index.spec.childTableId().equals(table.id()))
                .forEach(index -> applyForeignDelta(unit, index, changes));
    }

    void applyForeignDelta(UnitOfWork unit, ForeignIndex index, List<Change> changes) {
        var removals = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
        var additions = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
        for (var change : changes) {
            var oldKey = change.previous() == null ? null : change.previous().key(index.spec.childPositions()).orElse(null);
            var newKey = change.next() == null ? null : change.next().key(index.spec.childPositions()).orElse(null);
            if (java.util.Objects.equals(oldKey, newKey)) {
                continue;
            }
            var rowId = new StoredRows.RowId(index.spec.childTableId(), change.slot());
            if (oldKey != null) {
                removals.add(Map.entry(oldKey, rowId));
            }
            if (newKey != null) {
                additions.add(Map.entry(newKey, rowId));
            }
        }
        removals.forEach(entry -> {
            var rows = index.entries.get(entry.getKey());
            if (rows != null) {
                rows.remove(entry.getValue());
                if (rows.isEmpty()) {
                    index.entries.remove(entry.getKey());
                }
            }
        });
        additions.forEach(entry -> index.entries.computeIfAbsent(entry.getKey(), _ -> new HashSet<>()).add(entry.getValue()));
        if (!removals.isEmpty() || !additions.isEmpty()) {
            unit.onUndo(() -> {
                additions.forEach(entry -> {
                    var rows = index.entries.get(entry.getKey());
                    if (rows != null) {
                        rows.remove(entry.getValue());
                        if (rows.isEmpty()) {
                            index.entries.remove(entry.getKey());
                        }
                    }
                });
                removals.forEach(entry -> index.entries.computeIfAbsent(entry.getKey(), _ -> new HashSet<>()).add(entry.getValue()));
            });
        }
    }

    static void requireFitting(Table table, Index index, List<Row> rows) {
        var positions = index.columns().stream().map(column -> table.position(column) - 1).toList();
        var seen = new HashSet<List<Object>>();
        for (var row : rows) {
            var key = row.key(positions);
            if (key.isPresent() && !seen.add(key.get())) {
                throw Reason.DUPLICATE_KEY.of(index.name(), table.name());
            }
        }
    }
}
