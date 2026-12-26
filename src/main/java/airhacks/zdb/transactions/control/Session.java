package airhacks.zdb.transactions.control;

import static airhacks.zdb.transactions.Requirement.Rn.*;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import airhacks.zdb.transactions.Requirement;
import airhacks.zdb.transactions.control.Rejection.Reason;
import airhacks.zdb.transactions.entity.Savepoint;
import airhacks.zdb.transactions.entity.UnitOfWork;

/// One application session: its confirmation choice and its open unit of work.
/// Every statement of the session, of any component, runs through [#run] or [#ask].
public class Session {

    static final String RESERVED_PREFIX = "SYS";

    RunningWork runningWork;
    boolean statementConfirmation = true;
    UnitOfWork unit;

    public Session(RunningWork runningWork) {
        this.runningWork = runningWork;
    }

    public Optional<UnitOfWork> unit() {
        return Optional.ofNullable(this.unit);
    }

    public <T> T capture(Supplier<T> reading) {
        return this.runningWork.betweenPublications(reading);
    }

    public void run(Consumer<UnitOfWork> statement) {
        ask(unit -> answerless(statement, unit));
    }

    static Void answerless(Consumer<UnitOfWork> statement, UnitOfWork unit) {
        statement.accept(unit);
        return null;
    }

    /// Runs one statement in the unit of work of the session. A statement that fails leaves no change of its own.
    @Requirement({ R1_1, R1_2, R1_3, R1_4, R2_1, R2_2, R6_5 })
    public <T> T ask(Function<UnitOfWork, T> statement) {
        this.runningWork.requireRunning();
        if (this.unit == null) {
            this.unit = this.runningWork.start();
        }
        var position = this.unit.position();
        var endPosition = this.unit.endPosition();
        var heldWriter = this.unit.holdsWriterRole();
        try {
            var answer = statement.apply(this.unit);
            statementEnded();
            return answer;
        } catch (RuntimeException failure) {
            failed(position, endPosition, heldWriter);
            throw failure;
        }
    }

    void failed(int position, int endPosition, boolean heldWriter) {
        if (this.unit == null) {
            return;
        }
        this.unit.undoTo(position);
        if (!heldWriter && this.unit.holdsWriterRole()) {
            this.runningWork.releaseAfterFailure(this.unit, endPosition);
        }
        statementEnded();
    }

    void statementEnded() {
        if (this.statementConfirmation) {
            confirm();
        }
    }

    /// As in Derby, the choice to confirm every statement also confirms the open unit of work.
    public void chooseConfirmation(boolean statementConfirmation) {
        this.statementConfirmation = statementConfirmation;
        statementEnded();
    }

    public void confirm() {
        this.runningWork.requireRunning();
        if (this.unit == null) {
            return;
        }
        this.runningWork.confirm(this.unit);
        this.unit = null;
    }

    public void undo() {
        if (this.unit == null) {
            return;
        }
        var ending = this.unit;
        this.unit = null;
        if (this.runningWork.isStopped()) {
            return;
        }
        ending.undo();
    }

    @Requirement(R1_5)
    public void end() {
        undo();
    }

    public void setSavepoint(String name) {
        run(unit -> keep(unit, name));
    }

    static void keep(UnitOfWork unit, String name) {
        if (name.startsWith(RESERVED_PREFIX)) {
            throw Reason.RESERVED_SAVEPOINT_NAME.of(RESERVED_PREFIX);
        }
        if (unit.savepoint(name).isPresent()) {
            throw Reason.SAVEPOINT_EXISTS.of();
        }
        unit.setSavepoint(name);
    }

    public void undoToSavepoint(String name) {
        run(unit -> unit.undoTo(existing(unit, name)));
    }

    public void releaseSavepoint(String name) {
        run(unit -> unit.release(existing(unit, name)));
    }

    static Savepoint existing(UnitOfWork unit, String name) {
        return unit.savepoint(name).orElseThrow(() -> Reason.NO_SUCH_SAVEPOINT.of(name));
    }
}
