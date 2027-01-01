package airhacks.zdb.recovery.control;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.entity.Column;
import airhacks.zdb.schema.entity.Constraint;
import airhacks.zdb.schema.entity.Index;
import airhacks.zdb.schema.entity.Key;
import airhacks.zdb.schema.entity.Schema;
import airhacks.zdb.schema.entity.Sequence;
import airhacks.zdb.schema.entity.Synonym;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.schema.entity.View;

/// The stored form of definitions and rows. Every later version of zdb must still read what this one writes,
/// so a value of a closed set is stored by its name and every list by its length.
public interface Encoding {

    char MISSING = '0';
    char WHOLE = 'L';
    char DECIMAL = 'D';
    char FLOATING = 'F';
    char TEXT = 'S';
    char TRUE_FALSE = 'B';
    char DATE = 'd';
    char TIME = 't';
    char TIMESTAMP = 'T';
    char BINARY = 'b';

    static void text(DataOutputStream out, String text) throws IOException {
        out.writeBoolean(text != null);
        if (text != null) {
            var bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.writeInt(bytes.length);
            out.write(bytes);
        }
    }

    static String text(DataInputStream in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        var bytes = new byte[in.readInt()];
        in.readFully(bytes);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    static void texts(DataOutputStream out, List<String> texts) throws IOException {
        out.writeInt(texts.size());
        for (var text : texts) {
            text(out, text);
        }
    }

    static List<String> texts(DataInputStream in) throws IOException {
        var count = in.readInt();
        var texts = new ArrayList<String>();
        for (var index = 0; index < count; index++) {
            texts.add(text(in));
        }
        return List.copyOf(texts);
    }

    static void schema(DataOutputStream out, Schema schema) throws IOException {
        text(out, schema.id());
        text(out, schema.name());
        out.writeInt(schema.tables().size());
        for (var table : schema.tables().values()) {
            table(out, table);
        }
        out.writeInt(schema.views().size());
        for (var view : schema.views().values()) {
            text(out, view.id());
            text(out, view.name());
            text(out, view.definition());
            texts(out, view.reliesOn());
        }
        out.writeInt(schema.sequences().size());
        for (var sequence : schema.sequences().values()) {
            text(out, sequence.id());
            text(out, sequence.name());
            text(out, sequence.dataType());
            out.writeLong(sequence.start());
            out.writeLong(sequence.increment());
            out.writeBoolean(sequence.cycles());
        }
        out.writeInt(schema.synonyms().size());
        for (var synonym : schema.synonyms().values()) {
            text(out, synonym.id());
            text(out, synonym.name());
            text(out, synonym.targetSchema());
            text(out, synonym.targetName());
        }
    }

    static Schema schema(DataInputStream in) throws IOException {
        var schema = Schema.restored(text(in), text(in));
        var tables = in.readInt();
        for (var index = 0; index < tables; index++) {
            schema.keep(table(in));
        }
        var views = in.readInt();
        for (var index = 0; index < views; index++) {
            var view = new View(text(in), text(in), text(in), texts(in));
            schema.views().put(view.name(), view);
        }
        var sequences = in.readInt();
        for (var index = 0; index < sequences; index++) {
            var sequence = new Sequence(text(in), text(in), text(in), in.readLong(), in.readLong(), in.readBoolean());
            schema.sequences().put(sequence.name(), sequence);
        }
        var synonyms = in.readInt();
        for (var index = 0; index < synonyms; index++) {
            var synonym = new Synonym(text(in), text(in), text(in), text(in));
            schema.synonyms().put(synonym.name(), synonym);
        }
        return schema;
    }

    static void table(DataOutputStream out, Table table) throws IOException {
        text(out, table.id());
        text(out, table.name());
        out.writeInt(table.columns().size());
        for (var column : table.columns()) {
            text(out, column.name());
            text(out, column.kind().name());
            text(out, column.type());
            out.writeBoolean(column.mustHaveValue());
            text(out, column.defaultValue());
            out.writeBoolean(column.automaticNumbering());
        }
        out.writeInt(table.keys().size());
        for (var key : table.keys()) {
            text(out, key.id());
            text(out, key.name());
            text(out, key.type().name());
            texts(out, key.columns());
        }
        out.writeInt(table.constraints().size());
        for (var constraint : table.constraints()) {
            constraint(out, constraint);
        }
        out.writeInt(table.indexes().size());
        for (var index : table.indexes()) {
            text(out, index.id());
            text(out, index.name());
            texts(out, index.columns());
            out.writeBoolean(index.noSharedValues());
        }
    }

    static Table table(DataInputStream in) throws IOException {
        var id = text(in);
        var name = text(in);
        var columns = new ArrayList<Column>();
        var columnCount = in.readInt();
        for (var index = 0; index < columnCount; index++) {
            columns.add(new Column(text(in), Column.Kind.valueOf(text(in)), text(in), in.readBoolean(), text(in), in.readBoolean()));
        }
        var keys = new ArrayList<Key>();
        var keyCount = in.readInt();
        for (var index = 0; index < keyCount; index++) {
            keys.add(new Key(text(in), text(in), Key.Type.valueOf(text(in)), texts(in)));
        }
        var constraints = new ArrayList<Constraint>();
        var constraintCount = in.readInt();
        for (var index = 0; index < constraintCount; index++) {
            constraints.add(constraint(in));
        }
        var indexes = new ArrayList<Index>();
        var indexCount = in.readInt();
        for (var index = 0; index < indexCount; index++) {
            indexes.add(new Index(text(in), text(in), texts(in), in.readBoolean()));
        }
        return new Table(id, name, List.copyOf(columns), List.copyOf(keys), List.copyOf(constraints), List.copyOf(indexes));
    }

    static void constraint(DataOutputStream out, Constraint constraint) throws IOException {
        text(out, constraint.id());
        text(out, constraint.name());
        text(out, constraint.type().name());
        texts(out, constraint.columns());
        text(out, constraint.referencedSchema());
        text(out, constraint.referencedTable());
        texts(out, constraint.referencedColumns());
        text(out, constraint.removalRule() == null ? null : constraint.removalRule().name());
        text(out, constraint.check());
    }

    static Constraint constraint(DataInputStream in) throws IOException {
        var id = text(in);
        var name = text(in);
        var type = Constraint.Type.valueOf(text(in));
        var columns = texts(in);
        var referencedSchema = text(in);
        var referencedTable = text(in);
        var referencedColumns = texts(in);
        var removalRule = text(in);
        return new Constraint(id, name, type, columns, referencedSchema, referencedTable, referencedColumns,
                removalRule == null ? null : Constraint.RemovalRule.valueOf(removalRule), text(in));
    }

    static void rows(DataOutputStream out, List<Row> rows) throws IOException {
        out.writeInt(rows.size());
        for (var row : rows) {
            out.writeInt(row.values().size());
            for (var value : row.values()) {
                value(out, value);
            }
        }
    }

    static List<Row> rows(DataInputStream in) throws IOException {
        var count = in.readInt();
        var rows = new ArrayList<Row>();
        for (var index = 0; index < count; index++) {
            var width = in.readInt();
            var values = new ArrayList<Object>();
            for (var position = 0; position < width; position++) {
                values.add(value(in));
            }
            rows.add(new Row(values));
        }
        return List.copyOf(rows);
    }

    static void value(DataOutputStream out, Object value) throws IOException {
        switch (value) {
            case null -> out.writeChar(MISSING);
            case Long whole -> {
                out.writeChar(WHOLE);
                out.writeLong(whole);
            }
            case BigDecimal decimal -> tagged(out, DECIMAL, decimal.toString());
            case Double floating -> {
                out.writeChar(FLOATING);
                out.writeDouble(floating);
            }
            case String text -> tagged(out, TEXT, text);
            case byte[] bytes -> {
                out.writeChar(BINARY);
                out.writeInt(bytes.length);
                out.write(bytes);
            }
            case Boolean choice -> {
                out.writeChar(TRUE_FALSE);
                out.writeBoolean(choice);
            }
            case LocalDate date -> tagged(out, DATE, date.toString());
            case LocalTime time -> tagged(out, TIME, time.toString());
            case LocalDateTime timestamp -> tagged(out, TIMESTAMP, timestamp.toString());
            default -> throw new IOException("no stored form for a value of " + value.getClass().getName());
        }
    }

    static void tagged(DataOutputStream out, char tag, String text) throws IOException {
        out.writeChar(tag);
        text(out, text);
    }

    static Object value(DataInputStream in) throws IOException {
        var tag = in.readChar();
        return switch (tag) {
            case MISSING -> null;
            case WHOLE -> in.readLong();
            case DECIMAL -> new BigDecimal(text(in));
            case FLOATING -> in.readDouble();
            case TEXT -> text(in);
            case TRUE_FALSE -> in.readBoolean();
            case DATE -> LocalDate.parse(text(in));
            case TIME -> LocalTime.parse(text(in));
            case TIMESTAMP -> LocalDateTime.parse(text(in));
            case BINARY -> binary(in);
            default -> throw new IOException("unknown kind of stored value: " + tag);
        };
    }

    static byte[] binary(DataInputStream in) throws IOException {
        var length = in.readInt();
        if (length < 0) {
            throw new IOException("negative binary value length: " + length);
        }
        var bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }
}
