package airhacks.zdb.jdbc.boundary;

import static airhacks.zdb.jdbc.Requirement.Rn.*;
import java.math.BigDecimal;
import java.sql.BatchUpdateException;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
import airhacks.zdb.jdbc.Requirement;
import airhacks.zdb.jdbc.control.Calls;
import airhacks.zdb.jdbc.control.Conversion;
import airhacks.zdb.jdbc.control.Failure;
import airhacks.zdb.sessions.control.Answer;
import airhacks.zdb.sessions.control.Rejection;

/// What the platform's statement asks of zdb: one statement of the SQL subset at a time, or a batch of them.
/// A statement that the application prepared keeps its text and takes a value for each `?` mark.
/// Each public method answers the call of the same name of the platform's interface.
public class SentStatement {

    static final List<String> QUESTION_STARTS = List.of("SELECT", "VALUES", "(");
    static final long NO_ROW_COUNT = -1;

    /// One statement of a batch with its values.
    record Entry(String statement, Object[] values) {
    }

    OpenConnection connection;
    String prepared;
    TreeMap<Integer, Optional<Object>> values = new TreeMap<>();
    List<Entry> batch = new ArrayList<>();
    Statement exposed;
    AnsweredRows rows;
    long rowCount = NO_ROW_COUNT;
    SQLWarning notes;
    String cursorName;
    boolean closed;

    SentStatement(OpenConnection connection, String prepared) {
        this.connection = connection;
        this.prepared = prepared;
        this.exposed = prepared == null ? Calls.as(Statement.class, this) : Calls.as(PreparedStatement.class, this);
    }

    static boolean isQuestion(String statement) {
        var start = statement.strip().toUpperCase(Locale.ROOT);
        return QUESTION_STARTS.stream().anyMatch(start::startsWith);
    }

    void requireOpen() throws SQLException {
        this.connection.requireOpen();
        if (this.closed) {
            throw Failure.STATEMENT_CLOSED.of("Statement");
        }
    }

    @Requirement({ R4_1, R4_2, R4_3, R4_4, R4_5, R4_6 })
    public boolean execute(String statement) throws SQLException {
        return send(statement);
    }

    public boolean execute() throws SQLException {
        return send(this.prepared, given());
    }

    @Requirement({ R4_1, R4_2 })
    public ResultSet executeQuery(String statement) throws SQLException {
        return ask(statement);
    }

    public ResultSet executeQuery() throws SQLException {
        return ask(this.prepared, given());
    }

    @Requirement({ R4_1, R4_2 })
    public int executeUpdate(String statement) throws SQLException {
        return (int) change(statement);
    }

    public int executeUpdate() throws SQLException {
        return (int) change(this.prepared, given());
    }

    public long executeLargeUpdate(String statement) throws SQLException {
        return change(statement);
    }

    public long executeLargeUpdate() throws SQLException {
        return change(this.prepared, given());
    }

    ResultSet ask(String statement, Object... given) throws SQLException {
        requireOpen();
        if (!isQuestion(statement)) {
            throw Failure.NOT_A_QUESTION.of();
        }
        send(statement, given);
        return this.rows.exposed;
    }

    long change(String statement, Object... given) throws SQLException {
        requireOpen();
        if (isQuestion(statement)) {
            throw Failure.QUESTION_NOT_ALLOWED.of();
        }
        send(statement, given);
        return this.rowCount;
    }

    /// True when the statement was a question, as the platform asks. A statement without rows counts no rows.
    boolean send(String statement, Object... given) throws SQLException {
        requireOpen();
        forgetAnswer();
        var answer = this.connection.run(statement, given);
        answer.notes().stream().map(note -> new SQLWarning(note.text(), note.sqlState())).forEach(this::note);
        if (answer.hasRows()) {
            this.rows = rowsOf(answer, statement, given);
            return true;
        }
        this.rowCount = answer.rowCount();
        return false;
    }

    /// A statement with a cursor name opens that cursor, so a later statement can change or remove the row the cursor is on.
    AnsweredRows rowsOf(Answer answer, String statement, Object... given) {
        if (this.cursorName == null) {
            return AnsweredRows.of(this, answer);
        }
        this.connection.session.openCursor(this.cursorName, statement, given);
        return AnsweredRows.ofCursor(this, answer, this.cursorName);
    }

    void note(SQLWarning note) {
        if (this.notes == null) {
            this.notes = note;
            return;
        }
        this.notes.setNextWarning(note);
    }

    void forgetAnswer() {
        if (this.rows != null) {
            this.rows.close();
        }
        this.rows = null;
        this.rowCount = NO_ROW_COUNT;
        this.notes = null;
    }

    public ResultSet getResultSet() throws SQLException {
        requireOpen();
        return this.rows == null ? null : this.rows.exposed;
    }

    public int getUpdateCount() throws SQLException {
        return (int) getLargeUpdateCount();
    }

    public long getLargeUpdateCount() throws SQLException {
        requireOpen();
        return this.rows == null ? this.rowCount : NO_ROW_COUNT;
    }

    /// A statement has one answer, so nothing follows it.
    public boolean getMoreResults() throws SQLException {
        requireOpen();
        forgetAnswer();
        return false;
    }

    public void setCursorName(String name) throws SQLException {
        requireOpen();
        this.cursorName = name;
    }

    public void addBatch(String statement) throws SQLException {
        requireOpen();
        this.batch.add(new Entry(statement, new Object[0]));
    }

    public void addBatch() throws SQLException {
        requireOpen();
        this.batch.add(new Entry(this.prepared, given()));
    }

    public void clearBatch() throws SQLException {
        requireOpen();
        this.batch.clear();
    }

    @Requirement({ R6_1, R6_2, R6_3, R6_4, R6_5, R6_6, R6_7, R6_8, R6_9 })
    public int[] executeBatch() throws SQLException {
        requireOpen();
        var entries = List.copyOf(this.batch);
        this.batch.clear();
        if (entries.isEmpty()) {
            throw Failure.EMPTY_BATCH.of();
        }
        var counts = new ArrayList<Integer>();
        for (var entry : entries) {
            counts.add(changedBy(entry, counts));
        }
        return counted(counts);
    }

    /// A question has no place in a batch. A failed entry ends the batch and reports the rows of the entries before it.
    int changedBy(Entry entry, List<Integer> earlier) throws BatchUpdateException {
        try {
            return (int) change(entry.statement(), entry.values());
        } catch (Rejection rejection) {
            throw failed(Failure.rejected(rejection), earlier);
        } catch (SQLException failure) {
            throw failed(failure, earlier);
        }
    }

    static BatchUpdateException failed(SQLException failure, List<Integer> earlier) {
        return new BatchUpdateException(failure.getMessage(), failure.getSQLState(), failure.getErrorCode(), counted(earlier),
                failure);
    }

    static int[] counted(List<Integer> counts) {
        return counts.stream().mapToInt(Integer::intValue).toArray();
    }

    /// The values in the order of the `?` marks; every mark up to the last one that has a value needs one.
    Object[] given() throws SQLException {
        var complete = this.values.isEmpty() || this.values.firstKey() == 1 && this.values.lastKey() == this.values.size();
        if (!complete) {
            throw Failure.PARAMETER_WITHOUT_VALUE.of();
        }
        return this.values.values().stream().map(value -> value.orElse(null)).toArray();
    }

    void give(int mark, Object value) throws SQLException {
        requireOpen();
        this.values.put(mark, Optional.ofNullable(Conversion.given(value)));
    }

    public void clearParameters() throws SQLException {
        requireOpen();
        this.values.clear();
    }

    public void setObject(int mark, Object value) throws SQLException {
        give(mark, value);
    }

    public void setObject(int mark, Object value, int type) throws SQLException {
        give(mark, value);
    }

    public void setNull(int mark, int type) throws SQLException {
        give(mark, null);
    }

    public void setNull(int mark, int type, String typeName) throws SQLException {
        give(mark, null);
    }

    public void setString(int mark, String value) throws SQLException {
        give(mark, value);
    }

    public void setBytes(int mark, byte[] value) throws SQLException {
        give(mark, value);
    }

    public void setInt(int mark, int value) throws SQLException {
        give(mark, value);
    }

    public void setLong(int mark, long value) throws SQLException {
        give(mark, value);
    }

    public void setShort(int mark, short value) throws SQLException {
        give(mark, value);
    }

    public void setByte(int mark, byte value) throws SQLException {
        give(mark, value);
    }

    public void setDouble(int mark, double value) throws SQLException {
        give(mark, value);
    }

    public void setFloat(int mark, float value) throws SQLException {
        give(mark, value);
    }

    public void setBoolean(int mark, boolean value) throws SQLException {
        give(mark, value);
    }

    public void setBigDecimal(int mark, BigDecimal value) throws SQLException {
        give(mark, value);
    }

    public void setDate(int mark, Date value) throws SQLException {
        give(mark, value);
    }

    public void setTime(int mark, Time value) throws SQLException {
        give(mark, value);
    }

    public void setTimestamp(int mark, Timestamp value) throws SQLException {
        give(mark, value);
    }

    public SQLWarning getWarnings() throws SQLException {
        requireOpen();
        return this.notes;
    }

    public void clearWarnings() throws SQLException {
        requireOpen();
        this.notes = null;
    }

    public java.sql.Connection getConnection() throws SQLException {
        requireOpen();
        return this.connection.exposed;
    }

    /// The whole answer is at hand, so the size of a fetch is a hint without effect.
    public void setFetchSize(int rows) throws SQLException {
        requireOpen();
    }

    public int getFetchSize() throws SQLException {
        requireOpen();
        return 0;
    }

    /// Zero stands for no limit, as the platform states.
    public int getMaxRows() throws SQLException {
        requireOpen();
        return 0;
    }

    public int getResultSetType() throws SQLException {
        requireOpen();
        return ResultSet.TYPE_FORWARD_ONLY;
    }

    public int getResultSetConcurrency() throws SQLException {
        requireOpen();
        return ResultSet.CONCUR_READ_ONLY;
    }

    public void close() {
        if (this.closed) {
            return;
        }
        Stream.ofNullable(this.rows).forEach(AnsweredRows::close);
        this.closed = true;
    }

    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public String toString() {
        return this.prepared == null ? "statement of " + this.connection : this.prepared;
    }
}
