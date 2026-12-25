# migrations

Flyway owns the schema: `V<n>__<what>.sql`, applied on boot. JPA runs with
`ddl-auto=validate`, so Hibernate never changes the database and refuses to start when an
entity and its table differ.

## Rules

- Every entity change ships with a new migration: a column added, renamed, retyped or
  dropped.
- A value added to or renamed in an `@Enumerated(EnumType.STRING)` enum also needs one.
  Each enum column has a `<table>_<column>_check` constraint, and `validate` does not check
  it. Copy `V2__rename_otp_purpose_email_change_to_email_verification.sql`.
- Never edit a migration that has been deployed. Add the next version: one more than
  the highest number in this folder.
- Write a migration so it is safe on a database baselined at V1, which is only assumed to
  match it: guard each change with `IF EXISTS`, as V2 and V3 do.
- Every new table turns row level security on, never `FORCE` and with no policy, in the
  migration that creates it, as V10 and V11 do. `RowLevelSecurityDatabaseTest.kt` in the
  check below fails when a table of the schema has it off or forced, when a table carries a
  policy, and when the schema holds a view, materialized view or foreign table.
- `spring.flyway.postgresql.transactional-lock: false` in `application.yaml` lets a
  migration alter `flyway_schema_history`, and puts a migration and its history row in one
  transaction. Removing it makes V12 fail on every fresh database. It needs a direct or
  session-mode connection to the database, never a transaction-mode pooler.
- A migration that alters a table the live site uses holds that table locked until it
  commits. Apply one at a quiet hour and from a stable connection.

## Gotchas

- `./gradlew bootRun` connects to the real Supabase database and applies any pending
  migration to it at startup.
- `./gradlew test` touches no database, so it does not check a migration.
- A migration can hold a one-time change of data: `V9__race_gold.sql` pays gold for every
  race result saved before it. Such a file must reach a database only together with the
  code of its release, so no `bootRun` while it waits on disk. Before a release,
  only a migration that leaves the deployed server working sits in this folder: it moves no data
  that server reads or writes, and adds only what that server's writes still satisfy: an empty
  table, a column that takes null or has a default, a check constraint on such a new column, an
  index, row level security on a table that server does not use (V10, V11), or row level security
  not forced on every table the server's role owns, which leaves that role outside it (V12).
  `V9__race_gold.sql` is here because it has already run on the real database; it must never be
  edited. A statement that pays or moves data waits in the pending-migrations
  folder under `plans` until the release. `V13__race_gold_catch_up.sql` and
  `V14__race_looks_copy.sql` came from there with the release of Lightning Kart's gold, Garage
  and Lucky Draw: each ran once, and neither is ever edited or run by hand.
- `V15__fisher.sql` creates Tangerine Fisher's four tables and is deployed. Never edit it:
  a later schema change is a new migration, V16 or higher. The comments inside V15 are frozen
  with it and two are out of date: its header says the server reads none of it, and the
  `fisher_game_players` comment says a watching host has no row. The rules are in
  `fisher/CLAUDE.md`.
- `V21__answer_marks_and_lesson_reviews.sql` gives `student_answers.answered_at` a default: a
  server older than V21 inserts answers without that column, so rolling back to one needs it.
- V21 and `V22__open_answer_rows.sql` are deployed. Never edit them. V22's header, which says it waits
  outside this folder, is out of date and frozen with it. Never run V22 by hand: it sets `answered_at` to 0
  on every handed-in answer, so work that waits for a mark would stop waiting.
- A migration that a local `bootRun` has applied to the real database counts as deployed:
  never edit it afterwards.
- The check below refuses to migrate unless the datasource Spring resolved is on localhost or
  127.0.0.1 (`MigrationCheckGuard.kt`). It also runs `race/service/RaceDatabaseTest.kt`,
  `fisher/service/FisherDatabaseTest.kt`, `fisher/live/FisherLiveDatabaseTest.kt`,
  `auth/service/RefreshTokenDatabaseTest.kt`, `courses/service/EnrollmentDatabaseTest.kt`,
  `courses/service/InviteDatabaseTest.kt`, `courses/service/InviteServiceDatabaseTest.kt`,
  `exercise/repo/StudentAnswerDatabaseTest.kt`, `exercise/repo/AttachmentDatabaseTest.kt`,
  `exercise/repo/AttachmentReadDatabaseTest.kt`, `exercise/repo/AttachmentDeleteDatabaseTest.kt`,
  `exercise/repo/AnswerMarkDatabaseTest.kt`, `exercise/repo/LessonReviewDatabaseTest.kt`,
  `exercise/repo/ReviewReadDatabaseTest.kt`, `exercise/repo/DeleteLockDatabaseTest.kt`,
  `common/notification/inbox/InboxDatabaseTest.kt` and
  `common/notification/inbox/InboxEventsDatabaseTest.kt`, which write rows, and
  `RowLevelSecurityDatabaseTest.kt`, which reads the catalog.
- The check below proves the entities match the tables. It does not prove a changed check
  constraint: read that one by eye.
- Every unique constraint on Supabase carries a Hibernate-generated name (`uk...`), not the
  `<table>_<columns>_key` name in V1. Find one by its table and columns in `pg_constraint`,
  as V4 does. Primary key, foreign key and check constraint names match V1.

## Verify a new migration

Against a throwaway Postgres, never Supabase:

```
docker run -d --name pg -e POSTGRES_PASSWORD=pg -p 55432:5432 postgres:17
MIGRATION_CHECK=true MIGRATION_SCHEMA_CHECK=validate \
  SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:55432/postgres \
  SPRING_DATASOURCE_USERNAME=postgres SPRING_DATASOURCE_PASSWORD=pg ./gradlew test --rerun-tasks
```

Run it twice: once on an empty database, where V1 runs, and once on a database already
holding the deployed migrations, where only the new one runs.
