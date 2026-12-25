# courses

Owns: courses, enrollment, modules, lessons, summaries, the syllabus read, resume position
and progress, and the read side of the freshness tokens.

Entry points: `service/EnrollmentService.kt` (who may do what), `service/SyllabusService.kt`
(the one read every course screen starts from), `service/ProgressService.kt`.

## Rules

- Access is decided in the service, before any write, in three tiers:
  - the course creator only: update and delete the course;
  - `isTeacherInCourse` (creator, or an ACTIVE enrollment with role TEACHER): every other
    write, and listing a course's enrollments;
  - `isEnrolledInCourse` (creator, or any ACTIVE enrollment): reading modules, lessons and
    summaries.
- PENDING, REJECTED and INACTIVE enrollments grant nothing, and only ACTIVE ones are counted as members
  or listed as the caller's courses.
- Remove (`removeEnrollment`) reads the row with `EnrollmentRepo.lockById` in one
  `transactionTemplate` block and authorizes before it writes:

  | Caller | Row | Result |
  | --- | --- | --- |
  | `isTeacherInCourse`, their own row included | any state | INACTIVE; already INACTIVE: no write |
  | the row's person, not a teacher | PENDING | the row is deleted |
  | the row's person, not a teacher | ACTIVE | INACTIVE |
  | the row's person, not a teacher | REJECTED or INACTIVE | 403, "Ask your teacher to let you back into this course." |
  | anyone else | | 403 |

  The state change is an entity write with `saveAndFlush`. Approve takes any state, INACTIVE
  included, to ACTIVE. A join-code request by someone who has a row returns that row unchanged.
- A Remove that is not refused, and a reject or an update that takes a row out of ACTIVE, call
  `NotifierService.enrollmentEnded` after the write has committed: it deletes that person's lines of the
  bell about the course. A course delete does not call it.
- A PUBLIC course lets any signed-in user read the course, its syllabus and its
  last-updates. Its modules, lessons and summaries still need an ACTIVE enrollment.
- `FreshnessService` must authorize exactly as `SyllabusService` does. If they differ,
  someone can read content they can never validate a cache for. To a caller who is neither
  the creator nor ACTIVE it answers `-1` for every type except `SYLLABUS`.
- Creating a course needs the global TEACHER role and enrolls the creator as an ACTIVE
  TEACHER. Anyone else who enrolls starts PENDING until a teacher approves, except through an
  invite link, which makes them ACTIVE at once.
- Progress is derived, never stored. A lesson is done when each of its exercises has a
  SUBMITTED or APPROVED submission from the caller; a lesson without exercises does not
  count. The only stored state is the last visited lesson, on the enrollment.
- `ProgressService.recordVisit` does nothing, without an error, when the caller has no
  ACTIVE enrollment: the client calls it on every lesson open. It reads the row with
  `EnrollmentRepo.lockByCourseIdAndUserId` and writes it in the same transaction.
- A last-visited lesson that has been deleted is returned as null, so the client never
  links to a missing lesson.
- The syllabus and the `?expand=` reads issue a fixed number of queries whatever the course
  size, except the lesson read with `expand=exercises` (Gotchas of `exercise/CLAUDE.md`). Do not add a
  per-module or per-lesson query inside them. New optional data goes behind an `expand` token, not a new
  endpoint.
- `compute*` in `ProgressService` and `is*InCourse` in `EnrollmentService` are blocking on
  purpose: they are called from inside other services' `Mono.fromCallable`.
- A delete hides its whole subtree in the service, in one `transactionTemplate` block: the
  `hide*` bulk updates of every level below run before the parent's own delete, down to
  questions and the game questions of `race/`, whether the delete starts at a course, a
  module or a lesson. Before it writes a question, each takes the rows of the exercises it hides with
  `lockForDeleteBy*` of `exercise/repo/ExerciseRepo.kt`, and hides the questions and exercises of the ids that
  answers, not of the parent. A course delete also hides the quizzes of `fisher/`, ends the course's
  unfinished Tangerine Fisher game (`FisherGameEnding.endCourse`), then hides the quizzes'
  questions, before the game questions: the lock order `fisher/` keeps. A new child table needs the `deleted_at` column, the `@Where` filter
  and a `hide*` line in each ancestor's delete. `course_invites` is the exception: it has none of
  them, and a hidden course keeps its row.
- The lesson, module and course deletes mark the READY photos under their exercises DELETING
  right after the exercises' hide, with the `markDeletingBy*` updates of
  `exercise/repo/SubmissionAttachmentRepo.kt`, in the same transaction, and run one
  `AttachmentSweepJob.passAfterDelete` after the commit. A mark placed before the hide lets a
  racing upload leave a READY photo under a hidden exercise.
- No uniqueness rule on `order_index`. Lists order by position, then `createdAt`. A reorder
  takes every visible id of the parent, rejects any other list with a 400, and rewrites the
  positions as entity writes so freshness sees them.
- `GET /v1/courses/{courseId}/enrollments` has one handler and always answers a `CursorPage`:
  a missing, empty or non-numeric `limit` gives a page of 20.
- The page is newest first by `(created_at DESC, id DESC)`, the order of the index `V16` adds.
  The teacher check runs before the cursor, `status` or `q` is read. `status` is a comma list
  of states, any case; an unknown one is a 400. `q` is trimmed, cut to 100 characters, and
  matches the user's name or email without case; `%`, `_` and `!` match themselves (`!` is the
  LIKE escape). The query is built in `repo/EnrollmentPageRepo.kt`, the user fetched with it.
- `GET /v1/courses/{id}?expand=pendingCount` sets `pendingEnrollmentCount` to the course's
  PENDING enrollments for a teacher of the course, and null for anyone else or without the
  token. `CourseServiceImpl.isTeacher` decides it from the caller's enrollment the read already
  loads, and must match `isTeacherInCourse`.
- The invite link (`InviteService`): one row per course in `course_invites`. Copy is for
  `isTeacherInCourse`, checked before the write, and the write is the one statement
  `CourseInviteRepo.copyToken`; never read the row first and then write. A link is dead when its
  token is unknown, its `expires_at` is set and not after now, or its course is hidden or gone;
  every dead link gives the same 404 sentence. The course is read through `CourseRepo.findById`.
- The preview of a link answers the course title and the creator's name, nothing else.
- Accepting a link makes the caller an ACTIVE LEARNER: a new row, or a PENDING one turned ACTIVE
  with its role set to LEARNER. ACTIVE members and the creator change nothing. REJECTED and
  INACTIVE get a 403. The link never grants TEACHER. Accept checks the link inside its
  transaction and writes through the `Enrollment` entity with `saveAndFlush`, never native SQL.
  It reads the caller's enrollment with `EnrollmentRepo.lockByCourseIdAndUserId`, a row lock held
  until its transaction ends.
  A `DataIntegrityViolationException` from the write runs the whole transaction block once more,
  as a new transaction.
- `Module` and `Lesson` carry `@DynamicUpdate`, so an update writes only the columns it
  changed. A full-row update from an entity loaded before a concurrent delete would write
  `deleted_at` back to null and bring the row back.

## Gotchas

- Summaries are hard-deleted. An enrollment is hard-deleted only when its person withdraws
  their own PENDING request, and by a course delete's JPA cascade. Courses, modules and lessons
  are soft-deleted.
- A lesson delete hard-deletes its summary through the lesson's JPA cascade. A module or
  course delete leaves its lessons' summaries in place: the lessons are already hidden when
  the cascade runs, so it finds none.
- A new child takes the highest visible position plus one, which a hidden row may also hold.
- An enroll request carries the role the client asked for, and approval does not change it.
- Looking a course up by its join code uses the same access check as reading it, so the
  lookup is refused for a PRIVATE or UNLISTED course the caller is not enrolled in. The web
  app's create form defaults to PUBLIC; the server's default is PRIVATE.

## Verify

`./gradlew test --tests "com.example.lib4gz.courses.*"`. It covers freshness, the enrollment
page and its routing, Remove (`service/EnrollmentServiceImplTest`), the course read's `pendingCount`, the photo marks of the three deletes
and their order of writes (`service/DeletePhotosTest`), and the invite link
(`service/InviteServiceImplTest`, `controller/InviteControllerRoutingTest`, and
`controller/InvitePublicRoutesTest` on the real security chain). `EnrollmentServiceImplTest` also covers who
is told of a join request and an approve, and which calls end an enrollment for the bell. `service/EnrollmentDatabaseTest`,
`service/InviteDatabaseTest` and `service/InviteServiceDatabaseTest` run only in the migration
check of `src/main/resources/db/migration/CLAUDE.md`, as does `exercise/repo/DeleteLockDatabaseTest.kt`, the
locks of the three deletes. Other enrollment, course, lesson and
progress logic has no test.
