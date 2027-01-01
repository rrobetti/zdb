package airhacks.zdb.query.control;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAccessor;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Column.Kind;

/// The built-in functions a question can use. Each answers as Derby does.
public interface Functions {

    Set<String> TEXT = Set.of("UPPER", "UCASE", "LOWER", "LCASE", "TRIM", "LTRIM", "RTRIM", "SUBSTR", "CHAR", "VARCHAR");
    Set<String> WHOLE = Set.of("LENGTH", "LOCATE", "SIGN", "YEAR", "MONTH", "DAY", "HOUR", "MINUTE", "SECOND", "INTEGER",
            "INT", "BIGINT", "SMALLINT");
    Set<String> FLOATING = Set.of("SQRT", "FLOOR", "CEIL", "CEILING", "DOUBLE", "ACOS", "ASIN", "ATAN", "ATAN2", "COS", "SIN",
            "TAN", "COT", "COSH", "SINH", "TANH", "DEGREES", "RADIANS", "EXP", "LN", "LOG", "LOG10", "PI");
    Set<String> NAMES = Set.of("CURRENT_SCHEMA", "CURRENT_USER", "USER", "SESSION_USER");
    Set<String> AS_FIRST_ARGUMENT = Set.of("ABS", "ABSVAL", "MOD", "ROUND", "COALESCE", "VALUE", "NULLIF");
    Set<String> DATES = Set.of("DATE", "CURRENT_DATE");
    Set<String> TIMES = Set.of("TIME", "CURRENT_TIME");
    Set<String> TIMESTAMPS = Set.of("TIMESTAMP", "CURRENT_TIMESTAMP");
    Set<String> KEEP_MISSING = Set.of("COALESCE", "VALUE", "NULLIF");

    static void requireKnown(String name) {
        var known = Set.of(TEXT, WHOLE, FLOATING, NAMES, AS_FIRST_ARGUMENT, DATES, TIMES, TIMESTAMPS).stream()
                .anyMatch(names -> names.contains(name));
        if (!known) {
            throw Reason.NO_SUCH_FUNCTION.of(name);
        }
    }

    static void requireArity(String name, int count) {
        if ("ROUND".equals(name) && (count < 1 || count > 2)) {
            throw Reason.NO_SUCH_FUNCTION.of(name);
        }
    }

    /// The kind of value the function gives, or null when only the value tells.
    static Kind kind(String name, List<Optional<Kind>> arguments) {
        requireArity(name, arguments.size());
        if ("ROUND".equals(name)) {
            requireNumber(arguments.getFirst(), "DOUBLE");
            if (arguments.size() == 2) {
                requireNumber(arguments.get(1), "INTEGER");
            }
        }
        if (TEXT.contains(name) || NAMES.contains(name)) {
            return Kind.LIMITED_LENGTH_TEXT;
        }
        if (WHOLE.contains(name)) {
            return Kind.WHOLE_NUMBER;
        }
        if (FLOATING.contains(name)) {
            return Kind.FLOATING_POINT_NUMBER;
        }
        if (DATES.contains(name)) {
            return Kind.DATE;
        }
        if (TIMES.contains(name)) {
            return Kind.TIME;
        }
        if (TIMESTAMPS.contains(name)) {
            return Kind.TIMESTAMP;
        }
        return arguments.stream().flatMap(Optional::stream).findFirst().orElse(null);
    }

    static Object call(String name, List<Object> arguments) {
        requireArity(name, arguments.size());
        if (!KEEP_MISSING.contains(name) && arguments.stream().anyMatch(Objects::isNull)) {
            return null;
        }
        return switch (name) {
            case "UPPER", "UCASE" -> text(arguments, 0).toUpperCase(Locale.ROOT);
            case "LOWER", "LCASE" -> text(arguments, 0).toLowerCase(Locale.ROOT);
            case "LENGTH" -> (long) text(arguments, 0).length();
            case "TRIM" -> trim(text(arguments, 0), text(arguments, 1), text(arguments, 2));
            case "LTRIM" -> text(arguments, 0).stripLeading();
            case "RTRIM" -> text(arguments, 0).stripTrailing();
            case "SUBSTR" -> part(arguments);
            case "LOCATE" -> locate(arguments);
            case "ABS", "ABSVAL" -> absolute(number(arguments, 0));
            case "ROUND" -> round(arguments);
            case "MOD" -> Calculation.arithmetic("%", number(arguments, 0), number(arguments, 1));
            case "SQRT" -> Math.sqrt(floating(arguments, 0));
            case "ACOS" -> Math.acos(floating(arguments, 0));
            case "ASIN" -> Math.asin(floating(arguments, 0));
            case "ATAN" -> Math.atan(floating(arguments, 0));
            case "ATAN2" -> Math.atan2(floating(arguments, 0), floating(arguments, 1));
            case "COS" -> Math.cos(floating(arguments, 0));
            case "SIN" -> Math.sin(floating(arguments, 0));
            case "TAN" -> Math.tan(floating(arguments, 0));
            case "COT" -> 1 / Math.tan(floating(arguments, 0));
            case "COSH" -> Math.cosh(floating(arguments, 0));
            case "SINH" -> Math.sinh(floating(arguments, 0));
            case "TANH" -> Math.tanh(floating(arguments, 0));
            case "DEGREES" -> Math.toDegrees(floating(arguments, 0));
            case "RADIANS" -> Math.toRadians(floating(arguments, 0));
            case "EXP" -> Math.exp(floating(arguments, 0));
            case "LN", "LOG" -> Math.log(floating(arguments, 0));
            case "LOG10" -> Math.log10(floating(arguments, 0));
            case "PI" -> Math.PI;
            case "CURRENT_SCHEMA", "CURRENT_USER", "USER", "SESSION_USER" -> "APP";
            case "FLOOR" -> Math.floor(number(arguments, 0).doubleValue());
            case "CEIL", "CEILING" -> Math.ceil(number(arguments, 0).doubleValue());
            case "SIGN" -> (long) ValueOrder.decimal(number(arguments, 0)).signum();
            case "COALESCE", "VALUE" -> arguments.stream().filter(Objects::nonNull).findFirst().orElse(null);
            case "NULLIF" -> nullIf(arguments.get(0), arguments.get(1));
            case "YEAR" -> part(arguments, "DATE", ChronoField.YEAR);
            case "MONTH" -> part(arguments, "DATE", ChronoField.MONTH_OF_YEAR);
            case "DAY" -> part(arguments, "DATE", ChronoField.DAY_OF_MONTH);
            case "HOUR" -> part(arguments, "TIME", ChronoField.HOUR_OF_DAY);
            case "MINUTE" -> part(arguments, "TIME", ChronoField.MINUTE_OF_HOUR);
            case "SECOND" -> part(arguments, "TIME", ChronoField.SECOND_OF_MINUTE);
            case "DATE", "TIME", "TIMESTAMP", "INTEGER", "BIGINT", "SMALLINT", "DOUBLE" -> Conversion.convert(arguments.get(0), name);
            case "INT" -> Conversion.convert(arguments.get(0), "INTEGER");
            case "CHAR", "VARCHAR" -> Conversion.text(arguments.get(0));
            case "CURRENT_DATE" -> LocalDate.now();
            case "CURRENT_TIME" -> LocalTime.now().truncatedTo(ChronoUnit.SECONDS);
            case "CURRENT_TIMESTAMP" -> LocalDateTime.now();
            default -> throw Reason.NO_SUCH_FUNCTION.of(name);
        };
    }

    static String text(List<Object> arguments, int position) {
        return Conversion.text(arguments.get(position));
    }

    static Number number(List<Object> arguments, int position) {
        if (arguments.get(position) instanceof Number number) {
            return number;
        }
        throw Reason.NOT_CONVERTIBLE.of(ValueOrder.typeName(arguments.get(position)), "DOUBLE");
    }

    static double floating(List<Object> arguments, int position) {
        return number(arguments, position).doubleValue();
    }

    static void requireNumber(Optional<Kind> kind, String target) {
        kind.ifPresent(actual -> {
            if (!Calculation.isNumber(actual)) {
                throw Reason.NOT_CONVERTIBLE.of(Calculation.typeName(actual), target);
            }
        });
    }

    /// Rounds to the requested decimal place, with ties away from zero and the input's numeric kind retained.
    static Object round(List<Object> arguments) {
        var value = number(arguments, 0);
        var precision = arguments.size() == 1 ? 0 : precision(arguments.get(1));
        if (value instanceof Double floating) {
            if (!Double.isFinite(floating)) {
                return floating;
            }
            if (precision < -309) {
                return Math.copySign(0.0, floating);
            }
            if (precision > Calculation.MAX_DECIMAL_DIGITS) {
                return floating;
            }
            try {
                return ValueOrder.decimal(floating).setScale(precision, RoundingMode.HALF_UP).doubleValue();
            } catch (ArithmeticException _) {
                throw Reason.OUT_OF_RANGE.of("DOUBLE");
            }
        }
        if (value instanceof Long whole) {
            if (precision >= 0) {
                return whole;
            }
            if (precision < -Calculation.WHOLE_NUMBER_DIGITS - 9) {
                return 0L;
            }
            try {
                return BigDecimal.valueOf(whole).setScale(precision, RoundingMode.HALF_UP).longValueExact();
            } catch (ArithmeticException _) {
                throw Reason.OUT_OF_RANGE.of("BIGINT");
            }
        }

        var decimal = (BigDecimal) value;
        if (precision > Calculation.MAX_DECIMAL_DIGITS) {
            throw Reason.OUT_OF_RANGE.of("DECIMAL");
        }
        try {
            var rounded = decimal.setScale(precision, RoundingMode.HALF_UP);
            if (precision < 0 && rounded.scale() < 0
                    && (long) rounded.precision() - rounded.scale() <= Calculation.MAX_DECIMAL_DIGITS) {
                return rounded.setScale(0);
            }
            return rounded;
        } catch (ArithmeticException _) {
            throw Reason.OUT_OF_RANGE.of("DECIMAL");
        }
    }

    static int precision(Object value) {
        if (!(value instanceof Number number)) {
            throw Reason.NOT_CONVERTIBLE.of(ValueOrder.typeName(value), "INTEGER");
        }
        try {
            if (number instanceof Double floating && !Double.isFinite(floating)) {
                throw new ArithmeticException();
            }
            return ValueOrder.decimal(number).intValueExact();
        } catch (ArithmeticException _) {
            throw Reason.OUT_OF_RANGE.of("INTEGER");
        }
    }

    static Object absolute(Number number) {
        return switch (number) {
            case Long whole -> Math.abs(whole);
            case BigDecimal decimal -> decimal.abs();
            default -> Math.abs(number.doubleValue());
        };
    }

    static Object nullIf(Object value, Object other) {
        if (value == null || other == null) {
            return value;
        }
        return ValueOrder.compare(value, other) == 0 ? null : value;
    }

    static String trim(String side, String character, String text) {
        var pattern = Pattern.quote(character);
        var leading = "TRAILING".equals(side) ? text : text.replaceFirst("^(" + pattern + ")+", "");
        return "LEADING".equals(side) ? leading : leading.replaceFirst("(" + pattern + ")+$", "");
    }

    /// The part of a text from a start that counts from 1, as long as stated or to the end.
    static String part(List<Object> arguments) {
        var text = text(arguments, 0);
        var start = number(arguments, 1).intValue();
        var length = arguments.size() > 2 ? number(arguments, 2).intValue() : text.length() - start + 1;
        if (start < 1 || start > text.length() + 1 || length < 0 || start + length - 1 > text.length()) {
            throw Reason.SUBSTRING_OUT_OF_RANGE.of();
        }
        return text.substring(start - 1, start - 1 + length);
    }

    static long locate(List<Object> arguments) {
        var from = arguments.size() > 2 ? number(arguments, 2).intValue() - 1 : 0;
        return text(arguments, 1).indexOf(text(arguments, 0), Math.max(from, 0)) + 1;
    }

    static long part(List<Object> arguments, String type, ChronoField field) {
        var value = arguments.get(0);
        var moment = value instanceof TemporalAccessor temporal && temporal.isSupported(field) ? temporal
                : (TemporalAccessor) Conversion.convert(value, value instanceof String text && text.strip().length() > 10 ? "TIMESTAMP" : type);
        return moment.getLong(field);
    }
}
