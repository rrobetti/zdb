package airhacks.zdb.query.control;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.Temporal;
import java.util.List;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Column.Kind;

/// Compares two values as Derby does, and tells which values count as the same in a group, a key or a set.
public interface ValueOrder {

    static int compare(Object left, Object right) {
        if (left instanceof Number first && right instanceof Number second) {
            return compareNumbers(first, second);
        }
        if (left instanceof String first && right instanceof String second) {
            return first.stripTrailing().compareTo(second.stripTrailing());
        }
        if (left instanceof Boolean first && right instanceof Boolean second) {
            return first.compareTo(second);
        }
        if (left instanceof Temporal && right instanceof String text) {
            return compare(left, Conversion.temporal(left, text));
        }
        if (left instanceof String text && right instanceof Temporal) {
            return compare(Conversion.temporal(right, text), right);
        }
        if (left.getClass() == right.getClass() && left instanceof Comparable<?>) {
            return compareSame(left, right);
        }
        throw Reason.NOT_COMPARABLE.of(typeName(left), typeName(right));
    }

    @SuppressWarnings("unchecked")
    static int compareSame(Object left, Object right) {
        return ((Comparable<Object>) left).compareTo(right);
    }

    static int compareNumbers(Number left, Number right) {
        if (left instanceof Double || right instanceof Double) {
            return Double.compare(left.doubleValue(), right.doubleValue());
        }
        return decimal(left).compareTo(decimal(right));
    }

    static BigDecimal decimal(Number number) {
        return switch (number) {
            case BigDecimal decimal -> decimal;
            case Double floating -> BigDecimal.valueOf(floating);
            default -> BigDecimal.valueOf(number.longValue());
        };
    }

    /// Two values with the same identity count as one: in a group, among distinct rows and in a combination.
    static Object identity(Object value) {
        return switch (value) {
            case byte[] _ -> throw Reason.NOT_COMPARABLE.of("BLOB", "BLOB");
            case String text -> text.stripTrailing();
            case Double floating when floating.isNaN() || floating.isInfinite() -> floating;
            case Number number -> decimal(number).stripTrailingZeros();
            case null, default -> value;
        };
    }

    static List<Object> identity(List<Object> row) {
        return row.stream().map(ValueOrder::identity).toList();
    }

    static Kind kind(Object value) {
        return switch (value) {
            case Long _ -> Kind.WHOLE_NUMBER;
            case BigDecimal _ -> Kind.DECIMAL_NUMBER;
            case Double _ -> Kind.FLOATING_POINT_NUMBER;
            case String _ -> Kind.LIMITED_LENGTH_TEXT;
            case Boolean _ -> Kind.TRUE_FALSE;
            case LocalDate _ -> Kind.DATE;
            case LocalTime _ -> Kind.TIME;
            case LocalDateTime _ -> Kind.TIMESTAMP;
            case byte[] _ -> Kind.LARGE_BINARY;
            case null, default -> null;
        };
    }

    static String typeName(Object value) {
        return switch (value) {
            case Long _ -> "INTEGER";
            case BigDecimal _ -> "DECIMAL";
            case Double _ -> "DOUBLE";
            case String _ -> "CHAR";
            case Boolean _ -> "BOOLEAN";
            case LocalDate _ -> "DATE";
            case LocalTime _ -> "TIME";
            case LocalDateTime _ -> "TIMESTAMP";
            case byte[] _ -> "BLOB";
            case null, default -> "NULL";
        };
    }
}
