# Lib4GZ backend

The server for Lib4GZ, a learning platform for small teaching groups. Kotlin, Spring Boot
3.5, Java 21, Gradle, Postgres on Supabase, deployed to Google Cloud Run.

What the product does: `../docs/README.md`. Contract with the frontend: `../CLAUDE.md`, and
each game's in `../contracts/`.

## Run

- `./deploy/run-local.sh` pulls the secrets from Google Secret Manager and runs `bootRun` on
  `:8080`. It needs `gcloud auth login` with access to project `library4gz`, and no file.
- Or copy `.env.example` to `.env`, fill it in, and run `./gradlew bootRun`. `.env.example`
  explains every variable. Never commit `.env`.
- The servlet context-path is `/api`, so endpoints are `http://localhost:8080/api/v1/...`.
- With `MAIL_PROVIDER` unset, one-time codes are printed to the console, not emailed.
- `bootRun` connects to the real Supabase database and applies pending migrations to it.
- Tangerine Fisher's rooms need two processes, as in production: the main one on `:8080` with
  `FISHER_LIVE_URL=ws://localhost:8081`, and a second `bootRun` on `:8081` with
  `FISHER_LIVE_ENABLED=true` and `SERVER_PORT=8081`, both on the same `.env`. Without the first
  variable Open room answers 503. The IntelliJ configurations in `.run/` start them: "Lib4gz main",
  "Lib4gz live" and "Lib4gz main + live" for both. They hold no secret; `.env` gives both the
  database and the token key. On the real database a room is real: students of that course can
  join it.

## API reference

Generated from the controllers; there is no hand-written API document. With
`API_DOCS_ENABLED=true` (set by `run-local.sh` and `.env.example`, never in production):
`http://localhost:8080/api/swagger-ui.html`, JSON at `/api/v3/api-docs`.

## Verify

- `./gradlew test` runs everything and touches no database. The two tests that boot the
  whole application read the same settings as the app, so the required variables must come
  from `.env` or the shell (`./deploy/run-local.sh test` supplies them).
- `./gradlew test --tests "com.example.lib4gz.auth.service.AuthServiceImplTest"` runs one class.
- A new migration needs the check in `src/main/resources/db/migration/CLAUDE.md`.
- `scripts/fisher-local.sh` starts the built jar as the main and the live server on the local
  throwaway Postgres only, for Tangerine Fisher's load test (`scripts/fisher/`); how to run it is
  in `fisher/CLAUDE.md`. It is the one way to start the application in local work without the real
  database.
- `scripts/check-docs.sh` fails when a `CLAUDE.md` names a file that no longer exists, and
  lists folders whose code changed without their doc.
- Tests cover `auth`, `common`, `race`, `fisher` and freshness. Besides freshness, `courses` has
  tests only for the enrollment page, enrollment Remove, who the bell tells and when it forgets, the course read's pending count, the
  invite link and their routing, and the photo marks of its deletes (the page's SQL and the
  invite link's writes only in the migration check). `exercise` has tests
  for saving answers, hand-in, a teacher's mark and comment, marks by a question's key (two writes at once
  only in the migration check), Open answer and its photos (the locks and the photo SQL
  only in the migration check), who receives a question's right option, none for other status transitions, the lesson submissions
  read only for that and its photos (migration check), who may write and read a lesson review (its SQL and
  two writes at once only in the migration check), and who may call the reviewing reads of lessons,
  students, questions and answers, whose marks a student's own counts are (what they count only in the
  migration check), and who the bell tells. The bell's SQL, its two deletes included, is covered only in
  the migration check. Any other change
  is not verified by `./gradlew test`; say so instead of reporting it checked.
- No test sets `STORAGE_PROVIDER` or `application.storage.provider` to `r2` in a context that
  loads `application.yaml`: it imports `.env`, which holds the real R2 values. `common/storage/`
  tests build `R2ObjectStorage` with dummy values and only sign.

## Map

Feature packages live under `src/main/kotlin/com/example/lib4gz/`, each with
`controller / service / repo / model/{entity,mapper,payload}`. Every folder below has its
own `CLAUDE.md`, which loads when you open a file there. Read it before changing that folder.

| Folder | Owns |
| --- | --- |
| `auth/` | Accounts, sign-in, sign-up, own profile |
| `courses/` | Courses, enrollment, modules, lessons, summaries, syllabus, progress |
| `exercise/` | Exercises, questions, submissions, teacher review read, a teacher's review of a student's lesson, the reviewing reads, Open answer photos and the sweep that deletes them |
| `race/` | Lightning Kart and the course's game questions: the bank every game draws from, dealt and checked races, results, leaderboard, gold, the racer's look per course, Lucky Draw and the items a person owns |
| `fisher/` | Tangerine Fisher, the live quiz game: a course's quizzes and their questions over REST; rooms opened, closed and read over REST, the saved rankings, and the saves a live server makes; the live server's connections and rooms (`fisher/live/`) |
| `common/` | Ids, expand tokens, exceptions and the error body |
| `common/notification/` | Telling people things: mail and its providers, and the bell: its lines, announcements and the clean-up of old lines |
| `common/freshness/` | Cache tokens bumped from entity writes |
| `common/storage/` | Where uploaded files live: the `ObjectStorage` seam, Cloudflare R2 |
| `common/media/` | Proving an upload is a clean photo; the new JPEG written from its pixels |
| `common/config/security/` | `security.json`, the token filter, `X-User-Id` |
| `src/main/resources/db/migration/` | Flyway migrations and how to check one |
| `deploy/` | Cloud Run deploy, secrets, local run with real secrets |

Design documents for work in this repository alone live in a plans folder at the root; a plan
is deleted when its work is done and its lasting rules have moved to a module `CLAUDE.md`.
`.claude/skills/check-boilerplate/SKILL.md` scans for repeated patterns.

## Rules that cross modules

- An entity change ships with a migration. So does a new or renamed enum value.
- Authorize inside the service, before any write, with
  `enrollmentService.isTeacherInCourse()` or `isEnrolledInCourse()`.
- Take the caller's id from `@RequestHeader(PZRequestHeader.USER_ID)` in every controller.
- Throw the exceptions in `common/exception/`; never build an error response in a service.
  The message is shown to the person.
- Wrap blocking JPA work in `Mono.fromCallable { }.subscribeOn(Schedulers.boundedElastic())`.
  `@Transactional` does not cover it; use `transactionTemplate.execute` inside the callable.
- Signal a missing row with `.orElseThrow { ResourceNotFoundException(...) }`.
- New entity ids come from `IdGenerator.generate("<prefix>")`. Never raw UUIDs.
- Soft delete with `@SQLDelete` plus `@Where(clause = "deleted_at IS NULL")`. The entities
  that are hard-deleted instead are named in each module's `CLAUDE.md`.
- To make a route public or role-restricted, edit `src/main/resources/security.json`.
- Optional data on a read goes behind an `?expand=` token, not a new endpoint.
- Never bump a freshness token by hand.
- One build runs as two servers. With `FISHER_LIVE_ENABLED=true` the process serves
  Tangerine Fisher's live endpoint and nothing else: every other address answers 404 and no
  `@Scheduled` method runs (`SchedulingConfig` in `Lib4gzApplication.kt`). A new job runs on
  the main server only unless that is changed on purpose.

## Before you finish

- `./gradlew test` passes.
- The `CLAUDE.md` in every folder you changed still tells the truth, and
  `scripts/check-docs.sh` is clean.
- `../docs/` is updated if a user-visible feature changed.
- No commit, push, or deploy unless the user asked for one.
