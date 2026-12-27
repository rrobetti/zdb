package airhacks.zdb.transactions.entity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/// The changes of one session that take effect as a whole or not at all.
/// A change registers how to undo it; the first change reserves the writer role until the unit of work ends.
public class UnitOfWork {

    long id;
    Consumer<UnitOfWork> writerRole = _ -> {};
    Deque<Runnable> undoActions = new ArrayDeque<>();
    List<Runnable> endActions = new ArrayList<>();
    List<Runnable> preparationActions = new ArrayList<>();
    boolean confirming;
    boolean prepared;
    List<Savepoint> savepoints = new ArrayList<>();
    List<String> lockedTables = new ArrayList<>();
    volatile boolean writer;

    public UnitOfWork() {
    }

    /// The writer role either reserves itself for the unit of work, waits, or rejects the request.
    public UnitOfWork(long id, Consumer<UnitOfWork> writerRole) {
        this.id = id;
        this.writerRole = writerRole;
    }

    public long id() {
        return this.id;
    }

    public void reserveWriterRole() {
        if (this.writer) {
            return;
        }
        this.writerRole.accept(this);
        this.writer = true;
    }

    public boolean holdsWriterRole() {
        return this.writer;
    }

    /// The coordinator releases the role after the failed statement has been undone.
    public void releaseWriterRole() {
        this.writer = false;
    }

    public void onUndo(Runnable action) {
        reserveWriterRole();
        this.prepared = false;
        this.undoActions.push(action);
    }

    /// Runs when the unit of work ends, confirmed or undone. The action registered last runs first.
    public void onEnd(Runnable action) {
        this.endActions.add(action);
    }

    /// Prepares a potentially failing commit outside the publication boundary.
    public void onPrepare(Runnable action) {
        this.prepared = false;
        this.preparationActions.add(action);
        onEnd(() -> this.preparationActions.remove(action));
    }

    public void prepare() {
        this.prepared = false;
        this.preparationActions.forEach(Runnable::run);
        this.prepared = true;
    }

    public boolean confirming() {
        return this.confirming;
    }

    public int endPosition() {
        return this.endActions.size();
    }

    /// Cleans up the end actions registered by a failed statement before another writer starts.
    public void endActionsFrom(int position) {
        var actions = List.copyOf(this.endActions.subList(position, this.endActions.size())).reversed();
        this.endActions.subList(position, this.endActions.size()).clear();
        actions.forEach(Runnable::run);
    }

    public int position() {
        return this.undoActions.size();
    }

    public void undoTo(int position) {
        this.prepared = false;
        while (this.undoActions.size() > position) {
            this.undoActions.pop().run();
        }
    }

    public void undo() {
        undoTo(0);
        end();
    }

    public void finish() {
        if (!this.prepared) prepare();
        this.confirming = true;
        this.undoActions.clear();
        try {
            end();
        } finally {
            this.confirming = false;
            this.prepared = false;
        }
    }

    void end() {
        this.savepoints.clear();
        this.lockedTables.clear();
        var actions = List.copyOf(this.endActions).reversed();
        this.endActions.clear();
        actions.forEach(Runnable::run);
        this.writer = false;
    }

    public Optional<Savepoint> savepoint(String name) {
        return this.savepoints.stream().filter(savepoint -> savepoint.name().equals(name)).findFirst();
    }

    public Savepoint setSavepoint(String name) {
        var savepoint = new Savepoint(name, position());
        this.savepoints.add(savepoint);
        return savepoint;
    }

    /// Undoes the changes made since the savepoint and ends every later savepoint; the savepoint itself stays.
    public void undoTo(Savepoint savepoint) {
        undoTo(savepoint.position());
        laterThan(savepoint).clear();
    }

    /// Ends the savepoint and, as Derby does, every later savepoint.
    public void release(Savepoint savepoint) {
        laterThan(savepoint).clear();
        this.savepoints.remove(savepoint);
    }

    List<Savepoint> laterThan(Savepoint savepoint) {
        return this.savepoints.subList(this.savepoints.indexOf(savepoint) + 1, this.savepoints.size());
    }

    public void lockTable(String table) {
        reserveWriterRole();
        this.lockedTables.add(table);
    }

    public List<String> lockedTables() {
        return List.copyOf(this.lockedTables);
    }
}
