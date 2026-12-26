package airhacks.zdb.recovery.control;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.entity.Schema;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// What one confirmed unit of work leaves behind: the definitions when it changed them,
/// the rows of every table it changed, and the automatic numbers given so far.
/// The whole confirmed state of a database is a change too: the one that leads to it from an empty database.
public record Change(Optional<Defined> defined, Map<String, List<Row>> rows, Map<String, Long> numbers) {

    /// The definitions of the application; the built-in schema is not stored, every start builds it anew.
    public record Defined(List<Schema> schemas, long generatedNames) {

        static Defined of(Definitions definitions) {
            var schemas = definitions.schemas().stream().filter(schema -> !Definitions.BUILT_IN_SCHEMA.equals(schema.name()))
                    .toList();
            return new Defined(schemas, definitions.generatedNames());
        }

        Set<String> tableIds() {
            return this.schemas.stream().flatMap(schema -> schema.tables().values().stream()).map(table -> table.id())
                    .collect(Collectors.toSet());
        }
    }

    static Change nothing() {
        return new Change(Optional.empty(), Map.of(), Map.of());
    }

    /// The unfinished changes of the unit of work.
    static Change of(UnitOfWork unit, Definitions definitions, StoredRows storedRows) {
        var defined = definitions.isChangedBy(unit) ? Optional.of(Defined.of(definitions)) : Optional.<Defined>empty();
        return new Change(defined, storedRows.changedBy(unit), storedRows.lastNumbers());
    }

    /// The whole confirmed state, without the rows of tables that no longer exist.
    static Change whole(Definitions definitions, StoredRows storedRows) {
        var defined = Defined.of(definitions.seenBy(null));
        var existing = defined.tableIds();
        var rows = storedRows.confirmed().entrySet().stream().filter(entry -> existing.contains(entry.getKey()))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return new Change(Optional.of(defined), rows, storedRows.lastNumbers());
    }

    boolean isEmpty() {
        return this.defined.isEmpty() && this.rows.isEmpty();
    }

    /// The state after this change and then the later one.
    Change then(Change later) {
        var rows = new HashMap<>(this.rows);
        rows.putAll(later.rows);
        return new Change(later.defined.or(() -> this.defined), rows, later.numbers.isEmpty() ? this.numbers : later.numbers);
    }

    void restoreInto(Definitions definitions, StoredRows storedRows) {
        this.defined.ifPresent(defined -> definitions.restore(defined.schemas(), defined.generatedNames()));
        var existing = this.defined.map(Defined::tableIds).orElseGet(() -> definitions.schemas().stream()
                .flatMap(schema -> schema.tables().values().stream()).map(table -> table.id()).collect(Collectors.toSet()));
        var surviving = this.rows.entrySet().stream().filter(entry -> existing.contains(entry.getKey()))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        storedRows.restore(surviving, this.numbers);
    }

    byte[] encoded() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeBoolean(this.defined.isPresent());
            if (this.defined.isPresent()) {
                encode(out, this.defined.get());
            }
            out.writeInt(this.rows.size());
            for (var table : this.rows.entrySet()) {
                Encoding.text(out, table.getKey());
                Encoding.rows(out, table.getValue());
            }
            out.writeInt(this.numbers.size());
            for (var number : this.numbers.entrySet()) {
                Encoding.text(out, number.getKey());
                out.writeLong(number.getValue());
            }
        }
        return bytes.toByteArray();
    }

    static void encode(DataOutputStream out, Defined defined) throws IOException {
        out.writeLong(defined.generatedNames());
        out.writeInt(defined.schemas().size());
        for (var schema : defined.schemas()) {
            Encoding.schema(out, schema);
        }
    }

    static Change decoded(byte[] payload) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            var defined = in.readBoolean() ? Optional.of(defined(in)) : Optional.<Defined>empty();
            var rows = new HashMap<String, List<Row>>();
            var tables = in.readInt();
            for (var index = 0; index < tables; index++) {
                rows.put(Encoding.text(in), Encoding.rows(in));
            }
            var numbers = new HashMap<String, Long>();
            var count = in.readInt();
            for (var index = 0; index < count; index++) {
                numbers.put(Encoding.text(in), in.readLong());
            }
            return new Change(defined, rows, numbers);
        }
    }

    static Defined defined(DataInputStream in) throws IOException {
        var generatedNames = in.readLong();
        var count = in.readInt();
        var schemas = new ArrayList<Schema>();
        for (var index = 0; index < count; index++) {
            schemas.add(Encoding.schema(in));
        }
        return new Defined(schemas, generatedNames);
    }
}
