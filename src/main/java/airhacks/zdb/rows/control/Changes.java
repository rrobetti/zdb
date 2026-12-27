package airhacks.zdb.rows.control;

import static airhacks.zdb.rows.Requirement.Rn.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import airhacks.zdb.query.control.Answering;
import airhacks.zdb.query.control.Expression;
import airhacks.zdb.query.control.Question;
import airhacks.zdb.query.control.Scope;
import airhacks.zdb.query.entity.Cursor;
import airhacks.zdb.rows.Requirement;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.control.StatementReader;
import airhacks.zdb.schema.control.StatementReader.Name;
import airhacks.zdb.schema.entity.Column;
import airhacks.zdb.schema.entity.Constraint;
import airhacks.zdb.schema.entity.Schema;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// Adds, changes and removes rows. A statement drafts only its changed slots, checks the resulting
/// logical table views, and keeps the changes only when every check passes.
/// A stated value is a computed value of `query` or the marker [ValueReader#DEFAULT]; `query` also names the rows of a condition.
public class Changes {

    static final String ADD = "INSERT";
    static final String CHANGE = "UPDATE";
    static final String REMOVE = "DELETE";

    Definitions definitions;
    StoredRows stored;
    String currentSchema = Definitions.DEFAULT_SCHEMA;
    Object[] values = {};

    public Changes(Definitions definitions, StoredRows stored) {
        this.definitions = definitions;
        this.stored = stored;
        stored.follow(definitions);
        definitions.checkExistingRowsWith(this::requireFitting);
    }

    /// From now on an unqualified name in a statement refers to this schema.
    public void inSchema(String currentSchema) {
        this.currentSchema = currentSchema;
    }

    /// The values for the `?` marks of the statement that comes next.
    public void given(Object... values) {
        this.values = values;
    }

    /// Rejects, as Derby does, a key or constraint that `schema` adds to a table whose rows violate it.
    void requireFitting(UnitOfWork unit, Schema schema, Table table, Set<String> addedNames) {
        var draft = new Draft(unit);
        var target = new Target(schema, table);
        var rows = draft.rows(target);
        table.keys().stream().filter(key -> addedNames.contains(key.name()))
                .forEach(key -> requireDistinct(rows, target.positions(key.columns()), key.name(), table.name()));
        table.indexes().stream().filter(index -> index.noSharedValues() && addedNames.contains(index.name()))
                .forEach(index -> ConstraintIndexes.requireFitting(table, index, rows));
        table.constraints().stream().filter(constraint -> addedNames.contains(constraint.name()))
                .forEach(constraint -> requireFitting(draft, target, constraint));
    }

    void requireFitting(Draft draft, Target target, Constraint constraint) {
        var tableName = "\"%s\".\"%s\"".formatted(target.schema().name(), target.table().name());
        if (constraint.isForeignKey() && !unmatched(draft, new Reference(target, constraint)).isEmpty()) {
            throw Reason.FOREIGN_KEY_NOT_MATCHED.of(constraint.name(), tableName);
        }
        if (!constraint.isForeignKey()) {
            var violations = violations(draft, target, constraint);
            if (violations > 0) {
                throw Reason.CHECK_NOT_MET.of(constraint.name(), tableName, violations);
            }
        }
    }

    /// The keys of the rows that point to no row of the referenced table.
    List<List<Object>> unmatched(Draft draft, Reference reference) {
        var foreignKey = reference.foreignKey();
        var parent = target(draft.visible, new Name(foreignKey.referencedSchema(), foreignKey.referencedTable()));
        var parentKeys = keys(draft.rows(parent), parent.positions(foreignKey.referencedColumns()));
        var positions = reference.child().positions(foreignKey.columns());
        return draft.rows(reference.child()).stream().map(row -> row.key(positions)).flatMap(Optional::stream)
                .filter(key -> !parentKeys.contains(key)).toList();
    }

    /// As in Derby, a row violates a check only when the condition of the check is false for it.
    long violations(Draft draft, Target target, Constraint check) {
        var condition = Changes.this.stored.constraintIndexes.check(check).expression();
        var scope = target.scope(target.table().name());
        var calculation = draft.answering.calculation();
        return draft.rows(target).stream().filter(row -> {
            Changes.this.stored.checkEvaluated();
            return Boolean.FALSE.equals(calculation.value(condition, scope.with(row.values())));
        }).count();
    }

    record Target(Schema schema, Table table) {

        List<Integer> positions(List<String> columnNames) {
            return columnNames.stream().map(name -> this.table.position(name) - 1).toList();
        }

        boolean is(Target other) {
            return this.table.id().equals(other.table.id());
        }

        /// The columns of the table as a condition or a computed value names them.
        Scope scope(String exposedName) {
            return Scope.of(this.table.columns().stream()
                    .map(column -> new Scope.Field(exposedName, column.name(), column.kind())).toList(), null);
        }
    }

    record Reference(Target child, Constraint foreignKey) {
    }

    record ParentView(Map<Long, ConstraintIndexes.Change> changes, Set<List<Object>> finalKeys) {
    }

    /// The new rows of the tables one statement touches, as the unit of work would see them.
    class Draft {

        UnitOfWork unit;
        Definitions visible;
        Map<String, Target> touched = new LinkedHashMap<>();
        Map<String, TableDraft> changed = new LinkedHashMap<>();
        Answering answering;

        /// The unit of work takes the writer role before it reads a row, so it never changes rows that another writer replaces meanwhile.
        Draft(UnitOfWork unit) {
            unit.reserveWriterRole();
            this.unit = unit;
            this.visible = Changes.this.definitions.seenBy(unit);
            this.answering = Answering.of(Changes.this.definitions, Changes.this.stored, unit, Changes.this.values)
                    .in(Changes.this.currentSchema);
        }

        /// Rejects a condition or computed value that names what the scope does not hold.
        void validate(Object stated, Scope scope) {
            if (stated instanceof Expression expression) {
                this.answering.calculation().kind(expression, scope);
            }
        }

        /// The value of what the statement states for a row; the marker for "the default" stays as it is.
        Object value(Object stated, Scope scope, List<Object> row) {
            return stated instanceof Expression expression ? this.answering.calculation().value(expression, scope.with(row))
                    : stated;
        }

        boolean holds(Expression condition, Scope scope, Row row) {
            return this.answering.calculation().holds(condition, scope.with(row.values()));
        }

        List<Row> rows(Target target) {
            var id = target.table().id();
            return this.changed.containsKey(id) ? this.changed.get(id).rows() : Changes.this.stored.of(target.table(), this.unit);
        }

        TableDraft table(Target target) {
            return this.changed.computeIfAbsent(target.table().id(),
                    _ -> new TableDraft(Changes.this.stored.view(target.table(), this.unit)));
        }

        Row row(Target target, long slot) {
            var changedTable = this.changed.get(target.table().id());
            return changedTable == null ? Changes.this.stored.view(target.table(), this.unit).get(slot)
                    : changedTable.get(slot);
        }

        Iterable<RowStorage.Entry> entries(Target target) {
            return table(target).entries();
        }

        Iterable<RowStorage.Entry> indexedEntries(Target target, Expression condition) {
            var ids = this.answering.indexedRows(target.table(), condition);
            if (ids == null) {
                Changes.this.stored.fullTableScan(target.table(), this.unit);
                return table(target).entries();
            }
            return () -> ids.stream()
                    .map(id -> new RowStorage.Entry(id.slot(), table(target).get(id.slot())))
                    .filter(entry -> entry.row() != null)
                    .iterator();
        }

        void touch(Target target) {
            this.touched.put(target.table().id(), target);
            table(target);
        }

        void set(Target target, long slot, Row row) {
            touch(target);
            table(target).set(slot, row, false);
        }

        void add(Target target, Row row) {
            touch(target);
            var slot = Changes.this.stored.allocate(this.unit, target.table());
            table(target).set(slot, row, true);
        }

        void keep() {
            var position = this.unit.position();
            try {
                this.changed.forEach((id, table) -> {
                    if (!table.changes.isEmpty()) {
                        var target = this.touched.get(id);
                        Changes.this.stored.applyConstraintDelta(this.unit, target.table(), table.indexChanges());
                    }
                });
                this.changed.forEach((id, table) -> table.changes.forEach((slot, row) -> {
                    if (row != null || table.base.get(slot) != null) {
                        Changes.this.stored.set(this.unit, id, slot, row);
                    }
                }));
            } catch (RuntimeException failure) {
                this.unit.undoTo(position);
                throw failure;
            }
        }

        class TableDraft {
            RowStorage.View base;
            Map<Long, Row> changes = new LinkedHashMap<>();
            List<Long> added = new ArrayList<>();
            int size;

            TableDraft(RowStorage.View base) {
                this.base = base;
                this.size = base.size();
            }

            Row get(long slot) {
                return this.changes.containsKey(slot) ? this.changes.get(slot) : this.base.get(slot);
            }

            void set(long slot, Row value, boolean insertion) {
                var previous = get(slot);
                if (previous == null && value != null) {
                    this.size++;
                } else if (previous != null && value == null) {
                    this.size--;
                }
                if (insertion) {
                    this.added.add(slot);
                }
                this.changes.put(slot, value);
            }

            Iterable<RowStorage.Entry> entries() {
                return () -> Stream.concat(
                        StreamSupport.stream(this.base.entries().spliterator(), false)
                                .map(entry -> new RowStorage.Entry(entry.slot(), get(entry.slot()))),
                        this.added.stream().map(slot -> new RowStorage.Entry(slot, get(slot))))
                        .filter(entry -> entry.row() != null).iterator();
            }

            List<Row> rows() {
                return StoredRows.rows(() -> this.size, this::entries);
            }

            List<ConstraintIndexes.Change> indexChanges() {
                Changes.this.stored.constraintIndexes.deltaEntries += this.changes.size();
                return this.changes.entrySet().stream()
                        .map(entry -> new ConstraintIndexes.Change(entry.getKey(), this.base.get(entry.getKey()),
                                get(entry.getKey())))
                        .toList();
            }
        }
    }

    @Requirement({ R7_3, R7_4 })
    Target target(Definitions visible, Name name) {
        var schemaName = name.schemaOr(this.currentSchema);
        var schema = visible.schema(schemaName);
        if (schema.views().containsKey(name.name())) {
            throw Reason.VIEW_NOT_UPDATABLE.of(name.asTyped());
        }
        var synonym = schema.synonyms().get(name.name());
        if (synonym != null) {
            return target(visible, new Name(synonym.targetSchema(), synonym.targetName()));
        }
        var table = schema.tables().get(name.name());
        if (table == null) {
            throw Reason.NO_SUCH_RELATION.of(name.asTyped());
        }
        if (Definitions.BUILT_IN_SCHEMA.equals(schemaName)) {
            throw Reason.BUILT_IN_TABLE.of(name.asTyped());
        }
        return new Target(schema, table);
    }

    static void requireColumns(Target target, List<String> columnNames) {
        var table = target.table();
        var unknown = table.firstUnknownColumn(columnNames);
        if (unknown.isPresent()) {
            throw Reason.NO_SUCH_COLUMN.of(unknown.get(), target.schema().name() + "." + table.name());
        }
        var seen = new HashSet<String>();
        var repeated = columnNames.stream().filter(name -> !seen.add(name)).findFirst();
        if (repeated.isPresent()) {
            throw Reason.DUPLICATE_COLUMN_IN_LIST.of(repeated.get());
        }
    }

    /// Adds the stated rows; each value is a computed value without a row, or the marker for "the default".
    @Requirement({ R1_1, R1_2, R1_3, R1_4, R1_6, R1_7, R7_1, R7_5, R8_1, R8_4 })
    public Outcome add(UnitOfWork unit, Name name, List<String> columnNames, List<List<Object>> stated) {
        var draft = new Draft(unit);
        var target = target(draft.visible, name);
        var noRow = Scope.of(List.of(), null);
        stated.forEach(values -> values.forEach(value -> draft.validate(value, noRow)));
        var given = stated.stream().map(values -> values.stream().map(value -> draft.value(value, noRow, List.of())).toList())
                .toList();
        return Outcome.withoutNote(add(draft, target, columnNames, given));
    }

    /// Adds every row of the answer that `query` gives for the question.
    @Requirement(R1_5)
    public Outcome add(UnitOfWork unit, Name name, List<String> columnNames, Question question) {
        var draft = new Draft(unit);
        var target = target(draft.visible, name);
        return Outcome.of(add(draft, target, columnNames, draft.answering.answer(question).rows()));
    }

    long add(Draft draft, Target target, List<String> columnNames, List<List<Object>> given) {
        var table = target.table();
        var named = columnNames.isEmpty() ? table.columns().stream().map(Column::name).toList() : columnNames;
        requireColumns(target, named);
        var added = given.stream().map(values -> newRow(table, named, values)).toList();
        draft.touch(target);
        added.forEach(row -> draft.add(target, row));
        check(draft, target, ADD);
        draft.keep();
        return added.size();
    }

    Row newRow(Table table, List<String> named, List<Object> values) {
        if (values.size() != named.size()) {
            throw Reason.VALUE_COUNT_MISMATCH.of();
        }
        return new Row(table.columns().stream().map(column -> newValue(table, column, given(named, values, column))).toList());
    }

    static Object given(List<String> named, List<Object> values, Column column) {
        var position = named.indexOf(column.name());
        return position < 0 ? ValueReader.DEFAULT : values.get(position);
    }

    @Requirement({ R2_1, R2_7, R2_8 })
    Object newValue(Table table, Column column, Object given) {
        var value = Values.conform(column, given == ValueReader.DEFAULT ? defaultOf(table, column) : explicit(column, given));
        if (value == null && column.mustHaveValue()) {
            throw Reason.NULL_NOT_ALLOWED.of(column.name());
        }
        return value;
    }

    static Object explicit(Column column, Object given) {
        if (!column.acceptsGivenNumber()) {
            throw Reason.AUTOMATIC_NUMBER_GIVEN.of(column.name());
        }
        return given;
    }

    Object defaultOf(Table table, Column column) {
        if (column.automaticNumbering()) {
            return this.stored.nextNumber(table, column);
        }
        return column.defaultLiteral().map(StatementReader::of).map(ValueReader::value).orElse(null);
    }

    /// Changes the rows that the condition names; without a condition, every row.
    /// The new values go by column name; each is a computed value for the row or the marker for "the default".
    @Requirement({ R3_1, R3_2, R3_3, R3_4, R3_5, R3_6, R7_2 })
    public Outcome change(UnitOfWork unit, Name name, String exposedName, Map<String, Object> newValues, Expression condition) {
        var draft = new Draft(unit);
        var target = target(draft.visible, name);
        var scope = target.scope(exposedName);
        requireNewValues(draft, target, scope, newValues);
        draft.validate(condition, scope);
        draft.touch(target);
        long count = 0;
        for (var entry : draft.indexedEntries(target, condition)) {
            if (draft.holds(condition, scope, entry.row())) {
                draft.set(target, entry.slot(), changed(draft, target, scope, entry.row(), newValues));
                count++;
            }
        }
        check(draft, target, CHANGE);
        draft.keep();
        return Outcome.of(count);
    }

    /// As Derby, rejects a new value that cannot go into its column also when the table has no row to change.
    void requireNewValues(Draft draft, Target target, Scope scope, Map<String, Object> newValues) {
        requireColumns(target, List.copyOf(newValues.keySet()));
        newValues.values().forEach(value -> draft.validate(value, scope));
        newValues.forEach((columnName, value) -> requireFitting(target.table().column(columnName).orElseThrow(), value));
    }

    static void requireFitting(Column column, Object stated) {
        if (stated == ValueReader.DEFAULT) {
            return;
        }
        explicit(column, stated);
        if (stated instanceof Expression.Literal(var value)) {
            Values.conform(column, value);
        }
    }

    /// Every new value is computed from the row as it was before the statement.
    Row changed(Draft draft, Target target, Scope scope, Row row, Map<String, Object> newValues) {
        var table = target.table();
        var changed = row;
        for (var newValue : newValues.entrySet()) {
            var column = table.column(newValue.getKey()).orElseThrow();
            var value = newValue(table, column, draft.value(newValue.getValue(), scope, row.values()));
            changed = changed.with(table.position(column.name()) - 1, value);
        }
        return changed;
    }

    /// Removes the rows that the condition names; without a condition, every row.
    @Requirement({ R4_1, R4_2, R4_3, R4_4, R4_5, R7_2 })
    public Outcome remove(UnitOfWork unit, Name name, String exposedName, Expression condition) {
        var draft = new Draft(unit);
        var target = target(draft.visible, name);
        var scope = target.scope(exposedName);
        draft.validate(condition, scope);
        var count = remove(draft, target, condition, entry -> draft.holds(condition, scope, entry.row()));
        check(draft, target, REMOVE);
        draft.keep();
        return Outcome.of(count);
    }

    /// The stored row the cursor is on, as the unit of work sees it now.
    @Requirement(R6_3)
    RowStorage.Entry currentRow(Draft draft, Target target, Cursor cursor) {
        var id = cursor.currentId().orElseThrow(Reason.NO_CURRENT_ROW::of);
        if (!id.tableId().equals(target.table().id())) {
            throw Reason.NO_CURRENT_ROW.of();
        }
        var row = draft.table(target).get(id.slot());
        if (row == null) {
            throw Reason.NO_CURRENT_ROW.of();
        }
        return new RowStorage.Entry(id.slot(), row);
    }

    @Requirement({ R6_1, R6_4 })
    public Outcome changeCurrent(UnitOfWork unit, Name name, Map<String, Object> newValues, Cursor cursor) {
        var draft = new Draft(unit);
        var target = target(draft.visible, name);
        if (!target.table().id().equals(cursor.table().id())) {
            throw Reason.NOT_TABLE_OF_CURSOR_TO_CHANGE.of(name.asTyped(), cursor.name());
        }
        var scope = target.scope(target.table().name());
        requireNewValues(draft, target, scope, newValues);
        var current = currentRow(draft, target, cursor);
        var changed = changed(draft, target, scope, current.row(), newValues);
        draft.set(target, current.slot(), changed);
        check(draft, target, CHANGE);
        draft.keep();
        return Outcome.withoutNote(1);
    }

    @Requirement({ R6_2, R6_4 })
    public Outcome removeCurrent(UnitOfWork unit, Name name, Cursor cursor) {
        var draft = new Draft(unit);
        var target = target(draft.visible, name);
        if (!target.table().id().equals(cursor.table().id())) {
            throw Reason.NOT_TABLE_OF_CURSOR_TO_REMOVE.of(name.asTyped(), cursor.name());
        }
        var current = currentRow(draft, target, cursor);
        remove(draft, target, entry -> entry.slot() == current.slot());
        check(draft, target, REMOVE);
        draft.keep();
        cursor.currentRemoved();
        return Outcome.withoutNote(1);
    }

    long remove(Draft draft, Target target, Predicate<RowStorage.Entry> matches) {
        return remove(draft, target, null, matches);
    }

    long remove(Draft draft, Target target, Expression condition, Predicate<RowStorage.Entry> matches) {
        var references = references(draft.visible, target);
        var removed = new ArrayList<Row>();
        long count = 0;
        var entries = condition == null ? draft.entries(target) : draft.indexedEntries(target, condition);
        for (var entry : entries) {
            if (matches.test(entry)) {
                if (!references.isEmpty()) {
                    removed.add(entry.row());
                }
                draft.set(target, entry.slot(), null);
                count++;
            }
        }
        if (count != 0) {
            references.forEach(reference -> followRemoval(draft, reference, target, removed));
        }
        return count;
    }

    void followRemoval(Draft draft, Reference reference, Target parent, List<Row> removed) {
        var foreignKey = reference.foreignKey();
        var child = reference.child();
        var foreignIndex = java.util.Objects.requireNonNull(this.stored.constraintIndexes.foreignIndexes.get(foreignKey.id()),
                "Missing foreign-key index: " + foreignKey.id());
        var spec = foreignIndex.spec;
        var removedKeys = keys(removed, spec.parentPositions());
        switch (foreignKey.removalRule()) {
            case CASCADE -> {
                var slots = new HashSet<Long>();
                for (var key : removedKeys) {
                    for (var slot : childSlots(draft, spec, key)) {
                        var row = draft.row(child, slot);
                        if (row != null && row.key(spec.childPositions()).filter(key::equals).isPresent()) {
                            slots.add(slot);
                        }
                    }
                }
                removeSlots(draft, child, slots);
            }
            case SET_NULL -> {
                for (var key : removedKeys) {
                    var positions = spec.childPositions();
                    for (var slot : childSlots(draft, spec, key)) {
                        var row = draft.row(child, slot);
                        if (row != null && row.key(positions).filter(key::equals).isPresent()) {
                            draft.set(child, slot, detached(child.table(), row, positions));
                        }
                    }
                }
            }
            case null, default -> {
            }
        }
    }

    Set<Long> childSlots(Draft draft, ConstraintIndexes.ForeignSpec foreignKey, List<Object> key) {
        var slots = this.stored.referencingRows(foreignKey.id(), key).stream()
                .map(StoredRows.RowId::slot).collect(Collectors.toCollection(HashSet::new));
        return slots;
    }

    long removeSlots(Draft draft, Target target, Set<Long> slots) {
        var references = references(draft.visible, target);
        var removed = new ArrayList<Row>();
        long count = 0;
        for (var slot : slots) {
            var row = draft.row(target, slot);
            if (row != null) {
                if (!references.isEmpty()) {
                    removed.add(row);
                }
                draft.set(target, slot, null);
                count++;
            }
        }
        if (count != 0) {
            references.forEach(reference -> followRemoval(draft, reference, target, removed));
        }
        return count;
    }

    static Row detached(Table table, Row row, List<Integer> positions) {
        var detached = row;
        for (var position : positions) {
            var column = table.columns().get(position);
            if (column.mustHaveValue()) {
                throw Reason.NULL_NOT_ALLOWED.of(column.name());
            }
            detached = detached.with(position, null);
        }
        return detached;
    }

    @Requirement({ R5_1, R5_2, R5_3 })
    public Outcome empty(UnitOfWork unit, Name name) {
        var draft = new Draft(unit);
        var target = target(draft.visible, name);
        if (references(draft.visible, target).stream().anyMatch(reference -> !reference.child().is(target))) {
            throw Reason.TABLE_TO_EMPTY_IS_REFERENCED.of(name.asTyped());
        }
        for (var entry : draft.entries(target)) {
            draft.set(target, entry.slot(), null);
        }
        draft.keep();
        return Outcome.withoutNote(0);
    }

    List<Reference> references(Definitions visible, Target parent) {
        var indexes = this.stored.constraintIndexes;
        var incoming = indexes.incoming.getOrDefault(parent.table().id(), List.of());
        indexes.relationshipVisits += incoming.size();
        return incoming.stream().map(index -> {
            var spec = index.spec;
            var schema = visible.schema(spec.childSchema());
            var table = java.util.Objects.requireNonNull(schema.tables().get(spec.childTable()),
                    "Missing foreign-key child table: " + spec.childTable());
            return new Reference(new Target(schema, table), spec.constraint());
        }).toList();
    }

    static Set<List<Object>> keys(List<Row> rows, List<Integer> positions) {
        return rows.stream().map(row -> row.key(positions)).flatMap(Optional::stream).collect(Collectors.toSet());
    }

    /// Checks every table the statement touched, and every table that points to one of them.
    @Requirement({ R2_2, R2_3, R2_4, R2_5, R2_6 })
    void check(Draft draft, Target statementTarget, String operation) {
        for (var target : List.copyOf(draft.touched.values())) {
            var table = draft.changed.get(target.table().id());
            if (table != null) {
                this.stored.requireValidConstraintDelta(target.table(), table.indexChanges());
            }
            target.table().constraints().stream().filter(constraint -> !constraint.isForeignKey())
                    .forEach(check -> requireCheck(draft, target, check));
            target.table().constraints().stream().filter(Constraint::isForeignKey)
                    .forEach(foreignKey -> {
                        this.stored.constraintIndexes.relationshipVisits++;
                        requireReferenced(draft, new Reference(target, foreignKey), statementTarget, operation);
                    });
            references(draft.visible, target)
                    .forEach(reference -> requireReferenced(draft, reference, statementTarget, operation));
        }
    }

    void requireCheck(Draft draft, Target target, Constraint check) {
        var compiled = this.stored.constraintIndexes.check(check);
        var changed = draft.changed.get(target.table().id());
        var violation = false;
        if (compiled.rowLocal() && changed != null) {
            var scope = target.scope(target.table().name());
            var calculation = draft.answering.calculation();
            for (var change : changed.indexChanges()) {
                this.stored.constraintIndexes.deltaEntries++;
                if (change.next() != null) {
                    this.stored.checkEvaluated();
                    if (Boolean.FALSE.equals(calculation.value(compiled.expression(), scope.with(change.next().values())))) {
                        violation = true;
                        break;
                    }
                }
            }
        } else {
            violation = violations(draft, target, check) > 0;
        }
        if (violation) {
            throw Reason.CHECK_VIOLATED.of(target.schema().name() + "." + target.table().name(), check.name());
        }
    }

    static void requireDistinct(List<Row> rows, List<Integer> positions, String name, String tableName) {
        var seen = new HashSet<List<Object>>();
        var shared = rows.stream().map(row -> row.key(positions)).flatMap(Optional::stream).anyMatch(key -> !seen.add(key));
        if (shared) {
            throw Reason.DUPLICATE_KEY.of(name, tableName);
        }
    }

    void requireReferenced(Draft draft, Reference reference, Target statementTarget, String operation) {
        var foreignKey = reference.foreignKey();
        var foreignIndex = java.util.Objects.requireNonNull(this.stored.constraintIndexes.foreignIndexes.get(foreignKey.id()),
                "Missing foreign-key index: " + foreignKey.id());
        var spec = foreignIndex.spec;
        var childChanges = draft.changed.get(spec.childTableId());
        var parentChanges = draft.changed.get(spec.parentTableId());
        var parentView = parentView(parentChanges, spec);
        if (childChanges != null) {
            for (var change : childChanges.indexChanges()) {
                this.stored.constraintIndexes.deltaEntries++;
                if (change.next() == null) {
                    continue;
                }
                var previousKey = change.previous() == null ? Optional.<List<Object>>empty()
                        : change.previous().key(spec.childPositions());
                var key = change.next().key(spec.childPositions());
                if (previousKey.equals(key)) {
                    continue;
                }
                if (key.isPresent() && !parentContains(spec, key.get(), parentView)) {
                    foreignKeyViolation(foreignKey, statementTarget, operation, key.get());
                }
            }
        }
        if (parentChanges == null) {
            return;
        }
        for (var change : parentChanges.indexChanges()) {
            this.stored.constraintIndexes.deltaEntries++;
            var oldKey = change.previous() == null ? Optional.<List<Object>>empty()
                    : change.previous().key(spec.parentPositions());
            var newKey = change.next() == null ? Optional.<List<Object>>empty()
                    : change.next().key(spec.parentPositions());
            if (oldKey.isEmpty() || oldKey.equals(newKey)) {
                continue;
            }
            var children = this.stored.referencingRows(foreignKey.id(), oldKey.get());
            for (var childId : children) {
                var row = draft.row(reference.child(), childId.slot());
                if (row != null && row.key(spec.childPositions()).filter(oldKey.get()::equals).isPresent()
                        && !parentContains(spec, oldKey.get(), parentView)) {
                    foreignKeyViolation(foreignKey, statementTarget, operation, oldKey.get());
                }
            }
        }
    }

    ParentView parentView(Draft.TableDraft changed, ConstraintIndexes.ForeignSpec foreignKey) {
        if (changed == null) {
            return null;
        }
        var changes = new HashMap<Long, ConstraintIndexes.Change>();
        var keys = new HashSet<List<Object>>();
        for (var change : changed.indexChanges()) {
            this.stored.constraintIndexes.deltaEntries++;
            changes.put(change.slot(), change);
            if (change.next() != null) {
                change.next().key(foreignKey.parentPositions()).ifPresent(keys::add);
            }
        }
        return new ParentView(changes, keys);
    }

    boolean parentContains(ConstraintIndexes.ForeignSpec foreignKey, List<Object> key, ParentView view) {
        this.stored.exactKeyLookup();
        if (view == null) {
            return this.stored.exactOwner(foreignKey.parentIndexId(), key) != null;
        }
        if (view.finalKeys().contains(key)) {
            return true;
        }
        var owner = this.stored.exactOwner(foreignKey.parentIndexId(), key);
        return owner != null && !view.changes().containsKey(owner.slot());
    }

    static void foreignKeyViolation(Constraint foreignKey, Target statementTarget, String operation, List<Object> key) {
        throw Reason.FOREIGN_KEY_VIOLATED.of(foreignKey.name(), statementTarget.table().name(), operation, keyText(key));
    }

    static String keyText(List<Object> key) {
        return key.stream().map(String::valueOf).collect(Collectors.joining(",", "(", ")"));
    }
}
