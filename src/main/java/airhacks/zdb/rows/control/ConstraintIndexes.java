package airhacks.zdb.rows.control;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import airhacks.zdb.query.control.Expression;
import airhacks.zdb.query.control.QuestionReader;
import airhacks.zdb.query.control.ValueOrder;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Index;
import airhacks.zdb.schema.entity.Constraint;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// Exact, writer-confined indexes used only to enforce primary and unique keys.
final class ConstraintIndexes {

    record Spec(String id, String tableId, String tableName, String name, List<Integer> positions, boolean unique) {
    }

    record Change(long slot, Row previous, Row next) {
    }

    record CheckExpression(String text, Expression expression, boolean rowLocal) {
    }

    record ForeignSpec(String id, String name, String childTableId, String parentTableId, String parentIndexId,
            List<Integer> childPositions, List<Integer> parentPositions, Constraint.RemovalRule removalRule,
            String childSchema, String childTable, Constraint constraint) {
    }

    static final class ExactIndex {
        final Spec spec;
        final Map<List<Object>, Set<StoredRows.RowId>> entries;

        ExactIndex(Spec spec) {
            this(spec, new HashMap<>());
        }

        ExactIndex(Spec spec, Map<List<Object>, Set<StoredRows.RowId>> entries) {
            this.spec = spec;
            this.entries = entries;
        }
    }

    static final class ForeignIndex {
        final ForeignSpec spec;
        final Map<List<Object>, Set<StoredRows.RowId>> entries;

        ForeignIndex(ForeignSpec spec) {
            this(spec, new HashMap<>());
        }

        ForeignIndex(ForeignSpec spec, Map<List<Object>, Set<StoredRows.RowId>> entries) {
            this.spec = spec;
            this.entries = entries;
        }
    }

    Map<String, ExactIndex> indexes = new HashMap<>();
    Map<String, ForeignIndex> foreignIndexes = new HashMap<>();
    Map<String, CheckExpression> checks = new HashMap<>();
    Map<String, List<ForeignIndex>> incoming = Map.of();
    Map<String, List<ForeignIndex>> outgoing = Map.of();
    long lookups;
    long insertions;
    long removals;
    long rebuilds;
    long checkEvaluations;
    long reverseRowsVisited;
    long reconciliations;
    long reconciliationTables;
    long reconciliationConstraints;
    long relationshipVisits;
    long deltaEntries;
    final java.util.concurrent.atomic.LongAdder queryIndexLookups = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder candidateRowIds = new java.util.concurrent.atomic.LongAdder();

    void reconcile(Definitions definitions, StoredRows rows, UnitOfWork unit) {
        this.reconciliations++;
        var desired = new HashMap<String, Spec>();
        definitions.schemas().stream().flatMap(schema -> schema.tables().values().stream()).forEach(table -> {
            this.reconciliationTables++;
            this.reconciliationConstraints += table.keys().size() + table.indexes().size();
            specs(table).forEach(spec -> desired.put(spec.id(), spec));
        });
        var desiredForeign = foreignSpecs(definitions);
        var desiredChecks = new HashMap<String, String>();
        definitions.schemas().stream().flatMap(schema -> schema.tables().values().stream()).forEach(table -> {
            this.reconciliationTables++;
            this.reconciliationConstraints += table.constraints().size();
            table.constraints().stream().filter(constraint -> !constraint.isForeignKey())
                    .forEach(constraint -> desiredChecks.put(constraint.id(), constraint.check()));
        });
        var nextIndexes = new HashMap<String, ExactIndex>();
        for (var spec : desired.values()) {
            var old = this.indexes.get(spec.id());
            if (old != null && old.spec.tableId().equals(spec.tableId())
                    && old.spec.positions().equals(spec.positions())) {
                nextIndexes.put(spec.id(), new ExactIndex(spec, old.entries));
            } else {
                nextIndexes.put(spec.id(), build(spec, rows.view(spec.tableId(), unit)));
                this.rebuilds++;
            }
        }
        var nextForeign = new LinkedHashMap<String, ForeignIndex>();
        var nextIncoming = new HashMap<String, List<ForeignIndex>>();
        var nextOutgoing = new HashMap<String, List<ForeignIndex>>();
        for (var spec : desiredForeign.values()) {
            var old = this.foreignIndexes.get(spec.id());
            ForeignIndex index;
            if (old != null && old.spec.childTableId().equals(spec.childTableId())
                    && old.spec.childPositions().equals(spec.childPositions())) {
                index = new ForeignIndex(spec, old.entries);
            } else {
                index = build(spec, rows.view(spec.childTableId(), unit));
                this.rebuilds++;
            }
            nextForeign.put(spec.id(), index);
            nextIncoming.computeIfAbsent(spec.parentTableId(), _ -> new ArrayList<>()).add(index);
            nextOutgoing.computeIfAbsent(spec.childTableId(), _ -> new ArrayList<>()).add(index);
        }
        var nextChecks = new HashMap<String, CheckExpression>();
        desiredChecks.forEach((id, text) -> {
            var old = this.checks.get(id);
            nextChecks.put(id, old != null && old.text().equals(text) ? old : compileCheck(text));
        });
        var oldIndexes = this.indexes;
        var oldForeign = this.foreignIndexes;
        var oldChecks = this.checks;
        var oldIncoming = this.incoming;
        var oldOutgoing = this.outgoing;
        if (unit != null) {
            unit.onUndo(() -> {
                this.indexes = oldIndexes;
                this.foreignIndexes = oldForeign;
                this.checks = oldChecks;
                this.incoming = oldIncoming;
                this.outgoing = oldOutgoing;
            });
        }
        this.indexes = nextIndexes;
        this.foreignIndexes = nextForeign;
        this.checks = nextChecks;
        this.incoming = nextIncoming;
        this.outgoing = nextOutgoing;
    }

    CheckExpression check(Constraint constraint) {
        var existing = this.checks.get(constraint.id());
        return existing != null && existing.text().equals(constraint.check()) ? existing : compileCheck(constraint.check());
    }

    static CheckExpression compileCheck(String text) {
        var expression = QuestionReader.of(text).wholeExpression();
        return new CheckExpression(text, expression, rowLocal(expression));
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
        table.keys().forEach(key -> specs.add(spec(key.id(), table, key.name(), key.columns(), true)));
        table.indexes().forEach(index -> specs.add(spec(index.id(), table, index.name(), index.columns(), index.noSharedValues())));
        return specs;
    }

    static Spec spec(String id, Table table, String name, List<String> columns, boolean unique) {
        var positions = columns.stream().map(column -> table.position(column) - 1).toList();
        return new Spec(id, table.id(), table.name(), name, positions, unique);
    }

    Map<String, ForeignSpec> foreignSpecs(Definitions definitions) {
        var specs = new LinkedHashMap<String, ForeignSpec>();
        definitions.schemas().forEach(schema -> schema.tables().values().forEach(child -> {
            this.reconciliationTables++;
            this.reconciliationConstraints += child.constraints().size();
            child.constraints().stream()
                .filter(Constraint::isForeignKey).forEach(foreignKey -> {
                    var parentSchema = definitions.schema(foreignKey.referencedSchema());
                    var parent = java.util.Objects.requireNonNull(parentSchema.tables().get(foreignKey.referencedTable()),
                            "Missing referenced table: " + foreignKey.referencedTable());
                    var parentKey = parent.keyOver(foreignKey.referencedColumns()).orElseThrow();
                    var childPositions = foreignKey.columns().stream().map(column -> child.position(column) - 1).toList();
                    var parentPositions = foreignKey.referencedColumns().stream()
                            .map(column -> parent.position(column) - 1).toList();
                    specs.put(foreignKey.id(), new ForeignSpec(foreignKey.id(), foreignKey.name(), child.id(), parent.id(),
                            parentKey.id(), childPositions, parentPositions, foreignKey.removalRule(),
                            schema.name(), child.name(), foreignKey));
                });
        }));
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
                var rowId = new StoredRows.RowId(spec.tableId(), entry.slot());
                var owner = index.entries.putIfAbsent(key.get(), new HashSet<>(Set.of(rowId)));
                if (owner != null) {
                    if (spec.unique()) {
                        throw Reason.DUPLICATE_KEY.of(spec.name(), spec.tableName());
                    }
                    owner.add(rowId);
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
                throw new IllegalStateException("Missing constraint index: " + spec.id());
            }
            var moving = new HashSet<StoredRows.RowId>();
            var additions = new HashMap<List<Object>, StoredRows.RowId>();
            for (var change : changes) {
                this.deltaEntries++;
                var oldKey = change.previous() == null ? null : change.previous().key(spec.positions()).orElse(null);
                var newKey = change.next() == null ? null : change.next().key(spec.positions()).orElse(null);
                if (oldKey != null && !java.util.Objects.equals(oldKey, newKey)) {
                    moving.add(new StoredRows.RowId(spec.tableId(), change.slot()));
                }
            }
            for (var change : changes) {
                this.deltaEntries++;
                var oldKey = change.previous() == null ? null : change.previous().key(spec.positions()).orElse(null);
                var newKey = change.next() == null ? null : change.next().key(spec.positions()).orElse(null);
                if (java.util.Objects.equals(oldKey, newKey)) {
                    continue;
                }
                if (newKey != null) {
                    if (!spec.unique()) {
                        continue;
                    }
                    lookups++;
                    var owner = index.entries.get(newKey);
                    if (owner != null && owner.stream().noneMatch(moving::contains)) {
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
                throw new IllegalStateException("Missing constraint index: " + spec.id());
            }
            var removals = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
            var additions = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
            for (var change : changes) {
                this.deltaEntries++;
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
                var rows = index.entries.get(entry.getKey());
                if (rows != null) {
                    rows.remove(entry.getValue());
                    if (rows.isEmpty()) index.entries.remove(entry.getKey());
                }
                this.removals++;
            });
            additions.forEach(entry -> {
                index.entries.computeIfAbsent(entry.getKey(), _ -> new HashSet<>()).add(entry.getValue());
                this.insertions++;
            });
            if (!removals.isEmpty() || !additions.isEmpty()) {
                unit.onUndo(() -> {
                    additions.forEach(entry -> {
                        var rows = index.entries.get(entry.getKey());
                        if (rows != null) {
                            rows.remove(entry.getValue());
                            if (rows.isEmpty()) index.entries.remove(entry.getKey());
                        }
                    });
                    removals.forEach(entry -> {
                        index.entries.computeIfAbsent(entry.getKey(), _ -> new HashSet<>()).add(entry.getValue());
                    });
                    this.insertions -= additions.size();
                    this.removals -= removals.size();
                });
            }
        }
        for (var index : this.outgoing.getOrDefault(table.id(), List.of())) {
            this.relationshipVisits++;
            applyForeignDelta(unit, index, changes);
        }
    }

    void applyForeignDelta(UnitOfWork unit, ForeignIndex index, List<Change> changes) {
        var removals = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
        var additions = new ArrayList<Map.Entry<List<Object>, StoredRows.RowId>>();
        for (var change : changes) {
            this.deltaEntries++;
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

    static int compareIndexKeys(List<Object> left, List<Object> right) {
        var limit = Math.min(left.size(), right.size());
        for (var index = 0; index < limit; index++) {
            var leftValue = ValueOrder.identity(left.get(index));
            var rightValue = ValueOrder.identity(right.get(index));
            if (leftValue == null || rightValue == null) {
                if (leftValue == rightValue) continue;
                return leftValue == null ? 1 : -1;
            }
            try {
                var comparison = ValueOrder.compare(leftValue, rightValue);
                if (comparison != 0) return comparison;
            } catch (RuntimeException _) {
                var comparison = leftValue.toString().compareTo(rightValue.toString());
                if (comparison != 0) return comparison;
            }
        }
        return Integer.compare(left.size(), right.size());
    }

    record IndexBound(List<Object> key, boolean inclusive) {}
    record Range(IndexBound low, IndexBound high) {}

    public List<StoredRows.RowId> search(Table table, Expression condition, List<Object> parameters,
            Map<String, PhysicalIndexes.Root> roots) {
        if (condition == null) return null;
        for (var spec : specs(table)) {
            var exact = exactPrefix(spec, table, condition, parameters);
            if (exact != null) {
                var index = roots.get(spec.id());
                if (index == null) continue;
                if (!safeBounds(spec, table, exact) || !comparableBounds(index, exact)) return null;
                var result = new HashSet<StoredRows.RowId>();
                var iterator = index.tree().iteratorFrom(new PhysicalIndexes.Key(exact, -1));
                while (iterator.hasNext()) {
                    var entry = iterator.next();
                    var key = entry.getKey().values();
                    var prefix = key.subList(0, Math.min(key.size(), exact.size()));
                    if (compareIndexKeys(prefix, exact) == 0) result.add(entry.getValue());
                    else break;
                }
                queryIndexLookups.increment();
                candidateRowIds.add(result.size());
                return List.copyOf(result);
            }
            var range = rangeBounds(spec, table, condition, parameters);
            if (range != null) {
                var index = roots.get(spec.id());
                if (index == null) continue;
                if ((range.low != null && (!safeBounds(spec, table, range.low.key())
                        || !comparableBounds(index, range.low.key())))
                        || (range.high != null && (!safeBounds(spec, table, range.high.key())
                        || !comparableBounds(index, range.high.key())))) return null;
                var result = new HashSet<StoredRows.RowId>();
                var iterator = index.tree().iteratorFrom(range.low == null ? null
                        : new PhysicalIndexes.Key(range.low.key(), -1));
                while (iterator.hasNext()) {
                    var entry = iterator.next();
                    var first = entry.getKey().values().subList(0, 1);
                    if (range.low != null) {
                        var comparison = compareIndexKeys(first, range.low.key());
                        if (comparison < 0 || comparison == 0 && !range.low.inclusive()) continue;
                    }
                    if (range.high != null) {
                        var comparison = compareIndexKeys(first, range.high.key());
                        if (comparison > 0 || comparison == 0 && !range.high.inclusive()) break;
                    }
                    result.add(entry.getValue());
                }
                queryIndexLookups.increment();
                candidateRowIds.add(result.size());
                return List.copyOf(result);
            }
        }
        return null;
    }

    static boolean safeBounds(Spec spec, Table table, List<Object> bound) {
        for (var position = 0; position < bound.size(); position++) {
            if (bound.get(position) instanceof Double
                    || table.columns().get(spec.positions().get(position)).kind()
                            == airhacks.zdb.schema.entity.Column.Kind.FLOATING_POINT_NUMBER) return false;
        }
        return true;
    }

    static boolean comparableBounds(PhysicalIndexes.Root index, List<Object> bound) {
        var iterator = index.tree().iteratorFrom(null);
        if (!iterator.hasNext()) return true;
        var first = iterator.next().getKey().values();
        for (var position = 0; position < Math.min(first.size(), bound.size()); position++) {
            try {
                ValueOrder.compare(first.get(position), bound.get(position));
            } catch (RuntimeException _) {
                return false;
            }
        }
        return true;
    }

    List<Object> exactPrefix(Spec spec, Table table, Expression condition, List<Object> parameters) {
        var matches = new java.util.LinkedHashMap<Integer, Object>();
        collectEquality(spec, table, condition, parameters, matches);
        if (matches.isEmpty()) return null;
        var prefix = new ArrayList<Object>();
        for (var position : spec.positions()) {
            if (!matches.containsKey(position)) break;
            prefix.add(matches.get(position));
        }
        return prefix.isEmpty() ? null : prefix;
    }

    void collectEquality(Spec spec, Table table, Expression condition, List<Object> parameters,
                          Map<Integer, Object> matches) {
        if (condition instanceof Expression.And(var left, var right)) {
            collectEquality(spec, table, left, parameters, matches);
            collectEquality(spec, table, right, parameters, matches);
            return;
        }
        if (!(condition instanceof Expression.Comparison(var operator, var left, var right)) || !"=".equals(operator)) {
            return;
        }
        Expression.Column column = left instanceof Expression.Column candidate ? candidate
                : right instanceof Expression.Column candidate ? candidate : null;
        if (column == null) return;
        var position = table.position(column.name()) - 1;
        if (!spec.positions().contains(position)) return;
        var valueExpression = left instanceof Expression.Column ? right : left;
        var value = parameterOrLiteral(valueExpression, parameters);
        if (value != null) matches.put(position, value);
    }

    Range rangeBounds(Spec spec, Table table, Expression condition, List<Object> parameters) {
        if (condition instanceof Expression.And(var left, var right)) {
            var first = rangeBounds(spec, table, left, parameters);
            var second = rangeBounds(spec, table, right, parameters);
            if (first == null || second == null) return null;
            return new Range(strongerLow(first.low(), second.low()), strongerHigh(first.high(), second.high()));
        }
        if (condition instanceof Expression.Between(var operand, var low, var high, var negated)
                && !negated && operand instanceof Expression.Column(var qualifier, var name)) {
            var position = table.position(name) - 1;
            if (spec.positions().getFirst() == position) {
                var lowValue = parameterOrLiteral(low, parameters);
                var highValue = parameterOrLiteral(high, parameters);
                if (lowValue != null && highValue != null) {
                    return new Range(new IndexBound(List.of(lowValue), true),
                            new IndexBound(List.of(highValue), true));
                }
            }
        }
        if (condition instanceof Expression.Comparison(var operator, var left, var right)) {
            Expression.Column column = left instanceof Expression.Column candidate ? candidate
                    : right instanceof Expression.Column candidate ? candidate : null;
            if (column == null) return null;
            var position = table.position(column.name()) - 1;
            if (spec.positions().getFirst() != position) return null;
            var valueExpression = left instanceof Expression.Column ? right : left;
            var value = parameterOrLiteral(valueExpression, parameters);
            if (value == null) return null;
            var key = List.of(value);
            if (left instanceof Expression.Column) {
                return switch (operator) {
                    case ">" -> new Range(new IndexBound(key, false), null);
                    case ">=" -> new Range(new IndexBound(key, true), null);
                    case "<" -> new Range(null, new IndexBound(key, false));
                    case "<=" -> new Range(null, new IndexBound(key, true));
                    default -> null;
                };
            }
            return switch (operator) {
                case ">" -> new Range(null, new IndexBound(key, false));
                case ">=" -> new Range(null, new IndexBound(key, true));
                case "<" -> new Range(new IndexBound(key, false), null);
                case "<=" -> new Range(new IndexBound(key, true), null);
                default -> null;
            };
        }
        return null;
    }

    static IndexBound strongerLow(IndexBound first, IndexBound second) {
        if (first == null) return second;
        if (second == null) return first;
        var order = compareIndexKeys(first.key(), second.key());
        if (order > 0) return first;
        if (order < 0) return second;
        return new IndexBound(first.key(), first.inclusive() && second.inclusive());
    }

    static IndexBound strongerHigh(IndexBound first, IndexBound second) {
        if (first == null) return second;
        if (second == null) return first;
        var order = compareIndexKeys(first.key(), second.key());
        if (order < 0) return first;
        if (order > 0) return second;
        return new IndexBound(first.key(), first.inclusive() && second.inclusive());
    }

    static Object parameterOrLiteral(Expression expression, List<Object> parameters) {
        if (expression instanceof Expression.Literal(var value)) return value;
        if (expression instanceof Expression.Parameter(var position)
                && position >= 0 && position < parameters.size()) return parameters.get(position);
        return null;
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
