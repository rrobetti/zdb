## Capability
- name: `transactions`
- kind: new
- goal: the application groups changes into a unit of work that takes effect as a whole or not at all
- responsibility: apply all changes of a unit of work or none, and hide unfinished changes from other units of work

## Actors
- primary: the application
- supporting: `recovery` — capability `recovery`; a confirmed change survives a crash
- supporting: Apache Derby's tests — external; the reference answer for every statement of this capability

## Main scenario
1. `choose-confirmation` — the application switches off for its session that every statement confirms itself. (optional; without it every statement is its own unit of work)
2. The application changes definitions and rows through `schema` and `rows`; the system starts a unit of work with the first statement and keeps every change in it.
3. `set-savepoint` — the application names a point inside the unit of work. (optional)
4. `undo-to-savepoint` — the application undoes the changes made since a savepoint; earlier changes of the unit of work stay. (optional)
5. `release-savepoint` — the application gives up a savepoint it no longer needs. (optional)
6. `lock-table` — the application reserves a table for itself until the unit of work ends. (optional)
7. `confirm-work` — the application finishes the unit of work.
8. The system makes every change of the unit of work visible to all other units of work at once and hands it to `recovery` as confirmed; the next statement starts a new unit of work. There is no result beyond success.

Further operations: `undo-work` — the application gives up the unit of work, the system undoes every change in it; `choose-isolation` — the application asks for the isolation level of its session.

## Inputs
- confirmation choice: on or off; required; invalid when: neither
- savepoint name: a name; required; invalid when: Derby rejects the same name in the same place
- table to lock: the name of a table and a mode, share or exclusive; required: both; invalid when: the table does not exist
- isolation level: one of read uncommitted, read committed, repeatable read, serializable; required; invalid when: it is not read committed

An invalid input is rejected with the error Derby's tests record for it.

## Extensions
- 2a. Another unit of work is changing data -> the unit of work waits; only one unit of work changes data at a time.
- 2b. The wait exceeds 60 seconds -> the system rejects the statement with Derby's lock-timeout error; the unit of work stays open and the application may retry.
- 2c. A statement fails -> the system undoes that statement only; the earlier changes of the unit of work stay.
- 2d. Another unit of work reads while this one changes data -> it does not wait for the writer role and sees only confirmed changes; a second look may show newer confirmed changes. Capturing a view can wait for publication.
- 2e. The unit of work reads what it changed itself -> it sees its own unfinished changes.
- 4a. No savepoint of that name exists -> rejected as Derby does.
- 5a. No savepoint of that name exists -> rejected as Derby does.
- 6a. Exclusive mode -> the unit of work becomes the one that changes data until it ends; readers do not wait for this role.
- 6b. Share mode -> accepted, no effect.
- 6c. A question marks its rows for a later change -> as 6a.
- 7a. Nothing was changed -> success, nothing happens.
- 7b. `recovery` cannot make the changes durable -> the system does not confirm; the response is `recovery`'s to state.
- *a. `choose-isolation` with read committed -> success; with any other level -> rejected as not supported.
- *b. The application stops, or its session ends, before the unit of work finishes -> every change in it is undone and leaves no trace.
- *c. `undo-work` or `confirm-work` is repeated with no unit of work open -> success, nothing happens.
- *d. The application or an agent reads the current locks and the running units of work from Derby's built-in tables for them. This is a question asked through `query`.

## Lifecycle
- A unit of work starts with the first statement after the session began or the previous unit of work ended. It is reused by every statement of the session until `confirm-work` or `undo-work` ends it, or the session ends. While every statement confirms itself, a unit of work lasts one statement.
- A savepoint starts with `set-savepoint` and ends with `release-savepoint`, with an `undo-to-savepoint` to an earlier savepoint, or with the unit of work.
- The reservation of the writer role starts with the first change, an exclusive `lock-table` or a marking question, and ends with the unit of work.

## Entities
- UnitOfWork
- Savepoint

## Out of scope
- units of work that span zdb and another system, confirmed in two phases — dropped; not reachable through statements
- isolation levels other than read committed — one level keeps zdb small
- several units of work changing data at the same moment, and with it lock waits per row and deadlocks — dropped for one writer at a time
- blocking readers on the writer role — readers can still wait for snapshot capture or publication, but not for an exclusive table lock or the journal write
- making confirmed changes durable — owned by `recovery`

## Decisions
- record: one isolation level, read committed _(rejected: Derby's four levels — the most to build; serializable as the only level — more waiting, and Derby's tests at its default level may answer differently)_
- record: only one unit of work changes data at a time, others wait; readers do not wait for the writer role _(rejected: locks per row with waiting, timeout and deadlock detection as in Derby; rejecting the second writer at once)_
- record: a waiting writer is rejected after 60 seconds with Derby's lock-timeout error _(rejected: waiting until the writer finishes — one writer that never finishes blocks all others)_
- record: a unit of work starts and ends as in Derby: every statement confirms itself unless the application switches that off _(rejected: always explicit confirmation — differs from Derby's default, and a forgotten confirmation loses changes)_
- record: asking for another isolation level is rejected _(rejected: accepting it without effect — answers would differ from Derby's without warning; no statement for it at all)_
- record: an exclusive table lock and a marking question reserve the writer role; a share lock has no effect _(rejected: blocking readers as in Derby; dropping explicit locks)_
- record: savepoints, explicit table locks and the built-in tables for locks and running units of work are kept _(rejected: dropping them)_

## Open issues
- can the application change the 60-second limit, as it can in Derby?
- what do the built-in tables for locks show when there are no locks per row: only the writer role and explicit table locks?
- Derby's tests with two sessions expect lock waits, timeouts and deadlocks that one writer at a time does not produce. Are they left out of the reference, or adapted?
- `schema` already relies on a UnitOfWork that undoes definitions. Does a savepoint also undo definitions made after it?
