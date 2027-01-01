# zdb

Embedded relational database for Java: one 365 kB jar, no dependencies, in memory or on disk.

zdb runs in the application's process, without a server. The application reaches it through JDBC or zdb's own sessions and works on its data in a subset of Derby's SQL, in transactions whose committed changes survive a crash.

The vision: zdb is the memory of an agent such as [zsmith](https://github.com/AdamBien/zsmith). The agent already speaks SQL, so it needs no memory API: it reads the schema from the system tables and writes its queries on the fly. zdb also suits other applications that keep small relational data in their own process, such as an issue tracker.

zdb is built from specs, with [Apache Derby](https://db.apache.org/derby/) as the behavioral reference: every supported statement is specified to return the result Derby's tests record or expect. Derby's ideas and code are reused where they fit a spec. The specs, and the sections below that come from them, say *unit of work* for a transaction, *confirmed* for committed and *built-in tables* for system tables.

## Example

The driver registers itself; the application needs only a JDBC URL:

```java
try (var connection = DriverManager.getConnection("jdbc:zdb:memory:notes;create=true")) {
    try (var statement = connection.createStatement()) {
        statement.executeUpdate("CREATE TABLE NOTES (ID INT NOT NULL PRIMARY KEY, NOTE VARCHAR(200))");
    }
    try (var insert = connection.prepareStatement("INSERT INTO NOTES VALUES (?, ?)")) {
        insert.setInt(1, 1);
        insert.setString(2, "zdb runs in the application");
        insert.executeUpdate();
    }
    try (var select = connection.prepareStatement("SELECT ID, NOTE FROM NOTES WHERE ID = ?")) {
        select.setInt(1, 1);
        try (var rows = select.executeQuery()) {
            while (rows.next()) {
                IO.println(rows.getInt("ID") + " " + rows.getString("NOTE"));
            }
        }
    }
}
```

## Use

Put `zdb.jar` on the application's class path.

### JDBC

The URL follows Derby's shape with zdb's prefix:

| URL | Database |
|---|---|
| `jdbc:zdb:memory:<name>` | an in-memory database with that name |
| `jdbc:zdb:<path>` | a database stored at that path |
| `…;create=true` | creates the database when it does not exist |

- A connection starts the database when it is not running. Without `create=true`, a database that does not exist is rejected with Derby's error `XJ004`.
- A database outlives its connections. When the application ends, zdb stops the databases that connections started; an in-memory database is discarded.
- All attributes except `create=true` are ignored, including `shutdown`, `user` and `password`.
- A connection supports prepared statements, batches, transaction control (`setAutoCommit`, `commit`, `rollback`), savepoints and named cursors.
- `BLOB` and `BINARY LARGE OBJECT` values can be written with `setBytes` and read with `getBytes` or `getBlob`. BLOB keys, indexes and comparisons are not supported; other binary SQL types are not yet supported.
- `getMetaData()` describes tables, columns, primary keys, indexes and schemas.
- An error carries Derby's SQL state and text.

[`zdbJdbcDemo`](zdbJdbcDemo) is a runnable script with more statements.

### Sessions

The application starts a database, opens a session on it and sends statements:

```java
var databases = new Databases();
var database = databases.startDatabase(Path.of("data")).running();
var session = Sessions.openSession(database);

Sessions.runStatement(session, "CREATE TABLE NOTES (ID INT NOT NULL PRIMARY KEY, NOTE VARCHAR(200))");
Sessions.runStatement(session, "INSERT INTO NOTES VALUES (?, ?)", 1L, "zdb runs in the application");
var answer = Sessions.runStatement(session, "SELECT ID, NOTE FROM NOTES WHERE ID = ?", 1L);
// answer.columnNames() -> [ID, NOTE], answer.rows() -> [[1, zdb runs in the application]]

Sessions.closeSession(session);
databases.stopDatabase(database);
```

`Databases` is in `airhacks.zdb.recovery.boundary`, `Sessions` in `airhacks.zdb.sessions.boundary`. A database started with a name instead of a path (`startDatabase("scratch")`) is in-memory. A JDBC URL also reaches a running database that was started this way.

[`zdbDemo`](zdbDemo) is a runnable script with more statements.

## Observability

zdb emits JDK Flight Recorder events under the category `zdb`. It starts no recording itself: any recording of the application's process holds them.

```
java -XX:StartFlightRecording=filename=app.jfr,settings=profile -cp zdb.jar App.java
jfr print --events 'airhacks.zdb.*' app.jfr
```

| Event | When | Fields |
|---|---|---|
| `airhacks.zdb.sessions.Statement` | a session or a JDBC connection ran a statement or opened a named cursor | `database`, `kind`, `rows`, `outcome`, `sqlState` |
| `airhacks.zdb.sessions.StatementText` | as `Statement`, but **off by default** | `database`, `kind`, `outcome`, `sqlState`, `sql` |
| `airhacks.zdb.recovery.Confirmation` | a commit wrote its changes to disk | `database`, `bytes`, `outcome` |
| `airhacks.zdb.recovery.Start` | a database on disk started | `database`, `note`, `entries`, `bytes`, `outcome`, `sqlState` |
| `airhacks.zdb.recovery.Usage` | every 10 s for each running database, on disk or in memory | `database`, `tables`, `rows`, `openUnits`, `oldestUnitAge`, `undoSteps` |

- `outcome` is `success`, `rejected` with Derby's SQL state, or `failed`.
- Except for `StatementText`, an event holds no SQL text, no values and no error text, because a recording is handed around. `kind` is the first word of the statement, such as `SELECT`, and the stack trace leads to the code that sent it. `database` is the path or the name of the database.
- The JDK records the wait of one writer for another as `jdk.JavaMonitorWait` on `RunningWork`, by default from 20 ms on.
- A custom runtime image needs the module `jdk.jfr` beside `java.sql`.

### Memory usage

The JDK records the heap, `Usage` tells which database fills it. A recording can shorten the period:

```
java '-XX:StartFlightRecording=filename=app.jfr,settings=profile,+airhacks.zdb.recovery.Usage#period=1s' -cp zdb.jar App.java
jfr print --events Usage,GCHeapSummary app.jfr
```

- `tables` and `rows` are committed. `rows` counts what is held in memory, whether or not the table still exists.
- `openUnits` are transactions neither committed nor rolled back. A steady rise points to connections that are not closed.
- `undoSteps` are the changes these transactions can still undo. Each keeps an earlier state in memory.

### SQL statements and slow queries

`StatementText` records each statement as the application sent it. A recording switches it on; the `+` is required:

```
java '-XX:StartFlightRecording=filename=app.jfr,settings=profile,+airhacks.zdb.sessions.StatementText#enabled=true' -cp zdb.jar App.java
```

With a threshold it becomes a slow-query log, here for statements that take 20 ms or longer:

```
java '-XX:StartFlightRecording=filename=app.jfr,settings=profile,+airhacks.zdb.sessions.StatementText#enabled=true,+airhacks.zdb.sessions.StatementText#threshold=20ms' -cp zdb.jar App.java
```

It can also be switched on in a running application, without a restart:

```
jcmd <pid> JFR.start name=sql settings=none '+airhacks.zdb.sessions.StatementText#enabled=true' filename=sql.jfr
jcmd <pid> JFR.stop name=sql
jfr print --events StatementText sql.jfr
```

- **The recording then holds data.** Values written into a statement are recorded: `VALUES (1, 'secret')` puts `secret` into the file. Values passed for `?` marks are not.
- While one recording has `StatementText` on, every other recording of the same process receives it too.

## SQL subset

A statement is in the subset when Derby supports it and Derby's tests answer it, unless building it costs more than its use justifies. That covers the SQL:1999 and later statements that Derby supports, and Derby's own features such as indexes.

The reference is Derby's tests: their recorded outputs and the results their test classes expect. The supported statements are not listed yet.

<!-- sbce:generated:start: projection of the specs; do not edit; `apply` regenerates from the system doc + per-BC package docs -->
> Keep an application's relational data inside the application itself, defined, changed and queried in a small SQL subset, in isolated all-or-nothing units of work whose confirmed changes survive a crash.

**Vision:** An agent stores and recalls what it knows with nothing but the SQL it already knows.

## Capabilities
- **schema**: keep every definition the application makes and answer what exists and how it is defined through built-in tables · [`spec`](src/main/java/airhacks/zdb/schema/package-info.java)
- **rows**: add, change and remove rows and keep every row in line with the definition of its table · [`spec`](src/main/java/airhacks/zdb/rows/package-info.java)
- **query**: answer a question in the SQL subset with the rows that Derby gives for the same statement · [`spec`](src/main/java/airhacks/zdb/query/package-info.java)
- **transactions**: apply all changes of a unit of work or none, and hide unfinished changes from other units of work · [`spec`](src/main/java/airhacks/zdb/transactions/package-info.java)
- **recovery**: keep every confirmed change on host storage and restore the last confirmed state when the application starts the database · [`spec`](src/main/java/airhacks/zdb/recovery/package-info.java)
- **sessions**: give the application a session on a running database that takes every statement of the SQL subset, keeps its state between statements, and answers each statement in one shape · [`spec`](src/main/java/airhacks/zdb/sessions/package-info.java)
- **jdbc**: give the application a connection for a connection address that starts the named database when needed and exposes everything zdb offers through the standard database interface of the platform · [`spec`](src/main/java/airhacks/zdb/jdbc/package-info.java)

## Components
<!-- projection of the system doc's ## Components wiring; edges = declared calls; never inferred from code -->
```mermaid
flowchart TD
    schema --> transactions
    transactions -. reads definitions .-> schema
    transactions --> recovery
    transactions --> configuration
    rows --> schema
    rows --> transactions
    rows --> query
    query --> schema
    query --> rows
    query --> transactions
    recovery --> schema
    recovery --> rows
    recovery --> transactions
    sessions --> schema
    sessions --> rows
    sessions --> query
    sessions --> transactions
    sessions --> recovery
    jdbc --> recovery
    jdbc --> sessions
    jdbc --> schema
```

An arrow reads "may call".
<!-- sbce:generated:end -->

## Invariants

- Every request is a statement in the SQL subset.
- Every statement in the subset is one Derby supports; zdb adds no syntax of its own.
- No row violates a constraint its table defines.
- A confirmed change survives a crash; an unconfirmed one leaves no trace.
- Defining, changing or removing a table or view belongs to its unit of work and is undone with it.

## Out of scope

- Conformance to a whole SQL standard: the subset is what Derby supports and tests, and zdb stays small.
- Stored logic: procedures, functions and triggers are not supported; logic stays in the application.
- Remote access: the only client is the application in whose process zdb runs.
- Users and permissions: whoever runs the application may do everything.
- Derby compatibility: existing Derby databases, the DRDA protocol and Derby clients are not served. Derby is the reference for answers only.

## Status

All seven capabilities are implemented. Every spec statement has a test except the six below.

| Capability | Open statement | Why |
|---|---|---|
| `schema` | R12.1 | the definition-as-statement feature is deferred by spec decision D3 |
| `rows` | R9.1, R9.2 | rows of temporary tables: a temporary table can be declared, but not yet filled or read |
| `recovery` | R1.9 | a database stored by an older version: this is the first version |
| `recovery` | R5.7 | a storage failure in the middle of a backup copy cannot be forced from a test |
| `sessions` | R8.3 | removal of temporary tables at close cannot be observed until `rows` R9 is closed |

Run a `test/<Capability>Pending.java` file directly to see the open statements of its capability.

Known limits:

- zdb's answers and error codes follow Derby's sources and tests, but are not yet checked against a running Derby.
- Every commit writes all rows of each changed table, and every query scans whole tables; zdb suits small data for now.
- Unsupported JDBC requests (stored logic, scrollable result sets, foreign-key metadata) are rejected with `SQLFeatureNotSupportedException`.
- A query returns every integer value as `BIGINT`, whatever the declared type of its column.

## Conventions

- `version.txt` holds the version as `YYYY.MM.DD.NN` without a trailing newline; `zbump` sets it in the same commit as the change.
- A push to `main` builds the jar and publishes it as a GitHub release tagged `v<version>.<run number>`.
- The manually started `Publish to Maven Central` workflow uploads `com.airhacks:zdb` in the version from `version.txt`; the upload is released in the Central Portal by hand.
- A spec statement without a test is listed in a `test/<Capability>Pending.java` file, which is outside the test run, never left out silently.

## Prerequisites

Java 25+, [zb](https://github.com/AdamBien/zb), [zunit](https://github.com/AdamBien/zunit)

## Build and test

```
zb
```

`zb` compiles the sources, packages `zbo/zdb.jar`, and runs the zunit tests as its post-build hook.

| | |
|---|---|
| Size of `zbo/zdb.jar` | 365 kB (365,020 bytes) |
| Sources | 101 files, about 12,500 lines |
| Compile and package | under 1 second |
| Full build with the 17 test classes | about 6.5 seconds |

Measured on Linux with Java 25 and 9 cores, as the wall-clock time of `zb`.

## Profiling

`zprofile` from [zround](https://github.com/AdamBien/zround) shows which methods of zdb cost the most time and memory. It records a workload of [`zdbBench`](zdbBench) with JDK Flight Recorder and needs a built `zbo/zdb.jar`:

```
zprofile "insert, each confirmed" --seconds 5
```

The first rows of its table:

```
method                                        own time  with calls  allocation
Row.key                                            47%         47%         54%
Changes.requireDistinct                            22%         69%         20%
Changes.references                                  9%          9%          6%
```

- `own time` is the time in the method itself and in the JDK methods it called, `with calls` adds the zdb methods below it, and `allocation` is its own share of the allocated bytes.
- The shares refer to the samples that saw zdb, so they rank the methods of one recording and do not tell whether zdb became faster.
- Waiting and native calls, such as writing to disk, are not sampled.

It also reads the recording of an application, such as the `app.jfr` from [Observability](#observability):

```
zprofile app.jfr
```

`./zdbBench -help` lists the workloads, `zprofile -help` the options. Recordings are kept in `target/profiles`.

## Bug fixes

[zfix](https://github.com/AdamBien/zfix) proves that a test catches a bug and that the change fixes it. It compares with the last commit, and has to be on the PATH:

```
zfix
```

With a coding agent, the [`/bug-fix`](https://github.com/AdamBien/airails/tree/main/java/bug-fix) skill from [airails.dev](https://airails.dev) follows the steps below.

1. When the fix will be on a path that every statement or confirmation takes, first open a round of [Performance changes](#performance-changes), with the expectation that no metric changes. A round starts only while all tests pass, so it comes before the new test.
2. Write a test that fails because of the bug, labelled with the spec statement that the bug breaks. Without such a statement, extend the spec first.
3. Run `zfix`: the test has to fail with the zdb of the last commit, for the expected reason.
4. Make the smallest change that removes the cause.
5. Run `zfix` again: the test still fails with the zdb of the last commit, and all tests pass with the change. It exits with 0 only then.
6. End the round, if there is one, with `zround check` and a decision.
7. Commit the fix by itself, together with its test.

## Performance changes

[zround](https://github.com/AdamBien/zround) checks whether one change of zdb made it faster or smaller without making anything else worse. Its README explains the steps of a round. The scripts `zround`, `zcompare` and `zprofile` have to be on the PATH.

With a coding agent, the [`/performance-round`](https://github.com/AdamBien/airails/tree/main/java/performance-round) skill from [airails.dev](https://airails.dev) leads through a round.

```
zround start "Row key" "insert, each confirmed"
zround check
zround confirm "insert, 1000 rows"
```

- The workloads come from `zdbBench`, `./zdbBench -help` lists them.
- The log is [`benchmarks/rounds.md`](benchmarks/rounds.md). Commit it together with the change, or alone when the change is discarded.
- [What the rounds achieved](benchmarks/README.md) sums up the gains. When a kept round brings one, add it there together with the decision, and commit both with the change.
- A full `check` takes about four minutes. Leave the machine alone meanwhile.
- `confirm` measures in memory only, so it cannot settle a doubt about a persistent rate or a size. For these, run `check` again: it adds measurements.

### Before a release

```
zround release
```

- Set the version in `version.txt` first, and commit it with the change. `release` keeps the metrics as `benchmarks/<version>.tsv`: commit this file too, before the push.
- It compares zdb with the last release and with the anchor in `benchmarks/anchor.txt`, and takes about five minutes.
- Run it on the machine that measured the earlier versions, since speeds do not compare otherwise. Each file names its environment.
- When it suggests a new anchor, run `zround anchor` after the push, once the release is published.

---

zdb was created live during the [airhacks.live](https://airhacks.live) workshop [LLM-Assisted Legacy System Migration to Modern Java](https://workshops.adam-bien.com/llm-assisted-legacy-system-migration-to-modern-java.htm) on Thursday, December 17th, 2026.

In-person workshops are also held at Munich Airport (MUC) through [airhacks.university](https://airhacks.university).
