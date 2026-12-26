package airhacks.zdb.query.control;

import java.util.List;
import java.util.Optional;
import airhacks.zdb.query.entity.Cursor;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.transactions.control.Session;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// The questions and cursors that the statements of one application session state.
/// A cursor needs a unit of work that stays open, so it lives only while the session does not confirm every statement.
public class StatedQuestions {

    Session session;
    Definitions definitions;
    StoredRows storedRows;
    OpenCursors cursors;
    String currentSchema = Definitions.DEFAULT_SCHEMA;

    public StatedQuestions(Session session, Definitions definitions, StoredRows storedRows) {
        this(session, definitions, storedRows, new OpenCursors());
    }

    /// The open cursors are handed in when the session also changes or removes the row a cursor is on.
    public StatedQuestions(Session session, Definitions definitions, StoredRows storedRows, OpenCursors cursors) {
        this.session = session;
        this.definitions = definitions;
        this.storedRows = storedRows;
        this.cursors = cursors;
    }

    /// From now on an unqualified name in a question refers to this schema.
    public void inSchema(String currentSchema) {
        this.currentSchema = currentSchema;
    }

    public Answer askQuestion(String statement, Object... parameters) {
        return this.session.ask(unit -> {
            var reader = QuestionReader.of(statement);
            var question = reader.wholeQuestion();
            Answering.requireValues(reader.parameters(), parameters.length);
            if (question instanceof Question.Arranged arranged && arranged.marking()) {
                unit.reserveWriterRole();
            }
            var answering = this.session.capture(() -> Answering.of(this.definitions, this.storedRows.seenBy(unit), unit, parameters)
                    .in(this.currentSchema));
            return answering.answer(question);
        });
    }

    public void openCursor(String name, String statement, Object... parameters) {
        this.session.run(unit -> open(unit, name.toUpperCase(), statement, parameters));
    }

    void open(UnitOfWork unit, String name, String statement, Object... parameters) {
        this.cursors.requireFree(name);
        var reader = QuestionReader.of(statement);
        var question = reader.wholeQuestion();
        Answering.requireValues(reader.parameters(), parameters.length);
        if (!(question instanceof Question.Arranged arranged) || !arranged.marking()) {
            throw Reason.NOT_IMPLEMENTED.of("a cursor for a question that does not mark its rows");
        }
        unit.reserveWriterRole();
        var answering = Answering.of(this.definitions, this.storedRows, unit, parameters).in(this.currentSchema);
        var answer = answering.answer(question);
        var marked = answering.marked()
                .orElseThrow(() -> Reason.NOT_IMPLEMENTED.of("a cursor for a question that does not mark its rows"));
        this.cursors.open(unit, new Cursor(name, marked.schema(), marked.table(), marked.slots(), answer.rows()));
    }

    /// Gives the next row of the cursor; empty when there are no more rows.
    public Optional<List<Object>> stepCursor(String name) {
        return this.cursors.open(name.toUpperCase()).step();
    }

    public void closeCursor(String name) {
        this.cursors.close(name.toUpperCase());
    }
}
