# zdb

Embedded relational database for Java: one 355 kB jar, no dependencies, in memory or on disk.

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
- Primary/unique constraints and SQL indexes provide incrementally maintained
  physical access for equality and ordered predicates; unsupported predicate
  combinations retain full-table execution with the original WHERE check.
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

See [how ZDB reads and changes rows](briefs/incremental-storage.md) for
locking, pages, and the journal.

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
| Size of `zbo/zdb.jar` | 355 kB (354,901 bytes) |
| Sources | 96 files, about 12,000 lines |
| Compile and package | under 1 second |
| Full build with the 17 test classes | about 6.5 seconds |

Measured on Linux with Java 25 and 9 cores, as the wall-clock time of `zb`.

---

zdb was created live during the [airhacks.live](https://airhacks.live) workshop [LLM-Assisted Legacy System Migration to Modern Java](https://workshops.adam-bien.com/llm-assisted-legacy-system-migration-to-modern-java.htm) on Thursday, December 17th, 2026.

In-person workshops are also held at Munich Airport (MUC) through [airhacks.university](https://airhacks.university).
