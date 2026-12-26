package airhacks.zdb.schema.control;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.control.StatementReader.Name;
import airhacks.zdb.schema.entity.Index;
import airhacks.zdb.schema.entity.Sequence;
import airhacks.zdb.schema.entity.Synonym;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.schema.entity.View;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// What the statements of one application session state about definitions: each is read and carried out here.
/// The session ends with this object: its schema choice and its temporary tables go with it.
public class StatedDefinitions {

    static final String TEMPORARY_SCHEMA = "SESSION";
    static final String TABLE_OR_VIEW = "Table/View";

    Definitions definitions;
    String currentSchema = Definitions.DEFAULT_SCHEMA;
    Map<String, Table> temporaryTables = new LinkedHashMap<>();

    public StatedDefinitions(Definitions definitions) {
        this.definitions = definitions;
    }

    public String currentSchema() {
        return this.currentSchema;
    }

    /// The temporary tables live for one session; its end removes them.
    public void forgetTemporaryTables() {
        this.temporaryTables.clear();
    }

    String schemaOf(Name name) {
        return name.schemaOr(this.currentSchema);
    }

    public void defineSchema(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("CREATE", "SCHEMA");
        var name = reader.identifier();
        reader.expectEnd();
        this.definitions.defineSchema(unit, name);
    }

    public void switchSchema(String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("SET");
        reader.accept("CURRENT");
        reader.expect("SCHEMA");
        reader.accept("=");
        var name = reader.identifier();
        reader.expectEnd();
        this.currentSchema = this.definitions.schema(name).name();
    }

    public void removeSchema(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("DROP", "SCHEMA");
        var name = reader.identifier();
        reader.expect("RESTRICT");
        reader.expectEnd();
        this.definitions.removeSchema(unit, name);
    }

    public void defineTable(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("CREATE", "TABLE");
        var name = reader.name();
        var table = TableReader.table(reader, schemaOf(name), name.name());
        reader.expectEnd();
        this.definitions.defineTable(unit, schemaOf(name), table);
    }

    public void changeTable(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("ALTER", "TABLE");
        var name = reader.name();
        var schema = schemaOf(name);
        if (reader.accept("ADD")) {
            this.definitions.extendTable(unit, schema, name.name(), addition(reader, schema, name.name()));
        } else if (reader.accept("DROP")) {
            this.definitions.removeKeyOrConstraint(unit, schema, name.name(), removedName(reader));
        } else {
            reader.expect("ALTER");
            alterColumn(unit, reader, schema, name.name());
        }
        reader.expectEnd();
    }

    static Table addition(StatementReader reader, String schema, String tableName) {
        if (reader.sees("CONSTRAINT") || reader.sees("PRIMARY") || reader.sees("UNIQUE") || reader.sees("FOREIGN")
                || reader.sees("CHECK")) {
            return TableReader.keyOrConstraint(reader, schema, tableName);
        }
        reader.accept("COLUMN");
        return TableReader.column(reader, schema, tableName);
    }

    static String removedName(StatementReader reader) {
        if (reader.accept("PRIMARY", "KEY")) {
            return null;
        }
        if (!reader.accept("CONSTRAINT") && !reader.accept("FOREIGN", "KEY") && !reader.accept("UNIQUE")
                && !reader.accept("CHECK")) {
            throw reader.syntax();
        }
        return reader.name().name();
    }

    void alterColumn(UnitOfWork unit, StatementReader reader, String schema, String tableName) {
        reader.accept("COLUMN");
        var column = reader.identifier();
        if (reader.accept("SET", "DATA", "TYPE")) {
            this.definitions.changeType(unit, schema, tableName, column, TableReader.type(reader));
        } else if (reader.accept("NOT", "NULL")) {
            this.definitions.requireValue(unit, schema, tableName, column, true);
        } else if (reader.accept("NULL")) {
            this.definitions.requireValue(unit, schema, tableName, column, false);
        } else if (reader.accept("DROP", "DEFAULT")) {
            this.definitions.changeDefault(unit, schema, tableName, column, null);
        } else if (reader.accept("WITH", "DEFAULT") || reader.accept("DEFAULT")) {
            this.definitions.changeDefault(unit, schema, tableName, column, reader.literal());
        } else {
            throw reader.syntax();
        }
    }

    public void renameTable(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("RENAME", "TABLE");
        var name = reader.name();
        reader.expect("TO");
        var newName = reader.identifier();
        reader.expectEnd();
        this.definitions.renameTable(unit, schemaOf(name), name.name(), newName);
    }

    public void renameColumn(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("RENAME", "COLUMN");
        var first = reader.identifier();
        reader.expect(".");
        var second = reader.identifier();
        var table = reader.accept(".") ? new Name(first, second) : new Name(null, first);
        var column = table.isQualified() ? reader.identifier() : second;
        reader.expect("TO");
        var newName = reader.identifier();
        reader.expectEnd();
        this.definitions.renameColumn(unit, schemaOf(table), table.name(), column, newName);
    }

    public void renameIndex(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("RENAME", "INDEX");
        var name = reader.name();
        reader.expect("TO");
        var newName = reader.identifier();
        reader.expectEnd();
        this.definitions.renameIndex(unit, schemaOf(name), name.name(), newName);
    }

    public void removeTable(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("DROP", "TABLE");
        var name = reader.name();
        reader.expectEnd();
        if (TEMPORARY_SCHEMA.equals(schemaOf(name))) {
            removeTemporaryTable(name.name());
            return;
        }
        this.definitions.removeTable(unit, schemaOf(name), name.name());
    }

    void removeTemporaryTable(String name) {
        if (this.temporaryTables.remove(name) == null) {
            throw Reason.NOTHING_TO_ACT_ON.of("DROP TABLE", name);
        }
    }

    public void defineIndex(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("CREATE");
        var noSharedValues = reader.accept("UNIQUE");
        reader.expect("INDEX");
        var name = reader.name();
        reader.expect("ON");
        var table = reader.name();
        var columns = reader.identifierList();
        reader.expectEnd();
        if (name.isQualified() && !name.schema().equals(schemaOf(table))) {
            throw Reason.INDEX_IN_OTHER_SCHEMA.of(name.name(), table.name());
        }
        this.definitions.defineIndex(unit, schemaOf(table), table.name(), Index.of(name.name(), columns, noSharedValues));
    }

    public void removeIndex(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("DROP", "INDEX");
        var name = reader.name();
        reader.expectEnd();
        this.definitions.removeIndex(unit, schemaOf(name), name.name());
    }

    public void defineView(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("CREATE", "VIEW");
        var name = reader.name();
        if (reader.sees("(")) {
            reader.identifierList();
        }
        reader.expect("AS");
        unit.reserveWriterRole();
        var reliesOn = StatementReader.of(reader.remainder()).relations().stream().map(this::existingRelation).toList();
        this.definitions.defineView(unit, schemaOf(name), View.of(name.name(), statement.strip(), reliesOn));
    }

    String existingRelation(Name relation) {
        return this.definitions.relation(schemaOf(relation), relation.name(), relation.asTyped());
    }

    public void removeView(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("DROP", "VIEW");
        var name = reader.name();
        reader.expectEnd();
        this.definitions.removeView(unit, schemaOf(name), name.name());
    }

    public void defineSequence(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("CREATE", "SEQUENCE");
        var name = reader.name();
        var dataType = reader.accept("AS") ? TableReader.type(reader) : "INTEGER";
        var start = Long.valueOf(Integer.MIN_VALUE);
        var increment = 1L;
        var cycles = false;
        while (!reader.atEnd()) {
            if (reader.accept("START", "WITH")) {
                start = reader.number();
            } else if (reader.accept("INCREMENT", "BY")) {
                increment = reader.number();
            } else if (reader.accept("CYCLE")) {
                cycles = true;
            } else if (reader.accept("MAXVALUE") || reader.accept("MINVALUE")) {
                reader.number();
            } else {
                reader.expect("NO");
                reader.identifier();
            }
        }
        this.definitions.defineSequence(unit, schemaOf(name), Sequence.of(name.name(), dataType, start, increment, cycles));
    }

    public void removeSequence(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("DROP", "SEQUENCE");
        var name = reader.name();
        reader.expect("RESTRICT");
        reader.expectEnd();
        this.definitions.removeSequence(unit, schemaOf(name), name.name());
    }

    public void defineSynonym(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("CREATE", "SYNONYM");
        var name = reader.name();
        reader.expect("FOR");
        var target = reader.name();
        reader.expectEnd();
        this.definitions.defineSynonym(unit, schemaOf(name), Synonym.of(name.name(), schemaOf(target), target.name()));
    }

    public void removeSynonym(UnitOfWork unit, String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("DROP", "SYNONYM");
        var name = reader.name();
        reader.expectEnd();
        this.definitions.removeSynonym(unit, schemaOf(name), name.name());
    }

    public void declareTemporaryTable(String statement) {
        var reader = StatementReader.of(statement);
        reader.expect("DECLARE", "GLOBAL", "TEMPORARY", "TABLE");
        var name = reader.name();
        if (name.isQualified() && !TEMPORARY_SCHEMA.equals(name.schema())) {
            throw Reason.TEMPORARY_TABLE_SCHEMA.of();
        }
        var table = TableReader.table(reader, TEMPORARY_SCHEMA, name.name());
        temporaryTableOptions(reader);
        if (this.temporaryTables.containsKey(name.name())) {
            throw Reason.ALREADY_IN.of(TABLE_OR_VIEW, name.name(), "Schema", TEMPORARY_SCHEMA);
        }
        this.temporaryTables.put(name.name(), table);
    }

    static void temporaryTableOptions(StatementReader reader) {
        var notLogged = false;
        while (!reader.atEnd()) {
            if (reader.accept("NOT", "LOGGED")) {
                notLogged = true;
            } else if (reader.accept("ON", "COMMIT")) {
                if (!reader.accept("DELETE")) {
                    reader.expect("PRESERVE");
                }
                reader.expect("ROWS");
            } else {
                reader.expect("ON", "ROLLBACK", "DELETE", "ROWS");
            }
        }
        if (!notLogged) {
            throw reader.syntax();
        }
    }
}
