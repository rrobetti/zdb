package airhacks.zdb.query.control;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import airhacks.zdb.query.control.Expression.Literal;
import airhacks.zdb.query.control.Expression.Parameter;
import airhacks.zdb.query.control.Expression.Star;
import airhacks.zdb.query.control.Question.Arranged;
import airhacks.zdb.query.control.Question.Combination;
import airhacks.zdb.query.control.Question.Derived;
import airhacks.zdb.query.control.Question.Item;
import airhacks.zdb.query.control.Question.Join;
import airhacks.zdb.query.control.Question.Order;
import airhacks.zdb.query.control.Question.Select;
import airhacks.zdb.query.control.Question.Source;
import airhacks.zdb.query.control.Question.TableSource;
import airhacks.zdb.query.control.Question.Values;
import airhacks.zdb.query.control.Scope.Field;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.rows.entity.Row;
import airhacks.zdb.schema.control.BuiltInTables;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.schema.entity.Schema;
import airhacks.zdb.schema.entity.Table;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// Answers a question for one unit of work: checks it against the definitions first, then reads the rows.
public class Answering {

    /// A row of an answer with the scope it was computed in, so an order can name what the answer leaves out.
    record Out(List<Object> row, Scope scope) {
    }

    /// A question over tables, checked: its selected items without stars, the scope of its tables, and its columns.
    record Plan(Select select, List<Item> items, Scope scope, List<Field> output, boolean grouped) {
    }

    /// The table and the stored rows that a question marked for a later change.
    public record Marked(String schema, Table table, List<StoredRows.RowId> slots) {
    }

    Definitions definitions;
    StoredRows storedRows;
    UnitOfWork unit;
    Calculation calculation;
    Marked marked;
    String currentSchema = Definitions.DEFAULT_SCHEMA;

    Answering(Definitions definitions, StoredRows storedRows, UnitOfWork unit, List<Object> parameters) {
        this.definitions = definitions.seenBy(unit);
        this.storedRows = storedRows;
        this.unit = unit;
        this.calculation = new Calculation(this, parameters);
    }

    public static Answering of(Definitions definitions, StoredRows storedRows, UnitOfWork unit, Object... parameters) {
        return new Answering(definitions, storedRows, unit, Arrays.asList(parameters));
    }

    /// From now on an unqualified name refers to this schema.
    public Answering in(String currentSchema) {
        this.currentSchema = currentSchema;
        return this;
    }

    /// Rejects, as Derby does, a statement that got fewer or more values than it has `?` marks.
    public static void requireValues(int marks, int given) {
        if (given < marks) {
            throw Reason.PARAMETER_WITHOUT_VALUE.of();
        }
        if (given > marks) {
            throw Reason.PARAMETER_OUT_OF_RANGE.of(marks + 1, marks);
        }
    }

    public Calculation calculation() {
        return this.calculation;
    }

    public List<StoredRows.RowId> indexedRows(Table table, Expression condition) {
        return this.storedRows.indexedRows(table, this.unit, condition, this.calculation.parameters());
    }

    /// What the last answered question marked; empty when it marked nothing.
    public Optional<Marked> marked() {
        return Optional.ofNullable(this.marked);
    }

    /// Reads a statement that must be a question, checks the given parameter values, and answers it.
    public Answer answer(String statement) {
        var reader = QuestionReader.of(statement);
        var question = reader.wholeQuestion();
        requireParameters(reader.parameters());
        return answer(question);
    }

    void requireParameters(int expected) {
        requireValues(expected, this.calculation.parameters.size());
    }

    public Answer answer(Question question) {
        var columns = header(question, null).stream().map(field -> new Answer.Column(field.name(), field.kind())).toList();
        var result = rows(question, null).stream()
                .map(row -> row.stream().map(value -> value instanceof byte[] bytes ? bytes.clone() : value).toList())
                .toList();
        return new Answer(columns, result);
    }

    List<Field> header(Question question, Scope outer) {
        return switch (question) {
            case Select select -> plan(select, outer).output();
            case Values values -> valuesHeader(values, outer);
            case Combination combination -> combinationHeader(combination, outer);
            case Arranged arranged -> arrangedHeader(arranged, outer);
        };
    }

    List<List<Object>> rows(Question question, Scope outer) {
        return switch (question) {
            case Select select -> selected(plan(select, outer), outer).stream().map(Out::row).toList();
            case Values values -> valuesRows(values, outer);
            case Combination combination -> combined(combination, outer);
            case Arranged arranged -> arranged(arranged, outer);
        };
    }

    Plan plan(Select select, Scope outer) {
        var fields = select.sources().stream().flatMap(source -> fields(source, outer).stream()).toList();
        var scope = Scope.of(fields, outer);
        checkCondition(select.condition(), scope);
        select.groups().forEach(group -> checkCondition(group, scope));
        var items = select.items().stream().flatMap(item -> expanded(item, fields)).toList();
        var grouped = !select.groups().isEmpty() || select.groupCondition() != null
                || items.stream().map(Item::expression).anyMatch(Expressions::containsTotal);
        var output = IntStream.range(0, items.size()).mapToObj(index -> outputField(items.get(index), index, scope)).toList();
        if (grouped) {
            items.forEach(item -> requireGrouped(item.expression(), select, scope));
        }
        if (select.groupCondition() != null) {
            this.calculation.kind(select.groupCondition(), scope);
            requireGrouped(select.groupCondition(), select, scope);
        }
        return new Plan(select, items, scope, output, grouped);
    }

    void checkCondition(Expression condition, Scope scope) {
        if (condition == null) {
            return;
        }
        if (Expressions.containsTotal(condition)) {
            throw Reason.TOTAL_NOT_ALLOWED.of();
        }
        this.calculation.kind(condition, scope);
    }

    static Stream<Item> expanded(Item item, List<Field> fields) {
        if (!(item.expression() instanceof Star(var qualifier))) {
            return Stream.of(item);
        }
        var columns = fields.stream().filter(field -> qualifier == null || qualifier.equals(field.qualifier()))
                .map(field -> new Item(new Expression.Column(field.qualifier(), field.name()), null)).toList();
        if (columns.isEmpty()) {
            throw Reason.NOT_EXPOSED.of(qualifier);
        }
        return columns.stream();
    }

    /// As in Derby, a column without a name takes its position in the answer as its name.
    Field outputField(Item item, int index, Scope scope) {
        if (item.expression() instanceof Parameter) {
            throw Reason.PARAMETER_IN_SELECT_LIST.of();
        }
        var kind = this.calculation.kind(item.expression(), scope);
        if (item.alias() != null) {
            return new Field(null, item.alias(), kind);
        }
        var name = item.expression() instanceof Expression.Column column ? column.name() : String.valueOf(index + 1);
        return new Field(null, name, kind);
    }

    void requireGrouped(Expression expression, Select select, Scope scope) {
        if (isGrouped(expression, select.groups(), scope)) {
            return;
        }
        if (!select.groups().isEmpty()) {
            throw Reason.NOT_GROUPED.of();
        }
        throw Reason.NOT_A_TOTAL.of(Expressions.firstColumnOutsideTotal(expression).map(Scope::asTyped).orElse(""));
    }

    boolean isGrouped(Expression expression, List<Expression> groups, Scope scope) {
        if (groups.contains(expression)) {
            return true;
        }
        return switch (expression) {
            case Expression.Total _ -> true;
            case Expression.Column column -> isGroupColumn(column, groups, scope);
            default -> Expressions.children(expression).stream().allMatch(part -> isGrouped(part, groups, scope));
        };
    }

    static boolean isGroupColumn(Expression.Column column, List<Expression> groups, Scope scope) {
        var position = scope.resolve(column);
        if (position.scope().fields() != scope.fields()) {
            return true;
        }
        return groups.stream().filter(Expression.Column.class::isInstance).map(Expression.Column.class::cast)
                .anyMatch(group -> scope.resolve(group).isSameAs(position));
    }

    List<Out> selected(Plan plan, Scope outer) {
        var select = plan.select();
        var scope = plan.scope().within(outer);
        var matching = sourceRows(select.sources(), outer, select.condition()).stream().map(scope::with)
                .filter(row -> this.calculation.holds(select.condition(), row)).toList();
        var scopes = plan.grouped() ? groups(select, scope, matching) : matching;
        var outs = IntStream.range(0, scopes.size()).mapToObj(index -> projected(plan, scopes.get(index).numbered(index + 1L)))
                .toList();
        return select.distinct() ? distinct(outs) : outs;
    }

    Out projected(Plan plan, Scope scope) {
        var row = new ArrayList<Object>();
        plan.items().forEach(item -> row.add(this.calculation.value(item.expression(), scope)));
        return new Out(Collections.unmodifiableList(row), scope);
    }

    /// As Derby, which sorts the rows to group them, the groups come in the order of their values.
    List<Scope> groups(Select select, Scope scope, List<Scope> matching) {
        if (select.groups().isEmpty()) {
            var all = scope.withGroup(matching.stream().map(Scope::row).toList());
            return this.calculation.holds(select.groupCondition(), all) ? List.of(all) : List.of();
        }
        var groups = new LinkedHashMap<List<Object>, List<List<Object>>>();
        matching.forEach(row -> groups.computeIfAbsent(groupKey(select, row), _ -> new ArrayList<>()).add(row.row()));
        return groups.entrySet().stream().sorted(Map.Entry.comparingByKey(Answering::compareRows))
                .map(entry -> scope.withGroup(entry.getValue()))
                .filter(group -> this.calculation.holds(select.groupCondition(), group)).toList();
    }

    List<Object> groupKey(Select select, Scope row) {
        var key = new ArrayList<Object>();
        select.groups().forEach(group -> key.add(ValueOrder.identity(this.calculation.value(group, row))));
        return key;
    }

    /// As Derby, which sorts the rows to find duplicates, the remaining rows come in the order of their values.
    static List<Out> distinct(List<Out> outs) {
        var distinct = new LinkedHashMap<List<Object>, Out>();
        outs.forEach(out -> distinct.putIfAbsent(ValueOrder.identity(out.row()), out));
        return distinct.values().stream().sorted(Comparator.comparing(Out::row, Answering::compareRows)).toList();
    }

    /// Orders rows value by value; a missing value comes last, as in Derby.
    static int compareRows(List<Object> left, List<Object> right) {
        return IntStream.range(0, left.size()).map(index -> compareMissingLast(left.get(index), right.get(index)))
                .filter(order -> order != 0).findFirst().orElse(0);
    }

    static int compareMissingLast(Object left, Object right) {
        if (left == null || right == null) {
            return Boolean.compare(left == null, right == null);
        }
        return ValueOrder.compare(left, right);
    }

    List<Field> valuesHeader(Values values, Scope outer) {
        var scope = Scope.empty(outer);
        var width = values.rows().getFirst().size();
        if (values.rows().stream().anyMatch(row -> row.size() != width)) {
            throw Reason.VALUES_SIZE_DIFFERS.of();
        }
        var kinds = values.rows().stream()
                .map(row -> row.stream().map(value -> Optional.ofNullable(this.calculation.kind(value, scope))).toList()).toList();
        return IntStream.range(0, width).mapToObj(column -> new Field(null, String.valueOf(column + 1),
                kinds.stream().map(row -> row.get(column)).flatMap(Optional::stream).findFirst().orElse(null))).toList();
    }

    List<List<Object>> valuesRows(Values values, Scope outer) {
        var scope = Scope.empty(outer).with(List.of());
        return values.rows().stream().map(row -> valuesRow(row, scope)).toList();
    }

    List<Object> valuesRow(List<Expression> values, Scope scope) {
        var row = new ArrayList<Object>();
        values.forEach(value -> row.add(this.calculation.value(value, scope)));
        return Collections.unmodifiableList(row);
    }

    List<Field> combinationHeader(Combination combination, Scope outer) {
        var left = header(combination.left(), outer);
        var right = header(combination.right(), outer);
        if (left.size() != right.size()) {
            throw Reason.COLUMN_COUNT_DIFFERS.of(combination.operator());
        }
        return IntStream.range(0, left.size()).mapToObj(index -> new Field(null, left.get(index).name(),
                left.get(index).kind() != null ? left.get(index).kind() : right.get(index).kind())).toList();
    }

    /// As Derby, which sorts the rows to combine them, a combination without ALL of UNION comes in the order of its values.
    List<List<Object>> combined(Combination combination, Scope outer) {
        var left = rows(combination.left(), outer);
        var right = rows(combination.right(), outer);
        if ("UNION".equals(combination.operator()) && combination.all()) {
            return Stream.concat(left.stream(), right.stream()).toList();
        }
        var rows = switch (combination.operator()) {
            case "UNION" -> distinctRows(Stream.concat(left.stream(), right.stream()).toList());
            case "EXCEPT" -> remaining(left, right, combination.all(), false);
            default -> remaining(left, right, combination.all(), true);
        };
        return rows.stream().sorted(Answering::compareRows).toList();
    }

    static List<List<Object>> distinctRows(List<List<Object>> rows) {
        var distinct = new LinkedHashMap<List<Object>, List<Object>>();
        rows.forEach(row -> distinct.putIfAbsent(ValueOrder.identity(row), row));
        return List.copyOf(distinct.values());
    }

    /// The rows of the left answer that the right answer also holds (`shared`) or does not hold.
    /// With `all`, each row of the right answer accounts for one row of the left answer only.
    static List<List<Object>> remaining(List<List<Object>> left, List<List<Object>> right, boolean all, boolean shared) {
        var counts = new LinkedHashMap<List<Object>, Integer>();
        right.forEach(row -> counts.merge(ValueOrder.identity(row), 1, Integer::sum));
        if (!all) {
            return distinctRows(left).stream().filter(row -> counts.containsKey(ValueOrder.identity(row)) == shared).toList();
        }
        return left.stream().filter(row -> takesOne(counts, ValueOrder.identity(row)) == shared).toList();
    }

    static boolean takesOne(Map<List<Object>, Integer> counts, List<Object> key) {
        var left = counts.getOrDefault(key, 0);
        counts.put(key, left - 1);
        return left > 0;
    }

    List<Field> arrangedHeader(Arranged arranged, Scope outer) {
        var output = header(arranged.question(), outer);
        var scope = arranged.question() instanceof Select select ? plan(select, outer).scope() : null;
        arranged.orders().forEach(order -> checkOrder(order.expression(), output, scope));
        if (arranged.marking()) {
            markable(arranged);
        }
        return output;
    }

    void checkOrder(Expression order, List<Field> output, Scope scope) {
        if (outputPosition(order, output).isPresent()) {
            return;
        }
        if (scope == null) {
            throw Reason.NOT_IN_ANSWER.of(order instanceof Expression.Column column ? Scope.asTyped(column) : "");
        }
        this.calculation.kind(order, scope);
    }

    /// The column of the answer that an order names by its position or by its name.
    static Optional<Integer> outputPosition(Expression order, List<Field> output) {
        if (order instanceof Literal(Long position)) {
            if (position < 1 || position > output.size()) {
                throw Reason.NO_SUCH_ORDER_COLUMN.of(position);
            }
            return Optional.of(position.intValue() - 1);
        }
        if (order instanceof Expression.Column(var qualifier, var name) && qualifier == null) {
            return IntStream.range(0, output.size()).filter(index -> output.get(index).name().equals(name)).boxed().findFirst();
        }
        return Optional.empty();
    }

    /// Derby lets only a question over one table, without groups, duplicates removal or an order, mark its rows.
    TableSource markable(Arranged arranged) {
        if (arranged.question() instanceof Select select && select.sources().size() == 1 && !select.distinct()
                && arranged.orders().isEmpty() && !plan(select, null).grouped()
                && select.sources().getFirst() instanceof TableSource named && resolved(named) instanceof TableSource table
                && !Definitions.BUILT_IN_SCHEMA.equals(schemaName(table))) {
            return table;
        }
        throw Reason.MARKING_NOT_PERMITTED.of();
    }

    List<List<Object>> arranged(Arranged arranged, Scope outer) {
        var output = header(arranged.question(), outer);
        var outs = arranged.question() instanceof Select select ? selected(plan(select, outer), outer)
                : rows(arranged.question(), outer).stream().map(row -> new Out(row, null)).toList();
        var ordered = arranged.orders().isEmpty() ? outs : ordered(outs, arranged.orders(), output);
        var skip = arranged.skip() == null ? 0 : rowCount(arranged.skip(), 0, Reason.INVALID_OFFSET);
        var limit = arranged.limit() == null ? Long.MAX_VALUE : rowCount(arranged.limit(), 1, Reason.INVALID_LIMIT);
        var selected = ordered.stream().skip(skip).limit(limit).toList();
        if (arranged.marking()) {
            mark(markable(arranged), selected);
        }
        return selected.stream().map(Out::row).toList();
    }

    void mark(TableSource source, List<Out> outs) {
        this.unit.reserveWriterRole();
        var schema = schemaName(source);
        var table = this.definitions.schema(schema).tables().get(source.name());
        var slots = new IdentityHashMap<List<Object>, ArrayDeque<StoredRows.RowId>>();
        outs.forEach(out -> slots.computeIfAbsent(out.scope().row(), _ -> new ArrayDeque<>()));
        for (var entry : this.storedRows.view(table, this.unit).entries()) {
            var matches = slots.get(entry.row().values());
            if (matches != null) {
                matches.add(new StoredRows.RowId(table.id(), entry.slot()));
            }
        }
        var marked = outs.stream().map(out -> {
            var matches = slots.get(out.scope().row());
            if (matches == null || matches.isEmpty()) {
                throw new IllegalStateException("marked row is no longer in its source table");
            }
            return matches.removeFirst();
        }).toList();
        this.marked = new Marked(schema, table, marked);
    }

    long rowCount(Expression count, long least, Reason otherwise) {
        var value = this.calculation.value(count, Scope.empty(null));
        if (!(value instanceof Number number) || number.longValue() < least) {
            throw otherwise.of();
        }
        return number.longValue();
    }

    List<Out> ordered(List<Out> outs, List<Order> orders, List<Field> output) {
        var keyed = outs.stream().map(out -> Map.entry(orderKey(out, orders, output), out)).toList();
        return keyed.stream().sorted(Map.Entry.comparingByKey((left, right) -> compareKeys(left, right, orders)))
                .map(Map.Entry::getValue).toList();
    }

    /// A key holds an `Optional` per order, since a key may lack a value.
    List<Optional<Object>> orderKey(Out out, List<Order> orders, List<Field> output) {
        return orders.stream().map(order -> Optional.ofNullable(orderValue(out, order.expression(), output))).toList();
    }

    Object orderValue(Out out, Expression order, List<Field> output) {
        var position = outputPosition(order, output);
        return position.isPresent() ? out.row().get(position.get()) : this.calculation.value(order, out.scope());
    }

    static int compareKeys(List<Optional<Object>> left, List<Optional<Object>> right, List<Order> orders) {
        return IntStream.range(0, orders.size()).map(index -> compare(left.get(index), right.get(index), orders.get(index)))
                .filter(order -> order != 0).findFirst().orElse(0);
    }

    /// As in Derby, a missing value counts as higher than every value unless the order says where it goes.
    static int compare(Optional<Object> left, Optional<Object> right, Order order) {
        if (left.isEmpty() || right.isEmpty()) {
            var missingFirst = order.missingFirst() != null ? order.missingFirst() : order.descending();
            var missingOrder = Boolean.compare(left.isEmpty(), right.isEmpty());
            return missingFirst ? -missingOrder : missingOrder;
        }
        var natural = ValueOrder.compare(left.get(), right.get());
        return order.descending() ? -natural : natural;
    }

    List<Field> fields(Source source, Scope outer) {
        return switch (source) {
            case TableSource named -> namedFields(named, outer);
            case Derived derived -> derivedFields(derived, outer);
            case Join join -> joinFields(join, outer);
        };
    }

    List<Field> namedFields(TableSource named, Scope outer) {
        if (resolved(named) instanceof Derived view) {
            return derivedFields(view, outer);
        }
        var table = table(named);
        requireIndex(named, table);
        return table.columns().stream().map(column -> new Field(named.exposedName(), column.name(), column.kind())).toList();
    }

    List<Field> derivedFields(Derived derived, Scope outer) {
        var fields = header(derived.question(), outer);
        if (!derived.columnNames().isEmpty() && derived.columnNames().size() != fields.size()) {
            throw Reason.NAMES_COUNT_DIFFERS.of(derived.alias());
        }
        return IntStream.range(0, fields.size()).mapToObj(index -> new Field(derived.alias(),
                derived.columnNames().isEmpty() ? fields.get(index).name() : derived.columnNames().get(index),
                fields.get(index).kind())).toList();
    }

    List<Field> joinFields(Join join, Scope outer) {
        var fields = Stream.concat(fields(join.left(), outer).stream(), fields(join.right(), outer).stream()).toList();
        checkCondition(join.condition(), Scope.of(fields, outer));
        return fields;
    }

    /// The source that a name stands for: the table itself, the question of a view, or the target of a synonym.
    Source resolved(TableSource named) {
        var schema = existingSchema(named);
        if (schema.tables().containsKey(named.name())) {
            return named;
        }
        var view = schema.views().get(named.name());
        if (view != null) {
            return QuestionReader.of(view.definition()).viewSource(named.exposedName());
        }
        var synonym = schema.synonyms().get(named.name());
        if (synonym != null) {
            return resolved(new TableSource(synonym.targetSchema(), synonym.targetName(), named.exposedName(), named.index()));
        }
        throw noSuchRelation(named);
    }

    Schema existingSchema(TableSource named) {
        var name = schemaName(named);
        return this.definitions.schemas().stream().filter(schema -> schema.name().equals(name)).findFirst()
                .orElseThrow(() -> named.schema() == null ? noSuchRelation(named) : Reason.NO_SUCH_SCHEMA.of(name));
    }

    static RuntimeException noSuchRelation(TableSource named) {
        return Reason.NO_SUCH_RELATION.of(named.schema() == null ? named.name() : named.schema() + "." + named.name());
    }

    String schemaName(TableSource named) {
        return named.schema() == null ? this.currentSchema : named.schema();
    }

    Table table(TableSource named) {
        var table = (TableSource) resolved(named);
        return this.definitions.schema(schemaName(table)).tables().get(table.name());
    }

    /// The columns of the index or key that a hint names.
    Optional<List<String>> hintedColumns(TableSource named, Table table) {
        if (named.index() == null) {
            return Optional.empty();
        }
        return table.index(named.index()).map(index -> index.columns())
                .or(() -> table.key(named.index()).map(key -> key.columns()));
    }

    void requireIndex(TableSource named, Table table) {
        if (named.index() != null && hintedColumns(named, table).isEmpty()) {
            throw Reason.NO_SUCH_INDEX_IN_HINT.of(named.index(), named.name());
        }
    }

    List<List<Object>> sourceRows(List<Source> sources, Scope outer) {
        return sources.stream().map(source -> sourceRows(source, outer)).reduce(Answering::crossed).orElseThrow();
    }

    List<List<Object>> sourceRows(List<Source> sources, Scope outer, Expression condition) {
        if (sources.size() != 1) {
            return sourceRows(sources, outer);
        }
        return sourceRows(sources.getFirst(), outer, condition);
    }

    static List<List<Object>> crossed(List<List<Object>> left, List<List<Object>> right) {
        return left.stream().flatMap(first -> right.stream().map(second -> joined(first, second))).toList();
    }

    static List<Object> joined(List<Object> left, List<Object> right) {
        var row = new ArrayList<>(left);
        row.addAll(right);
        return Collections.unmodifiableList(row);
    }

    List<List<Object>> sourceRows(Source source, Scope outer) {
        return switch (source) {
            case TableSource named -> namedRows(named, outer);
            case Derived derived -> rows(derived.question(), outer);
            case Join join -> joinRows(join, outer);
        };
    }

    List<List<Object>> sourceRows(Source source, Scope outer, Expression condition) {
        if (source instanceof TableSource named) {
            return namedRows(named, outer, condition);
        }
        return sourceRows(source, outer);
    }

    List<List<Object>> namedRows(TableSource named, Scope outer) {
        return namedRows(named, outer, null);
    }

    List<List<Object>> namedRows(TableSource named, Scope outer, Expression condition) {
        if (resolved(named) instanceof Derived view) {
            return rows(view.question(), outer);
        }
        var actual = (TableSource) resolved(named);
        var table = table(named);
        if (Definitions.BUILT_IN_SCHEMA.equals(schemaName(actual))) {
            return BuiltInTables.rows(this.definitions, table.name());
        }
        var indexed = condition == null ? null
                : this.storedRows.indexedRows(table, this.unit, condition, this.calculation.parameters());
        if (indexed != null) {
            var ordered = hintedColumns(named, table)
                    .map(columns -> this.storedRows.hintedRows(table, this.unit, columns))
                    .orElse(null);
            var ids = ordered == null ? indexed : ordered.stream()
                    .filter(new HashSet<>(indexed)::contains).toList();
            var candidates = ids.stream()
                    .map(id -> this.storedRows.get(id, this.unit))
                    .filter(Objects::nonNull)
                    .map(Row::values)
                    .toList();
            return candidates;
        }
        var hinted = hintedColumns(named, table)
                .map(columns -> this.storedRows.hintedRows(table, this.unit, columns))
                .orElse(null);
        if (hinted != null) {
            return hinted.stream().map(id -> this.storedRows.get(id, this.unit))
                    .filter(Objects::nonNull).map(Row::values).toList();
        }
        this.storedRows.fullTableScan(table, this.unit);
        var stored = this.storedRows.of(table, this.unit);
        List<List<Object>> rows = new AbstractList<>() {
            public int size() {
                return stored.size();
            }

            public List<Object> get(int index) {
                return stored.get(index).values();
            }

            public Iterator<List<Object>> iterator() {
                return stored.stream().map(Row::values).iterator();
            }
        };
        return hintedColumns(named, table).map(columns -> throughIndex(rows, table, columns)).orElse(rows);
    }

    /// A table read through an index gives its rows in the order of the index.
    static List<List<Object>> throughIndex(List<List<Object>> rows, Table table, List<String> columns) {
        var positions = columns.stream().map(column -> table.position(column) - 1).toList();
        return rows.stream().sorted(Comparator.comparing(row -> keyOf(row, positions), Answering::compareKeyValues)).toList();
    }

    static List<Optional<Object>> keyOf(List<Object> row, List<Integer> positions) {
        return positions.stream().map(position -> Optional.ofNullable(row.get(position))).toList();
    }

    static int compareKeyValues(List<Optional<Object>> left, List<Optional<Object>> right) {
        return IntStream.range(0, left.size())
                .map(index -> compareMissingLast(left.get(index).orElse(null), right.get(index).orElse(null)))
                .filter(order -> order != 0).findFirst().orElse(0);
    }

    List<List<Object>> joinRows(Join join, Scope outer) {
        var left = sourceRows(join.left(), outer);
        var right = sourceRows(join.right(), outer);
        var leftWidth = fields(join.left(), outer).size();
        var rightWidth = fields(join.right(), outer).size();
        var scope = Scope.of(joinFields(join, outer), outer);
        return switch (join.kind()) {
            case "LEFT" -> left.stream().flatMap(row -> matches(row, right, true, rightWidth, join, scope)).toList();
            case "RIGHT" -> right.stream().flatMap(row -> matches(row, left, false, leftWidth, join, scope)).toList();
            default -> crossed(left, right).stream().filter(row -> this.calculation.holds(join.condition(), scope.with(row))).toList();
        };
    }

    /// The row of the kept side with each matching row of the other side; without a match, with missing values in its place.
    Stream<List<Object>> matches(List<Object> kept, List<List<Object>> others, boolean keptIsLeft, int otherWidth, Join join,
            Scope scope) {
        var matches = others.stream().map(other -> keptIsLeft ? joined(kept, other) : joined(other, kept))
                .filter(row -> this.calculation.holds(join.condition(), scope.with(row))).toList();
        if (!matches.isEmpty()) {
            return matches.stream();
        }
        var missing = Collections.nCopies(otherWidth, null);
        return Stream.of(keptIsLeft ? joined(kept, missing) : joined(missing, kept));
    }
}
