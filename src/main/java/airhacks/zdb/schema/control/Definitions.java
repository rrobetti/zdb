package airhacks.zdb.schema.control;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.function.BiConsumer;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Column;
import airhacks.zdb.schema.entity.Constraint;
import airhacks.zdb.schema.entity.Index;
import airhacks.zdb.schema.entity.Key;
import airhacks.zdb.schema.entity.Schema;
import airhacks.zdb.schema.entity.Sequence;
import airhacks.zdb.schema.entity.Synonym;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.schema.entity.View;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// Holds every definition of one database. A change first saves the earlier state with the unit of work.
public class Definitions {

    public static final String DEFAULT_SCHEMA = "APP";
    public static final String BUILT_IN_SCHEMA = "SYS";
    static final String TABLE_OR_VIEW = "Table/View";
    static final String SCHEMA = "Schema";

    Map<String, Schema> schemas = new LinkedHashMap<>();
    long generatedNames;
    volatile Map<String, Schema> confirmed;
    volatile long confirmedGeneratedNames;
    volatile UnitOfWork writer;
    volatile ExistingRows existingRows = (_, _, _, _) -> {};
    volatile BiConsumer<UnitOfWork, String> removedRows = (_, _) -> {};
    volatile BiConsumer<UnitOfWork, Definitions> constraintIndexesChanged = (_, _) -> {};
    boolean constraintIndexesAttached;

    public Definitions() {
        var builtIn = new Schema(BUILT_IN_SCHEMA);
        BuiltInTables.definitions().forEach(builtIn::keep);
        this.schemas.put(BUILT_IN_SCHEMA, builtIn);
        this.schemas.put(DEFAULT_SCHEMA, new Schema(DEFAULT_SCHEMA));
        this.confirmed = snapshot();
    }

    Definitions(Map<String, Schema> schemas, long generatedNames) {
        this.schemas = schemas;
        this.confirmed = schemas;
        this.generatedNames = generatedNames;
        this.confirmedGeneratedNames = generatedNames;
    }

    /// True while the unit of work has unfinished changes of the definitions.
    public boolean isChangedBy(UnitOfWork unit) {
        return unit != null && this.writer == unit;
    }

    public long generatedNames() {
        return this.generatedNames;
    }

    /// Puts back the definitions that an earlier run of the application confirmed. The built-in schema stays as it is.
    public void restore(Collection<Schema> restored, long generatedNames) {
        restored.forEach(schema -> this.schemas.put(schema.name(), schema));
        this.generatedNames = generatedNames;
        this.confirmed = snapshot();
        this.confirmedGeneratedNames = generatedNames;
    }

    /// The unit of work first takes the writer role, so the earlier state it saves is the confirmed one.
    void changing(UnitOfWork unit) {
        unit.reserveWriterRole();
        if (this.writer != unit) {
            this.writer = unit;
            unit.onEnd(this::publish);
        }
        var earlier = snapshot();
        unit.onUndo(() -> this.schemas = earlier);
    }

    void publish() {
        this.confirmed = snapshot();
        this.confirmedGeneratedNames = this.generatedNames;
        this.writer = null;
    }

    /// The definitions as a unit of work sees them: its own unfinished changes, and of other units of work only the confirmed ones.
    public Definitions seenBy(UnitOfWork viewer) {
        if (viewer != null && this.writer == viewer) {
            return this;
        }
        return new Definitions(this.confirmed, this.confirmedGeneratedNames);
    }

    Map<String, Schema> snapshot() {
        var copy = new LinkedHashMap<String, Schema>();
        this.schemas.values().forEach(schema -> copy.put(schema.name(), schema.copy()));
        return copy;
    }

    public Collection<Schema> schemas() {
        return List.copyOf(this.schemas.values());
    }

    public Schema schema(String name) {
        return Optional.ofNullable(this.schemas.get(name)).orElseThrow(() -> Reason.NO_SUCH_SCHEMA.of(name));
    }

    Stream<Table> allTables() {
        return this.schemas.values().stream().flatMap(schema -> schema.tables().values().stream());
    }

    /// Derby creates the schema of a new table or view when it does not exist yet.
    Schema schemaToDefineIn(UnitOfWork unit, String name, String operation) {
        if (BUILT_IN_SCHEMA.equals(name)) {
            throw Reason.NOT_ALLOWED_IN_SCHEMA.of(operation, name);
        }
        if (!this.schemas.containsKey(name)) {
            defineSchema(unit, name);
        }
        return this.schemas.get(name);
    }

    Schema changeableSchema(String name, String operation) {
        var schema = schema(name);
        if (BUILT_IN_SCHEMA.equals(name)) {
            throw Reason.NOT_ALLOWED_IN_SCHEMA.of(operation, name);
        }
        return schema;
    }

    Table existingTable(Schema schema, String tableName, String operation) {
        return Optional.ofNullable(schema.tables().get(tableName))
                .orElseThrow(() -> Reason.NOTHING_TO_ACT_ON.of(operation, tableName));
    }

    static String qualified(Schema schema, String name) {
        return schema.name() + "." + name;
    }

    static String quoted(Schema schema, String name) {
        return "\"%s\".\"%s\"".formatted(schema.name(), name);
    }

    public void defineSchema(UnitOfWork unit, String name) {
        unit.reserveWriterRole();
        if (name.startsWith(BUILT_IN_SCHEMA)) {
            throw Reason.RESERVED_SCHEMA_NAME.of(name);
        }
        if (this.schemas.containsKey(name)) {
            throw Reason.ALREADY_EXISTS.of(SCHEMA, name);
        }
        changing(unit);
        this.schemas.put(name, new Schema(name));
    }

    public void removeSchema(UnitOfWork unit, String name) {
        unit.reserveWriterRole();
        var schema = schema(name);
        if (BUILT_IN_SCHEMA.equals(name)) {
            throw Reason.SCHEMA_NOT_DROPPABLE.of(name);
        }
        if (!schema.isEmpty()) {
            throw Reason.SCHEMA_NOT_EMPTY.of(name);
        }
        changing(unit);
        this.schemas.remove(name);
    }

    public void defineTable(UnitOfWork unit, String schemaName, Table definition) {
        unit.reserveWriterRole();
        var schema = schemaToDefineIn(unit, schemaName, "CREATE TABLE");
        if (schema.holds(definition.name())) {
            throw Reason.ALREADY_IN.of(TABLE_OR_VIEW, definition.name(), SCHEMA, schemaName);
        }
        var table = validated(schema, definition, true);
        changing(unit);
        schema.keep(table);
        this.constraintIndexesChanged.accept(unit, this);
    }

    /// Checks a table definition as Derby does and completes it: names for unnamed keys and constraints,
    /// the key a foreign key points to. In a new table the columns of the primary key must have a value.
    public Table validated(Schema schema, Table definition, boolean isNew) {
        rejectDuplicateColumns(definition);
        var named = named(definition);
        rejectDuplicateNames(named);
        if (named.keys().stream().filter(Key::isPrimary).count() > 1) {
            throw Reason.SECOND_PRIMARY_KEY.of(named.name());
        }
        named.keys().forEach(key -> rejectUnknownColumns(named, key.columns()));
        named.keys().forEach(key -> rejectBinaryKey(named, key.columns()));
        var required = isNew ? withRequiredPrimaryKey(named) : named;
        required.keys().forEach(key -> rejectNullablePrimaryKey(required, key));
        var constraints = required.constraints().stream()
                .map(constraint -> resolved(schema, required, constraint))
                .toList();
        return new Table(required.id(), required.name(), required.columns(), required.keys(), constraints,
                required.indexes());
    }

    static void rejectDuplicateColumns(Table table) {
        var seen = new HashSet<String>();
        table.columns().stream().map(Column::name).filter(name -> !seen.add(name)).findFirst()
                .ifPresent(Definitions::duplicateColumn);
    }

    static void duplicateColumn(String name) {
        throw Reason.DUPLICATE_COLUMN.of(name);
    }

    static void rejectDuplicateNames(Table table) {
        var seen = new HashSet<String>();
        Stream.concat(table.keys().stream().map(Key::name), table.constraints().stream().map(Constraint::name))
                .filter(name -> !seen.add(name)).findFirst()
                .ifPresent(Definitions::duplicateConstraint);
    }

    static void duplicateConstraint(String name) {
        throw Reason.DUPLICATE_CONSTRAINT.of(name);
    }

    static void rejectUnknownColumns(Table table, List<String> columnNames) {
        table.firstUnknownColumn(columnNames).ifPresent(column -> unknownConstraintColumn(table, column));
    }

    static void rejectBinaryKey(Table table, List<String> columnNames) {
        if (columnNames.stream().map(table::column).flatMap(Optional::stream)
                .anyMatch(column -> column.kind() == Column.Kind.LARGE_BINARY)) {
            throw Reason.NOT_IMPLEMENTED.of("BLOB values in keys or indexes");
        }
    }

    static void unknownConstraintColumn(Table table, String column) {
        throw Reason.CONSTRAINT_COLUMN_UNKNOWN.of(table.name(), column);
    }

    static void rejectNullablePrimaryKey(Table table, Key key) {
        if (!key.isPrimary()) {
            return;
        }
        key.columns().stream().filter(name -> !table.column(name).orElseThrow().mustHaveValue()).findFirst()
                .ifPresent(Definitions::nullableKeyColumn);
    }

    static void nullableKeyColumn(String name) {
        throw Reason.KEY_COLUMN_NULLABLE.of(name);
    }

    Table named(Table table) {
        var keys = table.keys().stream().map(key -> key.name() == null ? key.named(generatedName()) : key).toList();
        var constraints = table.constraints().stream()
                .map(constraint -> constraint.name() == null ? constraint.named(generatedName()) : constraint)
                .toList();
        return new Table(table.id(), table.name(), table.columns(), keys, constraints, table.indexes());
    }

    String generatedName() {
        return "SQL%018d".formatted(++this.generatedNames);
    }

    static Table withRequiredPrimaryKey(Table table) {
        var keyColumns = table.primaryKey().map(Key::columns).orElse(List.of());
        return table.withColumns(table.columns().stream()
                .map(column -> keyColumns.contains(column.name()) ? column.mustHaveValue(true) : column)
                .toList());
    }

    Constraint resolved(Schema schema, Table table, Constraint constraint) {
        if (!constraint.isForeignKey()) {
            return constraint;
        }
        rejectUnknownColumns(table, constraint.columns());
        rejectBinaryKey(table, constraint.columns());
        var target = referencedTable(schema, table, constraint);
        var key = constraint.referencedColumns().isEmpty()
                ? target.primaryKey().orElseThrow(() -> Reason.REFERENCED_TABLE_WITHOUT_PRIMARY_KEY
                        .of(constraint.name(), target.name()))
                : target.keyOver(constraint.referencedColumns()).orElseThrow(() -> Reason.REFERENCED_KEY_MISSING
                        .of(constraint.name(), target.name()));
        if (key.columns().size() != constraint.columns().size()) {
            throw Reason.REFERENCED_KEY_MISSING.of(constraint.name(), target.name());
        }
        return constraint.pointingTo(constraint.referencedSchema(), target.name(), key.columns());
    }

    Table referencedTable(Schema schema, Table table, Constraint constraint) {
        var pointsToItself = constraint.pointsTo(schema.name(), table.name());
        if (pointsToItself) {
            return table;
        }
        return Optional.ofNullable(this.schemas.get(constraint.referencedSchema()))
                .map(referencedSchema -> referencedSchema.tables().get(constraint.referencedTable()))
                .orElseThrow(() -> Reason.REFERENCED_TABLE_MISSING.of(constraint.name(),
                        constraint.referencedSchema() + "." + constraint.referencedTable()));
    }

    /// Adds the columns, keys and constraints of `addition` to an existing table.
    public void extendTable(UnitOfWork unit, String schemaName, String tableName, Table addition) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "ALTER TABLE");
        var table = existingTable(schema, tableName, "ALTER TABLE");
        addition.columns().stream().filter(column -> table.column(column.name()).isPresent()).findFirst()
                .ifPresent(column -> columnExists(schema, table, column.name()));
        var named = named(addition);
        Stream.concat(named.keys().stream().map(Key::name), named.constraints().stream().map(Constraint::name))
                .filter(name -> table.key(name).isPresent() || table.constraint(name).isPresent()).findFirst()
                .ifPresent(name -> constraintExists(schema, name));
        var extended = new Table(table.id(), table.name(),
                Stream.concat(table.columns().stream(), named.columns().stream()).toList(),
                Stream.concat(table.keys().stream(), named.keys().stream()).toList(),
                Stream.concat(table.constraints().stream(), named.constraints().stream()).toList(),
                table.indexes());
        var validated = validated(schema, extended, false);
        changing(unit);
        schema.keep(validated);
        requireFittingRows(unit, schema, table, validated, named);
        this.constraintIndexesChanged.accept(unit, this);
    }

    /// The table is as it was when its rows violate an added key or constraint.
    void requireFittingRows(UnitOfWork unit, Schema schema, Table earlier, Table extended, Table addition) {
        var addedNames = Stream.concat(addition.keys().stream().map(Key::name), addition.constraints().stream().map(Constraint::name))
                .collect(Collectors.toSet());
        try {
            this.existingRows.requireFitting(unit, schema, extended, addedNames);
        } catch (Rejection rejection) {
            schema.keep(earlier);
            throw rejection;
        }
    }

    /// From now on the rows of a table decide whether the table can take a new key or constraint.
    public void checkExistingRowsWith(ExistingRows existingRows) {
        this.existingRows = existingRows;
    }

    /// Lets row storage discard a table only if the schema removal is confirmed.
    public void discardRemovedRowsWith(BiConsumer<UnitOfWork, String> removedRows) {
        this.removedRows = removedRows;
    }

    /// Lets row storage reconcile database-owned exact indexes after a constraint definition changes.
    public synchronized void constraintIndexesChangedWith(BiConsumer<UnitOfWork, Definitions> changed) {
        if (this.constraintIndexesAttached) {
            throw new IllegalStateException("Definitions already have constraint indexes");
        }
        this.constraintIndexesChanged = changed;
        this.constraintIndexesAttached = true;
    }

    static void columnExists(Schema schema, Table table, String column) {
        throw Reason.ALREADY_IN.of("Column", column, TABLE_OR_VIEW, quoted(schema, table.name()));
    }

    static void constraintExists(Schema schema, String name) {
        throw Reason.ALREADY_IN.of("Constraint", name, SCHEMA, schema.name());
    }

    /// Removes a key or constraint by name; `null` names the primary key.
    public void removeKeyOrConstraint(UnitOfWork unit, String schemaName, String tableName, String name) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "ALTER TABLE");
        var table = existingTable(schema, tableName, "ALTER TABLE");
        var constraintName = name == null ? table.primaryKey().map(Key::name).orElse("PRIMARY KEY") : name;
        if (table.key(constraintName).isEmpty() && table.constraint(constraintName).isEmpty()) {
            throw Reason.NO_SUCH_CONSTRAINT.of(qualified(schema, constraintName), quoted(schema, tableName));
        }
        table.key(constraintName).ifPresent(key -> rejectReferencedKey(schema, table, key, false));
        changing(unit);
        schema.keep(table.withoutKeyOrConstraint(constraintName));
        this.constraintIndexesChanged.accept(unit, this);
    }

    void rejectReferencedKey(Schema schema, Table table, Key key, boolean byOthersOnly) {
        allTables()
                .filter(other -> !byOthersOnly || other != table)
                .flatMap(other -> other.constraints().stream())
                .filter(constraint -> constraint.pointsTo(schema.name(), table.name()))
                .filter(constraint -> key.covers(constraint.referencedColumns()))
                .findFirst()
                .ifPresent(constraint -> referencedKey(key, constraint));
    }

    static void referencedKey(Key key, Constraint constraint) {
        throw Reason.CONSTRAINT_RELIES_ON_IT.of("DROP CONSTRAINT", key.name(), "CONSTRAINT", constraint.name());
    }

    Column existingColumn(Schema schema, Table table, String columnName) {
        return table.column(columnName)
                .orElseThrow(() -> Reason.NO_SUCH_COLUMN.of(columnName, qualified(schema, table.name())));
    }

    public void requireValue(UnitOfWork unit, String schemaName, String tableName, String columnName, boolean required) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "ALTER TABLE");
        var table = existingTable(schema, tableName, "ALTER TABLE");
        var column = existingColumn(schema, table, columnName);
        if (!required && table.isInKey(columnName)) {
            throw Reason.KEY_COLUMN_MUST_STAY_REQUIRED.of(columnName);
        }
        changing(unit);
        schema.keep(table.replacing(column.mustHaveValue(required)));
    }

    public void changeDefault(UnitOfWork unit, String schemaName, String tableName, String columnName, String value) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "ALTER TABLE");
        var table = existingTable(schema, tableName, "ALTER TABLE");
        var column = existingColumn(schema, table, columnName);
        changing(unit);
        schema.keep(table.replacing(column.withDefault(value)));
    }

    public void changeType(UnitOfWork unit, String schemaName, String tableName, String columnName, String type) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "ALTER TABLE");
        var table = existingTable(schema, tableName, "ALTER TABLE");
        var column = existingColumn(schema, table, columnName);
        if (TableReader.kindOf(type) != column.kind()) {
            throw Reason.TYPE_NOT_CHANGEABLE.of(columnName);
        }
        changing(unit);
        schema.keep(table.replacing(column.withType(type)));
    }

    public void renameTable(UnitOfWork unit, String schemaName, String tableName, String newName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "RENAME TABLE");
        var table = existingTable(schema, tableName, "RENAME TABLE");
        if (schema.holds(newName)) {
            throw Reason.ALREADY_IN.of(TABLE_OR_VIEW, newName, SCHEMA, schemaName);
        }
        rejectRelyingView(schema, tableName, "RENAME");
        table.keys().forEach(key -> rejectReferencedKey(schema, table, key, true));
        changing(unit);
        schema.tables().remove(tableName);
        schema.keep(table.renamed(schemaName, newName));
        this.constraintIndexesChanged.accept(unit, this);
    }

    public void renameColumn(UnitOfWork unit, String schemaName, String tableName, String columnName, String newName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "RENAME COLUMN");
        var table = existingTable(schema, tableName, "RENAME COLUMN");
        existingColumn(schema, table, columnName);
        if (table.column(newName).isPresent()) {
            columnExists(schema, table, newName);
        }
        table.keys().stream().filter(key -> key.columns().contains(columnName))
                .forEach(key -> rejectReferencedKey(schema, table, key, true));
        changing(unit);
        schema.keep(table.withRenamedColumn(schemaName, columnName, newName));
        this.constraintIndexesChanged.accept(unit, this);
    }

    public void renameIndex(UnitOfWork unit, String schemaName, String indexName, String newName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "RENAME INDEX");
        var table = schema.tableWithIndex(indexName).orElseThrow(() -> Reason.NO_SUCH_INDEX.of(indexName));
        if (schema.tableWithIndex(newName).isPresent()) {
            throw Reason.ALREADY_IN.of("Index", newName, SCHEMA, schemaName);
        }
        changing(unit);
        schema.keep(table.withRenamedIndex(indexName, newName));
        this.constraintIndexesChanged.accept(unit, this);
    }

    public void removeTable(UnitOfWork unit, String schemaName, String tableName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "DROP TABLE");
        var table = existingTable(schema, tableName, "DROP TABLE");
        rejectRelyingView(schema, tableName, "DROP TABLE");
        table.keys().forEach(key -> rejectReferencedKey(schema, table, key, true));
        changing(unit);
        schema.tables().remove(tableName);
        this.removedRows.accept(unit, table.id());
        this.constraintIndexesChanged.accept(unit, this);
    }

    void rejectRelyingView(Schema schema, String relationName, String operation) {
        var qualifiedName = qualified(schema, relationName);
        this.schemas.values().stream()
                .flatMap(other -> other.views().values().stream())
                .filter(view -> view.reliesOn(qualifiedName))
                .findFirst()
                .ifPresent(view -> relyingView(operation, relationName, view));
    }

    static void relyingView(String operation, String relationName, View view) {
        throw Reason.VIEW_RELIES_ON_IT.of(operation, relationName, view.name());
    }

    public void defineIndex(UnitOfWork unit, String schemaName, String tableName, Index index) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "CREATE INDEX");
        var table = existingTable(schema, tableName, "CREATE INDEX");
        table.firstUnknownColumn(index.columns()).ifPresent(column -> unknownColumn(table, column));
        rejectBinaryKey(table, index.columns());
        if (schema.tableWithIndex(index.name()).isPresent()) {
            throw Reason.ALREADY_IN.of("Index", index.name(), SCHEMA, schemaName);
        }
        if (index.noSharedValues()) {
            this.existingRows.requireFitting(unit, schema, table.with(index), java.util.Set.of(index.name()));
        }
        changing(unit);
        schema.keep(table.with(index));
        this.constraintIndexesChanged.accept(unit, this);
    }

    static void unknownColumn(Table table, String column) {
        throw Reason.NO_SUCH_COLUMN.of(column, table.name());
    }

    public void removeIndex(UnitOfWork unit, String schemaName, String indexName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "DROP INDEX");
        var table = schema.tableWithIndex(indexName).orElseThrow(() -> Reason.NO_SUCH_INDEX.of(indexName));
        changing(unit);
        schema.keep(table.withoutIndex(indexName));
        this.constraintIndexesChanged.accept(unit, this);
    }

    /// Answers the qualified name of an existing table, view or synonym.
    public String relation(String schemaName, String relationName, String asTyped) {
        var schema = this.schemas.get(schemaName);
        if (schema == null || !schema.holds(relationName)) {
            throw Reason.NO_SUCH_RELATION.of(asTyped);
        }
        return qualified(schema, relationName);
    }

    public void defineView(UnitOfWork unit, String schemaName, View view) {
        unit.reserveWriterRole();
        var schema = schemaToDefineIn(unit, schemaName, "CREATE VIEW");
        if (schema.holds(view.name())) {
            throw Reason.ALREADY_IN.of(TABLE_OR_VIEW, view.name(), SCHEMA, schemaName);
        }
        changing(unit);
        schema.views().put(view.name(), view);
    }

    public void removeView(UnitOfWork unit, String schemaName, String viewName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "DROP VIEW");
        if (!schema.views().containsKey(viewName)) {
            throw Reason.NO_SUCH_VIEW.of(viewName);
        }
        rejectRelyingView(schema, viewName, "DROP VIEW");
        changing(unit);
        schema.views().remove(viewName);
    }

    public void defineSequence(UnitOfWork unit, String schemaName, Sequence sequence) {
        unit.reserveWriterRole();
        var schema = schemaToDefineIn(unit, schemaName, "CREATE SEQUENCE");
        if (schema.sequences().containsKey(sequence.name())) {
            throw Reason.ALREADY_EXISTS.of("Sequence", sequence.name());
        }
        changing(unit);
        schema.sequences().put(sequence.name(), sequence);
    }

    public void removeSequence(UnitOfWork unit, String schemaName, String sequenceName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "DROP SEQUENCE");
        if (!schema.sequences().containsKey(sequenceName)) {
            throw Reason.NOTHING_TO_ACT_ON.of("DROP SEQUENCE", sequenceName);
        }
        changing(unit);
        schema.sequences().remove(sequenceName);
    }

    public void defineSynonym(UnitOfWork unit, String schemaName, Synonym synonym) {
        unit.reserveWriterRole();
        var schema = schemaToDefineIn(unit, schemaName, "CREATE SYNONYM");
        if (schema.holdsTableOrView(synonym.name())) {
            throw Reason.ALREADY_EXISTS.of(TABLE_OR_VIEW, synonym.name());
        }
        if (schema.synonyms().containsKey(synonym.name())) {
            throw Reason.ALREADY_EXISTS.of("Synonym", synonym.name());
        }
        changing(unit);
        schema.synonyms().put(synonym.name(), synonym);
    }

    public void removeSynonym(UnitOfWork unit, String schemaName, String synonymName) {
        unit.reserveWriterRole();
        var schema = changeableSchema(schemaName, "DROP SYNONYM");
        if (!schema.synonyms().containsKey(synonymName)) {
            throw Reason.NOTHING_TO_ACT_ON.of("DROP SYNONYM", synonymName);
        }
        changing(unit);
        schema.synonyms().remove(synonymName);
    }
}
