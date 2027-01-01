package airhacks.zdb.rows.entity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import airhacks.zdb.schema.control.Rejection.Reason;

/// One entry of a table: a value per column, in the order of the columns. A column without a value holds `null`.
public record Row(List<Object> values) {

    public Row {
        values = Collections.unmodifiableList(new ArrayList<>(values));
    }

    public static Row of(Object... values) {
        return new Row(Arrays.asList(values));
    }

    public Object value(int position) {
        return this.values.get(position);
    }

    public Row with(int position, Object value) {
        var changed = new ArrayList<>(this.values);
        changed.set(position, value);
        return new Row(changed);
    }

    /// The values a key, an index or a foreign key compares. A row that lacks one of them shares its key with no row.
    public Optional<List<Object>> key(List<Integer> positions) {
        var key = new Object[positions.size()];
        var missing = false;
        for (var index = 0; index < key.length; index++) {
            var value = this.values.get(positions.get(index));
            if (value instanceof byte[]) {
                throw Reason.NOT_IMPLEMENTED.of("BLOB values in keys or unique indexes");
            }
            if (value == null) {
                missing = true;
            }
            key[index] = value;
        }
        if (missing) {
            return Optional.empty();
        }
        return Optional.of(List.of(key));
    }
}
