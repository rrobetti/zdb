package airhacks.zdb.schema.entity;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

public record Table(String id, String name, List<Column> columns, List<Key> keys, List<Constraint> constraints,
        List<Index> indexes) {

    public static Table of(String name, List<Column> columns, List<Key> keys, List<Constraint> constraints) {
        return new Table(newId(), name, columns, keys, constraints, List.of());
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    static <T> List<T> plus(List<T> list, T addition) {
        return Stream.concat(list.stream(), Stream.of(addition)).toList();
    }

    static List<String> replaced(List<String> names, String oldName, String newName) {
        return names.stream().map(name -> name.equals(oldName) ? newName : name).toList();
    }

    public Optional<Column> column(String columnName) {
        return this.columns.stream().filter(column -> column.name().equals(columnName)).findFirst();
    }

    public int position(String columnName) {
        return this.columns.stream().map(Column::name).toList().indexOf(columnName) + 1;
    }

    public Optional<String> firstUnknownColumn(List<String> columnNames) {
        return columnNames.stream().filter(columnName -> column(columnName).isEmpty()).findFirst();
    }

    public Optional<Key> primaryKey() {
        return this.keys.stream().filter(Key::isPrimary).findFirst();
    }

    public Optional<Key> keyOver(List<String> columnNames) {
        return this.keys.stream().filter(key -> key.covers(columnNames)).findFirst();
    }

    public Optional<Key> key(String keyName) {
        return this.keys.stream().filter(key -> key.name().equals(keyName)).findFirst();
    }

    public Optional<Constraint> constraint(String constraintName) {
        return this.constraints.stream().filter(constraint -> constraint.name().equals(constraintName)).findFirst();
    }

    public Optional<Index> index(String indexName) {
        return this.indexes.stream().filter(index -> index.name().equals(indexName)).findFirst();
    }

    public boolean isInKey(String columnName) {
        return this.keys.stream().anyMatch(key -> key.columns().contains(columnName));
    }

    public Optional<Constraint> foreignKeyTo(String schema, String table) {
        return this.constraints.stream().filter(constraint -> constraint.pointsTo(schema, table)).findFirst();
    }

    public long referenceCount(Key key, Stream<Table> allTables, String schema) {
        return allTables.flatMap(table -> table.constraints().stream())
                .filter(constraint -> constraint.pointsTo(schema, this.name))
                .filter(constraint -> key.covers(constraint.referencedColumns()))
                .count();
    }

    public Table with(Column column) {
        return new Table(this.id, this.name, plus(this.columns, column), this.keys, this.constraints, this.indexes);
    }

    public Table with(Key key) {
        return new Table(this.id, this.name, this.columns, plus(this.keys, key), this.constraints, this.indexes);
    }

    public Table with(Constraint constraint) {
        return new Table(this.id, this.name, this.columns, this.keys, plus(this.constraints, constraint), this.indexes);
    }

    public Table with(Index index) {
        return new Table(this.id, this.name, this.columns, this.keys, this.constraints, plus(this.indexes, index));
    }

    public Table withColumns(List<Column> newColumns) {
        return new Table(this.id, this.name, newColumns, this.keys, this.constraints, this.indexes);
    }

    public Table replacing(Column changed) {
        return withColumns(this.columns.stream()
                .map(column -> column.name().equals(changed.name()) ? changed : column)
                .toList());
    }

    public Table withoutKeyOrConstraint(String constraintName) {
        return new Table(this.id, this.name, this.columns,
                this.keys.stream().filter(key -> !key.name().equals(constraintName)).toList(),
                this.constraints.stream().filter(constraint -> !constraint.name().equals(constraintName)).toList(),
                this.indexes);
    }

    public Table withoutIndex(String indexName) {
        return new Table(this.id, this.name, this.columns, this.keys, this.constraints,
                this.indexes.stream().filter(index -> !index.name().equals(indexName)).toList());
    }

    public Table withRenamedIndex(String oldName, String newName) {
        return new Table(this.id, this.name, this.columns, this.keys, this.constraints,
                this.indexes.stream().map(index -> index.name().equals(oldName) ? index.renamed(newName) : index).toList());
    }

    public Table renamed(String schema, String newName) {
        var renamedConstraints = this.constraints.stream()
                .map(constraint -> constraint.pointsTo(schema, this.name)
                        ? constraint.pointingTo(schema, newName, constraint.referencedColumns()) : constraint)
                .toList();
        return new Table(this.id, newName, this.columns, this.keys, renamedConstraints, this.indexes);
    }

    public Table withRenamedColumn(String schema, String oldName, String newName) {
        return new Table(this.id, this.name,
                this.columns.stream().map(column -> column.name().equals(oldName) ? column.renamed(newName) : column).toList(),
                this.keys.stream().map(key -> key.withRenamedColumn(oldName, newName)).toList(),
                this.constraints.stream().map(constraint -> {
                    var renamed = constraint.withRenamedColumn(oldName, newName);
                    return constraint.pointsTo(schema, this.name)
                            ? renamed.pointingTo(schema, this.name, replaced(constraint.referencedColumns(), oldName, newName))
                            : renamed;
                }).toList(),
                this.indexes.stream().map(index -> index.withRenamedColumn(oldName, newName)).toList());
    }
}
