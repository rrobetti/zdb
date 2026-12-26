package airhacks.zdb.recovery.control;

import static airhacks.zdb.recovery.Requirement.Rn.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import airhacks.zdb.recovery.Requirement;
import airhacks.zdb.recovery.control.JournalFile.Entry;
import airhacks.zdb.recovery.control.Started.Note;
import airhacks.zdb.recovery.entity.Database;
import airhacks.zdb.rows.control.StoredRows;
import airhacks.zdb.schema.control.Definitions;
import airhacks.zdb.schema.control.Rejection.Reason;
import airhacks.zdb.transactions.control.RunningWork;

/// Starts, copies and stops a database at a place on host storage.
/// A place is taken by one application at a time; a start reads the journal file, restores the last confirmed state,
/// and replaces the journal file by one that begins with that state.
public interface Places {

    String TAKEN = "zdb.lock";
    String COPY_UNFINISHED = "copy.unfinished";

    @Requirement({ R1_1, R1_2, R1_3, R1_4, R1_5, R1_6, R1_9, R2_1, R2_2, R2_3, R2_4, R5_4, R5_8, R7_1, R7_2, R7_3, R7_4, R7_5,
            R7_7, R7_8, R7_9 })
    static Started start(Database database) {
        var place = database.place().orElseThrow();
        requireDatabaseOrNothing(place);
        var taken = take(place);
        try {
            return started(database, place, () -> release(taken));
        } catch (RuntimeException rejection) {
            release(taken);
            throw rejection;
        } catch (IOException _) {
            release(taken);
            throw Reason.PLACE_NOT_USABLE.of(place);
        }
    }

    static Started started(Database database, Path place, Runnable release) throws IOException {
        var file = JournalFile.in(place);
        var entries = file.exists() ? file.read().entries() : List.<Entry>of();
        var definitions = new Definitions();
        var storedRows = new StoredRows();
        confirmedState(entries).restoreInto(definitions, storedRows);
        storedRows.follow(definitions);
        var whole = new Entry(JournalFile.CHANGE, Change.whole(definitions, storedRows).encoded());
        file.write(List.of(whole, Entry.of(JournalFile.START)));
        var work = RunningWork.configured();
        work.keepChangesIn(new StoredJournal(file, definitions, storedRows));
        var running = RunningDatabases.started(new RunningDatabase(database, definitions, storedRows, work, release));
        return new Started(running, note(entries));
    }

    static Change confirmedState(List<Entry> entries) throws IOException {
        var state = Change.nothing();
        for (var entry : entries) {
            if (entry.kind() == JournalFile.CHANGE) {
                state = state.then(Change.decoded(entry.payload()));
            }
        }
        return state;
    }

    static Note note(List<Entry> entries) {
        if (entries.isEmpty()) {
            return Note.NEW;
        }
        return entries.getLast().kind() == JournalFile.STOP ? Note.STOPPED_IN_ORDER : Note.RECOVERED_AFTER_CRASH;
    }

    static boolean holdsDatabase(Path place) {
        return JournalFile.in(place).exists();
    }

    /// A place holds a database, or nothing: it does not exist yet or is empty.
    static void requireDatabaseOrNothing(Path place) {
        if (Files.exists(place.resolve(COPY_UNFINISHED))) {
            throw Reason.DAMAGED_DATA.of(place, "the backup copy is incomplete");
        }
        if (Files.isDirectory(place) && (JournalFile.in(place).exists() || isEmpty(place))) {
            return;
        }
        if (Files.exists(place)) {
            throw Reason.NOT_A_DATABASE.of(place, JournalFile.NAME);
        }
        create(place);
    }

    static boolean isEmpty(Path directory) {
        try (var content = Files.list(directory)) {
            return content.findAny().isEmpty();
        } catch (IOException _) {
            throw Reason.PLACE_NOT_USABLE.of(directory);
        }
    }

    static void create(Path place) {
        try {
            Files.createDirectories(place);
        } catch (IOException _) {
            throw Reason.PLACE_NOT_USABLE.of(place);
        }
    }

    /// Takes the place for this application until the returned channel closes.
    static FileChannel take(Path place) {
        try {
            var channel = FileChannel.open(place.resolve(TAKEN), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            if (isFree(channel)) {
                return channel;
            }
            channel.close();
        } catch (IOException _) {
            throw Reason.PLACE_NOT_USABLE.of(place);
        }
        throw Reason.ALREADY_STARTED_ELSEWHERE.of(place);
    }

    static boolean isFree(FileChannel channel) throws IOException {
        try {
            return channel.tryLock() != null;
        } catch (OverlappingFileLockException _) {
            return false;
        }
    }

    static void release(FileChannel taken) {
        try {
            taken.close();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /// Notes the stop in the journal file, so the next start knows that no crash ended this run.
    @Requirement({ R6_1, R6_2, R6_4 })
    static void stop(RunningDatabase running) {
        running.work().stop();
        try {
            if (running.database().hasStorage()) {
                JournalFile.in(running.database().place().orElseThrow()).append(Entry.of(JournalFile.STOP));
            }
        } catch (IOException _) {
            throw Reason.STORAGE_FAILED.of();
        } finally {
            running.release().run();
            running.database().stopped();
            RunningDatabases.stopped(running);
        }
    }

    @Requirement({ R5_1, R5_2, R5_3, R5_5, R5_6, R5_7, R7_4 })
    static void copy(RunningDatabase running, Path place) {
        if (Files.exists(place) && !(Files.isDirectory(place) && isEmpty(place))) {
            throw Reason.PLACE_TAKEN.of(place);
        }
        var existed = Files.exists(place);
        create(place);
        var confirmed = running.work().betweenConfirmations(() -> Change.whole(running.definitions(), running.storedRows()));
        try {
            Files.createFile(place.resolve(COPY_UNFINISHED));
            JournalFile.in(place).write(List.of(new Entry(JournalFile.CHANGE, confirmed.encoded()), Entry.of(JournalFile.STOP)));
            Files.delete(place.resolve(COPY_UNFINISHED));
        } catch (IOException failure) {
            removeWritten(place, existed);
            throw Reason.COPY_FAILED.of(place, failure.getMessage());
        }
    }

    /// A failed copy leaves nothing behind; only a place that existed before stays, empty as it was.
    static void removeWritten(Path place, boolean existed) {
        var written = new ArrayList<>(List.of(place.resolve(COPY_UNFINISHED), place.resolve(JournalFile.NAME),
                place.resolve(JournalFile.NAME + JournalFile.UNFINISHED)));
        if (!existed) {
            written.add(place);
        }
        try {
            for (var path : written) {
                Files.deleteIfExists(path);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
