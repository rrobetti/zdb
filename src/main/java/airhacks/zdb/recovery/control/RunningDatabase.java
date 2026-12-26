package airhacks.zdb.recovery.control;

import airhacks.zdb.recovery.entity.Database;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.transactions.control.RunningWork;

/// A started database with what the sessions of the application work on.
/// `release` gives the place on host storage free again when the database stops.
public record RunningDatabase(Database database, Definitions definitions, StoredRows storedRows, RunningWork work,
        Runnable release) {

    public RunningDatabase {
        storedRows.follow(definitions);
    }

    public static RunningDatabase withoutStorage(Database database) {
        return RunningDatabases.started(
                new RunningDatabase(database, new Definitions(), new StoredRows(), RunningWork.configured(), () -> {}));
    }
}
