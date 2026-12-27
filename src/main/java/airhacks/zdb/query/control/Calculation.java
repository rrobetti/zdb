package airhacks.zdb.query.control;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import airhacks.zdb.query.control.Expression.And;
import airhacks.zdb.query.control.Expression.Arithmetic;
import airhacks.zdb.query.control.Expression.Between;
import airhacks.zdb.query.control.Expression.Call;
import airhacks.zdb.query.control.Expression.Case;
import airhacks.zdb.query.control.Expression.Cast;
import airhacks.zdb.query.control.Expression.Column;
import airhacks.zdb.query.control.Expression.Comparison;
import airhacks.zdb.query.control.Expression.Exists;
import airhacks.zdb.query.control.Expression.InList;
import airhacks.zdb.query.control.Expression.InQuestion;
import airhacks.zdb.query.control.Expression.IsNull;
import airhacks.zdb.query.control.Expression.Like;
import airhacks.zdb.query.control.Expression.Literal;
import airhacks.zdb.query.control.Expression.Negation;
import airhacks.zdb.query.control.Expression.Not;
import airhacks.zdb.query.control.Expression.Or;
import airhacks.zdb.query.control.Expression.Parameter;
import airhacks.zdb.query.control.Expression.RowNumber;
import airhacks.zdb.query.control.Expression.Scalar;
import airhacks.zdb.query.control.Expression.Star;
import airhacks.zdb.query.control.Expression.Total;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Column.Kind;

/// Computes a value or a condition for a row, and tells beforehand what kind of value it gives.
/// A missing value makes a condition neither true nor false, as in Derby.
public class Calculation {

    static final int MAX_DECIMAL_DIGITS = 31;
    static final int WHOLE_NUMBER_DIGITS = 10;
    static final int MIN_AVERAGE_SCALE = 4;

    Answering answering;
    List<Object> parameters;

    Calculation(Answering answering, List<Object> parameters) {
        this.answering = answering;
        this.parameters = parameters;
    }

    public List<Object> parameters() {
        return this.parameters;
    }

    /// Checks the value against the scope and gives its kind; null when only a row can tell.
    public Kind kind(Expression expression, Scope scope) {
        return switch (expression) {
            case Literal(var value) -> ValueOrder.kind(value);
            case Column column -> scope.resolve(column).field().kind();
            case Parameter _ -> null;
            case Negation(var operand) -> kind(operand, scope);
            case Arithmetic arithmetic -> arithmeticKind(arithmetic, scope);
            case Comparison comparison -> comparisonKind(comparison, scope);
            case InQuestion question -> membershipKind(question, scope);
            case Exists(var question) -> existenceKind(question, scope);
            case Scalar(var question) -> single(this.answering.header(question, scope)).kind();
            case Call(var name, var arguments) -> callKind(name, arguments, scope);
            case Total total -> totalKind(total, scope);
            case Cast(var operand, var type) -> castKind(operand, type, scope);
            case Case(var whens, var otherwise) -> caseKind(whens, otherwise, scope);
            case RowNumber _ -> Kind.WHOLE_NUMBER;
            case Star _ -> throw Reason.SYNTAX.of("Encountered \"*\"");
            default -> conditionKind(expression, scope);
        };
    }

    Kind conditionKind(Expression condition, Scope scope) {
        Expressions.children(condition).forEach(part -> kind(part, scope));
        return Kind.TRUE_FALSE;
    }

    Kind arithmeticKind(Arithmetic arithmetic, Scope scope) {
        var left = kind(arithmetic.left(), scope);
        var right = kind(arithmetic.right(), scope);
        if ("||".equals(arithmetic.operator())) {
            return Kind.LIMITED_LENGTH_TEXT;
        }
        if (!isNumberOrOpen(left) || !isNumberOrOpen(right)) {
            throw Reason.OPERATOR_NOT_SUPPORTED.of(arithmetic.operator(), typeName(left), typeName(right));
        }
        if (left == Kind.FLOATING_POINT_NUMBER || right == Kind.FLOATING_POINT_NUMBER) {
            return Kind.FLOATING_POINT_NUMBER;
        }
        if (left == Kind.DECIMAL_NUMBER || right == Kind.DECIMAL_NUMBER) {
            return Kind.DECIMAL_NUMBER;
        }
        return left == null ? right : left;
    }

    Kind comparisonKind(Comparison comparison, Scope scope) {
        var left = kind(comparison.left(), scope);
        var right = kind(comparison.right(), scope);
        if (!comparable(left, right)) {
            throw Reason.NOT_COMPARABLE.of(typeName(left), typeName(right));
        }
        return Kind.TRUE_FALSE;
    }

    Kind membershipKind(InQuestion membership, Scope scope) {
        kind(membership.operand(), scope);
        single(this.answering.header(membership.question(), scope));
        return Kind.TRUE_FALSE;
    }

    Kind existenceKind(Question question, Scope scope) {
        this.answering.header(question, scope);
        return Kind.TRUE_FALSE;
    }

    static Scope.Field single(List<Scope.Field> fields) {
        if (fields.size() != 1) {
            throw Reason.MORE_THAN_ONE_COLUMN.of();
        }
        return fields.getFirst();
    }

    Kind callKind(String name, List<Expression> arguments, Scope scope) {
        Functions.requireKnown(name);
        Functions.requireArity(name, arguments.size());
        return Functions.kind(name, arguments.stream().map(argument -> Optional.ofNullable(kind(argument, scope))).toList());
    }

    Kind totalKind(Total total, Scope scope) {
        if (total.argument() == null) {
            return Kind.WHOLE_NUMBER;
        }
        if (Expressions.containsTotal(total.argument())) {
            throw Reason.TOTAL_NOT_ALLOWED.of();
        }
        var kind = kind(total.argument(), scope);
        return "COUNT".equals(total.name()) ? Kind.WHOLE_NUMBER : kind;
    }

    Kind castKind(Expression operand, String type, Scope scope) {
        kind(operand, scope);
        return Conversion.kind(type);
    }

    Kind caseKind(List<Expression.When> whens, Expression otherwise, Scope scope) {
        whens.forEach(when -> kind(when.condition(), scope));
        var kinds = new ArrayList<Kind>();
        whens.forEach(when -> kinds.add(kind(when.result(), scope)));
        kinds.add(kind(otherwise, scope));
        return kinds.stream().filter(Objects::nonNull).findFirst().orElse(null);
    }

    static boolean isNumberOrOpen(Kind kind) {
        return kind == null || isNumber(kind);
    }

    static boolean isNumber(Kind kind) {
        return kind == Kind.WHOLE_NUMBER || kind == Kind.DECIMAL_NUMBER || kind == Kind.FLOATING_POINT_NUMBER;
    }

    static boolean isText(Kind kind) {
        return kind == Kind.FIXED_LENGTH_TEXT || kind == Kind.LIMITED_LENGTH_TEXT || kind == Kind.LARGE_TEXT;
    }

    static boolean isMoment(Kind kind) {
        return kind == Kind.DATE || kind == Kind.TIME || kind == Kind.TIMESTAMP;
    }

    /// Derby compares a number only with a number, and a date or time also with a text that holds one.
    static boolean comparable(Kind left, Kind right) {
        if (left == Kind.LARGE_BINARY || right == Kind.LARGE_BINARY) {
            return false;
        }
        if (left == null || right == null || left == right) {
            return true;
        }
        if (isNumber(left) || isNumber(right)) {
            return isNumber(left) && isNumber(right);
        }
        if (isText(left) || isText(right)) {
            return (isText(left) || isMoment(left)) && (isText(right) || isMoment(right));
        }
        return false;
    }

    static String typeName(Kind kind) {
        return switch (kind) {
            case WHOLE_NUMBER -> "INTEGER";
            case DECIMAL_NUMBER -> "DECIMAL";
            case FLOATING_POINT_NUMBER -> "DOUBLE";
            case FIXED_LENGTH_TEXT -> "CHAR";
            case LIMITED_LENGTH_TEXT -> "VARCHAR";
            case LARGE_TEXT -> "CLOB";
            case LARGE_BINARY -> "BLOB";
            case TRUE_FALSE -> "BOOLEAN";
            case DATE -> "DATE";
            case TIME -> "TIME";
            case TIMESTAMP -> "TIMESTAMP";
            case null -> "NULL";
        };
    }

    public boolean holds(Expression condition, Scope scope) {
        return condition == null || Boolean.TRUE.equals(value(condition, scope));
    }

    public Object value(Expression expression, Scope scope) {
        return switch (expression) {
            case Literal(var value) -> value;
            case Column column -> scope.resolve(column).value();
            case Parameter(var position) -> this.parameters.get(position);
            case Negation(var operand) -> negated(value(operand, scope));
            case Arithmetic(var operator, var left, var right) -> arithmetic(operator, value(left, scope), value(right, scope));
            case Comparison comparison -> compared(comparison, scope);
            case Not(var operand) -> not(value(operand, scope));
            case And(var left, var right) -> and(value(left, scope), value(right, scope));
            case Or(var left, var right) -> not(and(not(value(left, scope)), not(value(right, scope))));
            case IsNull(var operand, var negated) -> (value(operand, scope) == null) != negated;
            case Between between -> between(between, scope);
            case Like like -> like(like, scope);
            case InList(var operand, var candidates, var negated) -> isIn(value(operand, scope), candidates.stream().map(candidate -> value(candidate, scope)).toList(), negated);
            case InQuestion(var operand, var question, var negated) -> isIn(value(operand, scope), firstValues(question, scope), negated);
            case Exists(var question) -> !this.answering.rows(question, scope).isEmpty();
            case Scalar(var question) -> scalar(question, scope);
            case Call(var name, var arguments) -> Functions.call(name, arguments.stream().map(argument -> value(argument, scope)).toList());
            case Total total -> total(total, scope);
            case Cast(var operand, var type) -> Conversion.convert(value(operand, scope), type);
            case Case(var whens, var otherwise) -> chosen(whens, otherwise, scope);
            case RowNumber _ -> scope.rowNumber();
            case Star _ -> throw Reason.SYNTAX.of("Encountered \"*\"");
        };
    }

    static Object negated(Object value) {
        return switch (value) {
            case null -> null;
            case Long whole -> -whole;
            case BigDecimal decimal -> decimal.negate();
            case Double floating -> -floating;
            default -> throw Reason.OPERATOR_NOT_SUPPORTED.of("-", ValueOrder.typeName(value), ValueOrder.typeName(value));
        };
    }

    static Object arithmetic(String operator, Object left, Object right) {
        if (left == null || right == null) {
            return null;
        }
        if ("||".equals(operator)) {
            return Conversion.text(left) + Conversion.text(right);
        }
        if (left instanceof Number first && right instanceof Number second) {
            return arithmetic(operator, first, second);
        }
        throw Reason.OPERATOR_NOT_SUPPORTED.of(operator, ValueOrder.typeName(left), ValueOrder.typeName(right));
    }

    static Object arithmetic(String operator, Number left, Number right) {
        if (left instanceof Double || right instanceof Double) {
            return floating(operator, left.doubleValue(), right.doubleValue());
        }
        if (left instanceof BigDecimal || right instanceof BigDecimal) {
            return decimal(operator, left, right);
        }
        return whole(operator, left.longValue(), right.longValue());
    }

    static Object whole(String operator, long left, long right) {
        if (right == 0 && ("/".equals(operator) || "%".equals(operator))) {
            throw Reason.DIVISION_BY_ZERO.of();
        }
        try {
            return switch (operator) {
                case "+" -> Math.addExact(left, right);
                case "-" -> Math.subtractExact(left, right);
                case "*" -> Math.multiplyExact(left, right);
                case "/" -> left / right;
                default -> left % right;
            };
        } catch (ArithmeticException _) {
            throw Reason.OUT_OF_RANGE.of("BIGINT");
        }
    }

    static Object floating(String operator, double left, double right) {
        if (right == 0 && ("/".equals(operator) || "%".equals(operator))) {
            throw Reason.DIVISION_BY_ZERO.of();
        }
        return switch (operator) {
            case "+" -> left + right;
            case "-" -> left - right;
            case "*" -> left * right;
            case "/" -> left / right;
            default -> left % right;
        };
    }

    static Object decimal(String operator, Number left, Number right) {
        var first = ValueOrder.decimal(left);
        var second = ValueOrder.decimal(right);
        if (second.signum() == 0 && ("/".equals(operator) || "%".equals(operator))) {
            throw Reason.DIVISION_BY_ZERO.of();
        }
        return switch (operator) {
            case "+" -> first.add(second);
            case "-" -> first.subtract(second);
            case "*" -> first.multiply(second);
            case "/" -> first.divide(second, divisionScale(left, right), RoundingMode.DOWN);
            default -> first.remainder(second);
        };
    }

    /// Derby gives a decimal quotient as many fraction digits as its 31 digits leave.
    static int divisionScale(Number left, Number right) {
        return Math.max(MAX_DECIMAL_DIGITS - digits(left) + scale(left) - scale(right), 0);
    }

    static int digits(Number number) {
        return number instanceof BigDecimal decimal ? decimal.precision() : WHOLE_NUMBER_DIGITS;
    }

    static int scale(Number number) {
        return number instanceof BigDecimal decimal ? decimal.scale() : 0;
    }

    Object compared(Comparison comparison, Scope scope) {
        var left = value(comparison.left(), scope);
        var right = value(comparison.right(), scope);
        if (left == null || right == null) {
            return null;
        }
        if (comparison.left() instanceof Parameter) {
            left = fitting(left, right);
        }
        if (comparison.right() instanceof Parameter) {
            right = fitting(right, left);
        }
        return holds(comparison.operator(), ValueOrder.compare(left, right));
    }

    /// A value given for a parameter takes the type of the value it meets, or Derby's error for a text that does not fit.
    static Object fitting(Object given, Object other) {
        if (ValueOrder.kind(given) == ValueOrder.kind(other) || (given instanceof Number && other instanceof Number)) {
            return given;
        }
        return Conversion.convert(given, other instanceof String ? "VARCHAR(32672)" : ValueOrder.typeName(other));
    }

    static boolean holds(String operator, int order) {
        return switch (operator) {
            case "=" -> order == 0;
            case "<>" -> order != 0;
            case "<" -> order < 0;
            case "<=" -> order <= 0;
            case ">" -> order > 0;
            default -> order >= 0;
        };
    }

    static Object not(Object condition) {
        return condition == null ? null : !truth(condition);
    }

    static Object and(Object left, Object right) {
        if (Boolean.FALSE.equals(left) || Boolean.FALSE.equals(right)) {
            return false;
        }
        return left == null || right == null ? null : truth(left) && truth(right);
    }

    static boolean truth(Object condition) {
        if (condition instanceof Boolean truth) {
            return truth;
        }
        throw Reason.NOT_CONVERTIBLE.of(ValueOrder.typeName(condition), "BOOLEAN");
    }

    Object between(Between between, Scope scope) {
        var operand = value(between.operand(), scope);
        var low = value(between.low(), scope);
        var high = value(between.high(), scope);
        var within = and(atLeast(operand, low), atLeast(high, operand));
        return between.negated() ? not(within) : within;
    }

    static Object atLeast(Object value, Object limit) {
        return value == null || limit == null ? null : ValueOrder.compare(value, limit) >= 0;
    }

    Object like(Like like, Scope scope) {
        var operand = value(like.operand(), scope);
        var pattern = value(like.pattern(), scope);
        if (operand == null || pattern == null) {
            return null;
        }
        var escape = like.escape() == null ? null : Conversion.text(value(like.escape(), scope));
        var matches = pattern(Conversion.text(pattern), escape).matcher(Conversion.text(operand)).matches();
        return matches != like.negated();
    }

    static Pattern pattern(String like, String escape) {
        var regex = new StringBuilder();
        for (var index = 0; index < like.length(); index++) {
            var character = like.charAt(index);
            if (escape != null && !escape.isEmpty() && character == escape.charAt(0) && index + 1 < like.length()) {
                regex.append(Pattern.quote(String.valueOf(like.charAt(++index))));
            } else if (character == '%') {
                regex.append(".*");
            } else if (character == '_') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(character)));
            }
        }
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    static Object isIn(Object value, List<Object> candidates, boolean negated) {
        if (value == null) {
            return candidates.isEmpty() ? (Object) negated : null;
        }
        var found = candidates.stream().filter(Objects::nonNull).anyMatch(candidate -> ValueOrder.compare(value, candidate) == 0);
        if (found) {
            return !negated;
        }
        return candidates.stream().anyMatch(Objects::isNull) ? null : negated;
    }

    List<Object> firstValues(Question question, Scope scope) {
        return this.answering.rows(question, scope).stream().map(List::getFirst).toList();
    }

    Object scalar(Question question, Scope scope) {
        var rows = this.answering.rows(question, scope);
        if (rows.size() > 1) {
            throw Reason.MORE_THAN_ONE_ROW.of();
        }
        return rows.isEmpty() ? null : rows.getFirst().getFirst();
    }

    Object chosen(List<Expression.When> whens, Expression otherwise, Scope scope) {
        var result = whens.stream().filter(when -> holds(when.condition(), scope)).map(Expression.When::result).findFirst()
                .orElse(otherwise);
        return value(result, scope);
    }

    Object total(Total total, Scope scope) {
        if (scope.group() == null) {
            throw Reason.TOTAL_NOT_ALLOWED.of();
        }
        if (total.argument() == null) {
            return (long) scope.group().size();
        }
        var given = scope.group().stream().map(row -> value(total.argument(), scope.with(row))).filter(Objects::nonNull).toList();
        var values = total.distinct() ? distinct(given) : given;
        return switch (total.name()) {
            case "COUNT" -> (long) values.size();
            case "MIN" -> values.stream().reduce((least, next) -> ValueOrder.compare(next, least) < 0 ? next : least).orElse(null);
            case "MAX" -> values.stream().reduce((most, next) -> ValueOrder.compare(next, most) > 0 ? next : most).orElse(null);
            case "SUM" -> sum(values);
            default -> average(values);
        };
    }

    static List<Object> distinct(List<Object> values) {
        var distinct = new LinkedHashMap<Object, Object>();
        values.forEach(value -> distinct.putIfAbsent(ValueOrder.identity(value), value));
        return List.copyOf(distinct.values());
    }

    static Object sum(List<Object> values) {
        return values.stream().reduce((sum, next) -> arithmetic("+", sum, next)).orElse(null);
    }

    /// As in Derby, the average of whole numbers is a whole number.
    static Object average(List<Object> values) {
        return switch (sum(values)) {
            case null -> null;
            case Long whole -> whole / values.size();
            case BigDecimal decimal -> decimal.divide(BigDecimal.valueOf(values.size()), Math.max(decimal.scale(), MIN_AVERAGE_SCALE), RoundingMode.DOWN);
            case Double floating -> floating / values.size();
            default -> throw Reason.TOTAL_NOT_ALLOWED.of();
        };
    }
}
