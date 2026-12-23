package airhacks.zdb.jdbc.boundary;

import static airhacks.zdb.jdbc.Requirement.Rn.*;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import airhacks.zdb.jdbc.Requirement;
import airhacks.zdb.jdbc.control.Calls;
import airhacks.zdb.jdbc.control.Catalog.Listing;
import airhacks.zdb.jdbc.control.Conversion;
import airhacks.zdb.jdbc.control.Failure;
import airhacks.zdb.schema.entity.Column.Kind;
import airhacks.zdb.sessions.control.Answer;
import airhacks.zdb.sessions.control.Rejection;

/// What the platform's rows ask of zdb: the answer to a question, read forward one row at a time.
/// Each public method answers the call of the same name of the platform's interface.
public class AnsweredRows {

    OpenConnection connection;
    SentStatement statement;
    List<String> names;
    List<Kind> kinds;
    Supplier<Optional<List<Object>>> next;
    Runnable atClose;
    String cursorName;
    ResultSet exposed;
    List<Object> current;
    int rowNumber;
    boolean wasNull;
    boolean closed;

    AnsweredRows(OpenConnection connection, SentStatement statement, List<String> names, List<Kind> kinds,
            Supplier<Optional<List<Object>>> next, Runnable atClose) {
        this.connection = connection;
        this.statement = statement;
        this.names = names;
        this.kinds = kinds;
        this.next = next;
        this.atClose = atClose;
        this.exposed = Calls.as(ResultSet.class, this);
    }

    static AnsweredRows of(SentStatement statement, Answer answer) {
        return new AnsweredRows(statement.connection, statement, answer.columnNames(), answer.columnKinds(),
                oneByOne(answer.rows()), () -> {});
    }

    /// The rows of a named cursor come from the cursor, so the session knows the row that the application is on.
    static AnsweredRows ofCursor(SentStatement statement, Answer answer, String cursorName) {
        var session = statement.connection.session;
        var rows = new AnsweredRows(statement.connection, statement, answer.columnNames(), answer.columnKinds(),
                () -> session.stepCursor(cursorName), () -> session.closeCursor(cursorName));
        rows.cursorName = cursorName;
        return rows;
    }

    static ResultSet of(OpenConnection connection, Listing listing) {
        return new AnsweredRows(connection, null, listing.names(), listing.kinds(), oneByOne(listing.rows()), () -> {}).exposed;
    }

    static Supplier<Optional<List<Object>>> oneByOne(List<List<Object>> rows) {
        var remaining = rows.iterator();
        return () -> remaining.hasNext() ? Optional.of(remaining.next()) : Optional.empty();
    }

    void requireOpen(String request) throws SQLException {
        this.connection.requireOpen();
        if (this.closed) {
            throw Failure.ROWS_CLOSED.of(request);
        }
    }

    @Requirement({ R5_1, R5_2, R5_3, R5_4 })
    public boolean next() throws SQLException {
        requireOpen("next");
        this.current = this.next.get().orElse(null);
        if (this.current == null) {
            return false;
        }
        this.rowNumber++;
        return true;
    }

    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.current = null;
        try {
            this.atClose.run();
        } catch (Rejection _) {
            // the cursor already ended with its unit of work or its session
        }
    }

    public boolean isClosed() {
        return this.closed;
    }

    Object value(int column) throws SQLException {
        requireOpen("getXXX");
        if (this.current == null) {
            throw Failure.NO_CURRENT_ROW.of();
        }
        if (column < 1 || column > this.names.size()) {
            throw Failure.COLUMN_OUT_OF_RANGE.of(column, this.names.size());
        }
        var value = this.current.get(column - 1);
        this.wasNull = value == null;
        return value;
    }

    public int findColumn(String name) throws SQLException {
        requireOpen("findColumn");
        return IntStream.range(0, this.names.size()).filter(index -> this.names.get(index).equalsIgnoreCase(name)).findFirst()
                .orElseThrow(() -> Failure.NO_SUCH_COLUMN.of(name)) + 1;
    }

    public boolean wasNull() throws SQLException {
        requireOpen("wasNull");
        return this.wasNull;
    }

    public Object getObject(int column) throws SQLException {
        return Conversion.shown(value(column));
    }

    public Object getObject(String column) throws SQLException {
        return getObject(findColumn(column));
    }

    public <T> T getObject(int column, Class<T> type) throws SQLException {
        return Conversion.as(value(column), type);
    }

    public <T> T getObject(String column, Class<T> type) throws SQLException {
        return getObject(findColumn(column), type);
    }

    public String getString(int column) throws SQLException {
        return Conversion.text(value(column));
    }

    public String getString(String column) throws SQLException {
        return getString(findColumn(column));
    }

    public byte[] getBytes(int column) throws SQLException {
        return Conversion.bytes(value(column));
    }

    public byte[] getBytes(String column) throws SQLException {
        return getBytes(findColumn(column));
    }

    public java.sql.Blob getBlob(int column) throws SQLException {
        return Conversion.as(value(column), java.sql.Blob.class);
    }

    public java.sql.Blob getBlob(String column) throws SQLException {
        return getBlob(findColumn(column));
    }

    public int getInt(int column) throws SQLException {
        return Conversion.number(value(column)).intValue();
    }

    public int getInt(String column) throws SQLException {
        return getInt(findColumn(column));
    }

    public long getLong(int column) throws SQLException {
        return Conversion.number(value(column)).longValue();
    }

    public long getLong(String column) throws SQLException {
        return getLong(findColumn(column));
    }

    public short getShort(int column) throws SQLException {
        return Conversion.number(value(column)).shortValue();
    }

    public short getShort(String column) throws SQLException {
        return getShort(findColumn(column));
    }

    public double getDouble(int column) throws SQLException {
        return Conversion.number(value(column)).doubleValue();
    }

    public double getDouble(String column) throws SQLException {
        return getDouble(findColumn(column));
    }

    public float getFloat(int column) throws SQLException {
        return Conversion.number(value(column)).floatValue();
    }

    public float getFloat(String column) throws SQLException {
        return getFloat(findColumn(column));
    }

    public boolean getBoolean(int column) throws SQLException {
        return Conversion.choice(value(column));
    }

    public boolean getBoolean(String column) throws SQLException {
        return getBoolean(findColumn(column));
    }

    /// A missing value reads as no number, as the platform states for this type.
    public BigDecimal getBigDecimal(int column) throws SQLException {
        var value = value(column);
        return value == null ? null : Conversion.number(value);
    }

    public BigDecimal getBigDecimal(String column) throws SQLException {
        return getBigDecimal(findColumn(column));
    }

    public Date getDate(int column) throws SQLException {
        return Conversion.date(value(column));
    }

    public Date getDate(String column) throws SQLException {
        return getDate(findColumn(column));
    }

    public Time getTime(int column) throws SQLException {
        return Conversion.time(value(column));
    }

    public Time getTime(String column) throws SQLException {
        return getTime(findColumn(column));
    }

    public Timestamp getTimestamp(int column) throws SQLException {
        return Conversion.timestamp(value(column));
    }

    public Timestamp getTimestamp(String column) throws SQLException {
        return getTimestamp(findColumn(column));
    }

    public ResultSetMetaData getMetaData() throws SQLException {
        requireOpen("getMetaData");
        return Calls.as(ResultSetMetaData.class, new AnswerColumns(this.names, this.kinds));
    }

    public Statement getStatement() throws SQLException {
        requireOpen("getStatement");
        return this.statement == null ? null : this.statement.exposed;
    }

    public String getCursorName() throws SQLException {
        requireOpen("getCursorName");
        return this.cursorName;
    }

    public int getRow() throws SQLException {
        requireOpen("getRow");
        return this.current == null ? 0 : this.rowNumber;
    }

    public int getType() throws SQLException {
        requireOpen("getType");
        return ResultSet.TYPE_FORWARD_ONLY;
    }

    public int getConcurrency() throws SQLException {
        requireOpen("getConcurrency");
        return ResultSet.CONCUR_READ_ONLY;
    }

    public int getFetchDirection() throws SQLException {
        requireOpen("getFetchDirection");
        return ResultSet.FETCH_FORWARD;
    }

    /// The whole answer is at hand, so the size of a fetch is a hint without effect.
    public void setFetchSize(int rows) throws SQLException {
        requireOpen("setFetchSize");
    }

    /// The notes of an answer are with its statement.
    public SQLWarning getWarnings() throws SQLException {
        requireOpen("getWarnings");
        return null;
    }

    public void clearWarnings() throws SQLException {
        requireOpen("clearWarnings");
    }

    @Override
    public String toString() {
        return "rows " + this.names;
    }
}
