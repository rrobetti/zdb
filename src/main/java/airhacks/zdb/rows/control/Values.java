package airhacks.zdb.rows.control;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.function.Function;
import java.util.regex.Pattern;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Column;

/// Brings a given value in line with the kind of value of its column, as Derby does, or rejects it.
public interface Values {

    Pattern SIZES = Pattern.compile("\\((\\d+)(?:\\s*,\\s*(\\d+))?");
    int DEFAULT_PRECISION = 5;
    int UNLIMITED = Integer.MAX_VALUE;
    char BLANK = ' ';

    static Object conform(Column column, Object value) {
        if (value == null) {
            return null;
        }
        return switch (column.kind()) {
            case WHOLE_NUMBER -> whole(column, number(column, value));
            case DECIMAL_NUMBER -> decimal(column, number(column, value));
            case FLOATING_POINT_NUMBER -> number(column, value).doubleValue();
            case FIXED_LENGTH_TEXT -> fixedLength(column, text(column, value));
            case LIMITED_LENGTH_TEXT -> limitedLength(column, text(column, value));
            case LARGE_TEXT -> text(column, value);
            case DATE -> value instanceof LocalDate ? value : parsed(text(column, value), LocalDate::parse);
            case TIME -> value instanceof LocalTime ? value : parsed(text(column, value), LocalTime::parse);
            case TIMESTAMP -> value instanceof LocalDateTime ? value
                    : parsed(text(column, value).strip().replace(BLANK, 'T'), LocalDateTime::parse);
            case TRUE_FALSE -> trueFalse(column, value);
            case LARGE_BINARY -> binary(column, value);
        };
    }

    static byte[] binary(Column column, Object value) {
        if (!(value instanceof byte[] bytes)) {
            throw incompatible(column, value);
        }
        var length = size(column, 1, UNLIMITED);
        if (bytes.length > length) {
            throw Reason.TRUNCATION.of(column.typeName(), "binary value", length);
        }
        return bytes.clone();
    }

    static BigDecimal number(Column column, Object value) {
        return switch (value) {
            case Long whole -> BigDecimal.valueOf(whole);
            case BigDecimal decimal -> decimal;
            case Double floating -> BigDecimal.valueOf(floating);
            default -> throw incompatible(column, value);
        };
    }

    static String text(Column column, Object value) {
        if (value instanceof String text) {
            return text;
        }
        throw incompatible(column, value);
    }

    static Boolean trueFalse(Column column, Object value) {
        if (value instanceof Boolean choice) {
            return choice;
        }
        throw incompatible(column, value);
    }

    static RuntimeException incompatible(Column column, Object value) {
        var given = switch (value) {
            case Long _ -> "INTEGER";
            case BigDecimal _ -> "DECIMAL";
            case Boolean _ -> "BOOLEAN";
            case Double _ -> "DOUBLE";
            case LocalDate _ -> "DATE";
            case LocalTime _ -> "TIME";
            case LocalDateTime _ -> "TIMESTAMP";
            default -> "CHAR";
        };
        return Reason.INCOMPATIBLE_TYPES.of(column.typeName(), given);
    }

    /// Derby drops the fraction of a number that goes into a whole-number column.
    static Long whole(Column column, BigDecimal number) {
        var truncated = number.setScale(0, RoundingMode.DOWN);
        var limit = switch (column.typeName()) {
            case "SMALLINT" -> BigDecimal.valueOf(Short.MAX_VALUE);
            case "BIGINT" -> BigDecimal.valueOf(Long.MAX_VALUE);
            default -> BigDecimal.valueOf(Integer.MAX_VALUE);
        };
        if (truncated.compareTo(limit) > 0 || truncated.compareTo(limit.negate().subtract(BigDecimal.ONE)) < 0) {
            throw Reason.OUT_OF_RANGE.of(column.typeName());
        }
        return truncated.longValueExact();
    }

    static BigDecimal decimal(Column column, BigDecimal number) {
        var precision = size(column, 1, DEFAULT_PRECISION);
        var scale = size(column, 2, 0);
        var scaled = number.setScale(scale, RoundingMode.DOWN);
        if (scaled.precision() - scaled.scale() > precision - scale) {
            throw Reason.OUT_OF_RANGE.of("DECIMAL/NUMERIC(%d,%d)".formatted(precision, scale));
        }
        return scaled;
    }

    static String fixedLength(Column column, String text) {
        var length = size(column, 1, 1);
        var fitted = fitted(column, text, length);
        return fitted + String.valueOf(BLANK).repeat(length - fitted.length());
    }

    static String limitedLength(Column column, String text) {
        return fitted(column, text, size(column, 1, UNLIMITED));
    }

    /// Derby cuts blanks that do not fit and rejects anything else that does not fit.
    static String fitted(Column column, String text, int length) {
        if (text.length() <= length) {
            return text;
        }
        if (!text.substring(length).isBlank()) {
            throw Reason.TRUNCATION.of(column.typeName(), text, length);
        }
        return text.substring(0, length);
    }

    static Object parsed(String text, Function<String, Object> parser) {
        try {
            return parser.apply(text.strip());
        } catch (DateTimeParseException _) {
            throw Reason.INVALID_DATE_TIME.of();
        }
    }

    static int size(Column column, int group, int otherwise) {
        var matcher = SIZES.matcher(column.type());
        return matcher.find() && matcher.group(group) != null ? Integer.parseInt(matcher.group(group)) : otherwise;
    }
}
