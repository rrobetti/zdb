package airhacks.zdb.jdbc.control;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import javax.sql.rowset.serial.SerialBlob;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import airhacks.zdb.schema.entity.Column.Kind;

/// Brings a value of the application to one that a statement takes, and a value of a row to the type the application asks for.
public interface Conversion {

    /// A statement takes whole numbers, decimal numbers, floating-point numbers, texts, choices, and dates and times without a zone.
    static Object given(Object value) {
        return switch (value) {
            case byte[] bytes -> bytes.clone();
            case Integer whole -> whole.longValue();
            case Short whole -> whole.longValue();
            case Byte whole -> whole.longValue();
            case BigInteger whole -> new BigDecimal(whole);
            case Float floating -> Double.valueOf(floating.toString());
            case Character character -> character.toString();
            case Date date -> date.toLocalDate();
            case Time time -> time.toLocalTime();
            case Timestamp timestamp -> timestamp.toLocalDateTime();
            case null, default -> value;
        };
    }

    /// Dates and times leave a row in the types of the platform.
    static Object shown(Object value) throws SQLException {
        return switch (value) {
            case byte[] bytes -> new SerialBlob(bytes);
            case LocalDate date -> Date.valueOf(date);
            case LocalTime time -> Time.valueOf(time);
            case LocalDateTime timestamp -> Timestamp.valueOf(timestamp);
            case null, default -> value;
        };
    }

    static String text(Object value) throws SQLException {
        return switch (value) {
            case null -> null;
            case byte[] _ -> throw notConvertible("VARCHAR", value);
            case BigDecimal decimal -> decimal.toPlainString();
            default -> String.valueOf(shown(value));
        };
    }

    static byte[] bytes(Object value) throws SQLException {
        return switch (value) {
            case null -> null;
            case byte[] bytes -> bytes.clone();
            default -> throw notConvertible("BLOB", value);
        };
    }

    /// As the platform states, a missing value reads as zero.
    static BigDecimal number(Object value) throws SQLException {
        return switch (value) {
            case null -> BigDecimal.ZERO;
            case BigDecimal decimal -> decimal;
            case Double floating -> BigDecimal.valueOf(floating);
            case Number whole -> BigDecimal.valueOf(whole.longValue());
            case Boolean choice -> choice ? BigDecimal.ONE : BigDecimal.ZERO;
            case String text -> parsed(text);
            default -> throw notConvertible("DECIMAL", value);
        };
    }

    static BigDecimal parsed(String text) throws SQLException {
        try {
            return new BigDecimal(text.strip());
        } catch (NumberFormatException _) {
            throw notConvertible("DECIMAL", text);
        }
    }

    static boolean choice(Object value) throws SQLException {
        return switch (value) {
            case null -> false;
            case Boolean choice -> choice;
            case String text -> Boolean.parseBoolean(text.strip()) || "1".equals(text.strip());
            default -> number(value).signum() != 0;
        };
    }

    static Date date(Object value) throws SQLException {
        return switch (value) {
            case null -> null;
            case LocalDate date -> Date.valueOf(date);
            case LocalDateTime timestamp -> Date.valueOf(timestamp.toLocalDate());
            default -> throw notConvertible("DATE", value);
        };
    }

    static Time time(Object value) throws SQLException {
        return switch (value) {
            case null -> null;
            case LocalTime time -> Time.valueOf(time);
            case LocalDateTime timestamp -> Time.valueOf(timestamp.toLocalTime());
            default -> throw notConvertible("TIME", value);
        };
    }

    static Timestamp timestamp(Object value) throws SQLException {
        return switch (value) {
            case null -> null;
            case LocalDateTime timestamp -> Timestamp.valueOf(timestamp);
            case LocalDate date -> Timestamp.valueOf(date.atStartOfDay());
            default -> throw notConvertible("TIMESTAMP", value);
        };
    }

    /// A value that already has the asked type stays as it is, so a date leaves a row as a date without a zone on request.
    static <T> T as(Object value, Class<T> type) throws SQLException {
        if (value instanceof byte[] bytes && type == byte[].class) {
            return type.cast(bytes.clone());
        }
        if (value instanceof byte[] bytes && (type == java.sql.Blob.class || type == Object.class)) {
            return type.cast(new SerialBlob(bytes));
        }
        if (value == null || type.isInstance(value)) {
            return type.cast(value);
        }
        return type.cast(converted(value, type));
    }

    static Object converted(Object value, Class<?> type) throws SQLException {
        return switch (type.getSimpleName()) {
            case "String" -> text(value);
            case "Integer" -> number(value).intValue();
            case "Long" -> number(value).longValue();
            case "Short" -> number(value).shortValue();
            case "Double" -> number(value).doubleValue();
            case "Float" -> number(value).floatValue();
            case "BigDecimal" -> number(value);
            case "Boolean" -> choice(value);
            case "Date" -> date(value);
            case "Time" -> time(value);
            case "Timestamp" -> timestamp(value);
            default -> throw notConvertible(type.getSimpleName(), value);
        };
    }

    static SQLException notConvertible(String asked, Object value) {
        return Failure.NOT_CONVERTIBLE.of(asked, value.getClass().getSimpleName());
    }

    /// The type of the platform for a kind of value; a column whose kind nothing fixes reads as text.
    static int typeOf(Kind kind) {
        return switch (kind) {
            case null -> Types.VARCHAR;
            case WHOLE_NUMBER -> Types.BIGINT;
            case DECIMAL_NUMBER -> Types.DECIMAL;
            case FLOATING_POINT_NUMBER -> Types.DOUBLE;
            case FIXED_LENGTH_TEXT -> Types.CHAR;
            case LIMITED_LENGTH_TEXT -> Types.VARCHAR;
            case DATE -> Types.DATE;
            case TIME -> Types.TIME;
            case TIMESTAMP -> Types.TIMESTAMP;
            case TRUE_FALSE -> Types.BOOLEAN;
            case LARGE_TEXT -> Types.CLOB;
            case LARGE_BINARY -> Types.BLOB;
        };
    }

    static String typeNameOf(Kind kind) {
        return java.sql.JDBCType.valueOf(typeOf(kind)).getName();
    }
}
