# exercise

Owns: exercises, their questions, student submissions and answers, and the teacher's
per-lesson review read.

Entry points: `service/SubmissionService.kt`, `model/entity/Exercise.kt` (the status
transitions live on `Submission`), `service/LessonSubmissionsService.kt`.

## Rules

- One submission per (exercise, student), enforced by a unique key. Saving answers is
  create-or-update and is what the student's autosave calls; it keeps one answer per
  question, and the database enforces that with a unique key on (submission, question).
- Status goes DRAFT, then SUBMITTED, then APPROVED or NEEDS_REVISION. Approve and
  request-revision are allowed only from SUBMITTED; the check is on the entity and the
  service turns a refusal into a 400. Submit is allowed from any status.
- SUBMITTED and APPROVED are what `courses/service/ProgressService.kt` counts as done. A new
  status must be placed on one side of that line, and added to the
  `submissions_status_check` constraint by a migration.
- A DRAFT write must not bump the SUBMISSION freshness token, or autosave would empty the
  teacher's cache every two seconds. `common/freshness/` enforces this.
- Access uses the same two helpers as `courses/`. The owning course is found with
  `ExerciseService.getCourseIdByExercise`, or from a loaded submission's
  `exercise.lesson.module.course`.
- Saving answers and hand-in both refuse a caller who is not `isEnrolledInCourse`, with the
  same 403 sentence; hand-in checks ownership first. A removed member keeps an INACTIVE
  enrolment and their submission, so ownership alone does not prove membership.
- A teacher sees every submission of an exercise and a learner sees only their own, from
  the same endpoint.
- `listLessonExercises` and `LessonSubmissionsService` issue a fixed number of queries.
  Do not add a per-exercise or per-submission query inside them.
- Saving answers runs in one transaction, and its number of SELECTs does not grow with the
  number of answers. Its writes are not fixed: one INSERT per new answer (and for a new submission),
  one UPDATE per answer whose text changed, none for an unchanged one. Do not add a
  per-answer read.
- Saving answers persists a new submission and new answers with `EntityManager.persist`,
  never a repository `save`: `save` reads each row by id before inserting it. New answers
  are persisted in question-id order. Changed answers are rows read in the same transaction
  and are written by the commit, with no call.
- One bad question refuses the whole save. A collision on either unique key surfaces at
  commit and `GlobalExceptionHandler` answers 409; the service does not catch or retry it.
- `Question` holds `exerciseId` as a plain id, not a relation.
- An exercise delete hides its questions in the service, in the same transaction, before
  its own delete. The course, module and lesson deletes in `courses/` reach exercises and
  questions the same way.
- Submissions and answers have no hidden flag. Every read reaches them through their
  exercise, and Hibernate puts `Exercise`'s `@Where` in the ON clause of JPQL joins too, so
  a submission under a hidden exercise drops out of progress and counts with no filter of
  its own.
- No uniqueness rule on an exercise's `order_index`. Lists order by position, then
  `createdAt`.

### Open answer

- An `OPEN_ANSWER` exercise has exactly one built-in question whose text equals the title.
  `questions` in the create request are ignored, and a title change updates that question.
  Create, update and delete of questions are refused on it.
- The type is locked both ways: no exercise becomes `OPEN_ANSWER` and none stops being one.
- Photos are on only when `settings.allowPhotos` is true. Turning it off stops new photos
  and leaves the ones handed in.

### Photos

- A photo is a `SubmissionAttachment`: PENDING (row reserved, file not stored yet), READY or
  DELETING. Rows are hard-deleted. A photo becomes READY only while its exercise is visible
  and its submission is not APPROVED. Approving leaves READY photos READY; hiding the exercise
  marks them DELETING in the same transaction. The foreign key to `submissions` has no
  `ON DELETE` action, so a hard delete of a submission fails while it has photo rows: mark
  them DELETING and let the sweep delete their objects and rows first.
- A transaction that locks more than one of exercise, submission and attachment takes them in
  that order: the exercise row (`FOR SHARE`, only while it is not deleted), then the
  submission row (write lock), then the attachment row.
  A delete hides the exercise first and marks photos after, so an upload either finishes
  before the delete and is marked, or finds the exercise hidden. Keep both halves of that.
- Photos are locked once APPROVED. Text answers are not: saving answers does not check the
  status.
- Loading a hidden exercise's submission or attachment as an entity throws or comes back
  empty: entities are final classes with no lazy proxies, and the soft-delete filter sits in
  joins. Lock or check the exercise before reading either. The sweep and the reads use
  projections for this reason.
- No storage call runs inside a transaction, anywhere.
- Upload, in order: storage off answers 503; then the exercise exists, the caller is
  enrolled, the type and `allowPhotos` allow it; then a first look at APPROVED and the limit
  of 5, before any decoding, inside one transaction (outside one, a delete committing
  between its two reads makes the second throw). The check, both transactions and `put` then run as one task on the
  scheduler `photo-check`: 2 threads, 4 queued for each, and a full queue answers 503 busy.
  Nothing of an upload after the first look runs on the shared `boundedElastic` pool.
- The first transaction persists a new submission and catches nothing: two first uploads
  racing end in the unique-key 409 from the existing handler. The second marks the row
  DELETING and throws after the commit when the exercise is gone or the work is APPROVED,
  and makes it READY through the entity, never a bulk update, so freshness sees it. A failed
  `put`, whatever it throws, marks the row DELETING and never deletes it.
- Remove acts on the caller's own READY photo only; any other state, or someone else's
  photo, answers 404 and touches no storage. It refuses APPROVED work. It checks ownership,
  not enrolment.
- Limits are kept twice: `AttachmentLimits` here and `ATTACHMENT_LIMITS` in the web app's
  attachment-limits file. `MAX_PER_SUBMISSION` (5) equals `maxPhotos`, and `MAX_BYTES` (3 MB)
  equals `maxSentBytes`; 3 MB is a third copy in `application.yaml` (multipart file 3MB,
  request 4MB). The web app's `maxEdgePx` must stay at or under `MAX_SIDE`, or larger photos are refused.
- Every `SubmissionResponse` that carries `answers` carries `attachments`: READY only, oldest
  first, each with a 6-hour view link, empty when storage is off. It is null where `answers`
  is null. Read photos only through `AttachmentReader`: one projection query for any number
  of submissions, none when storage is off or there is no submission. `presignView` is never
  called with storage off. The fixed-query rule above counts one photo query for each batch
  builder.
- Photo links reach only people who may already read the submission. A new read that shows
  one student's submission to another must leave photos out.
- Any new path that hides exercises marks their READY photos DELETING after its hide, in the
  same transaction, as the four deletes do.
- Each of the four deletes (exercise here; lesson, module and course in `courses/`) marks
  the READY photos under it DELETING in its own transaction, after the statement that hides
  the exercises, never before. The marks are native SQL through the foreign keys: a path
  through the `Exercise` entity carries its soft-delete filter and matches nothing after the
  hide. The exercise delete flushes its hide first. After the commit each delete runs one
  `AttachmentSweepJob.passAfterDelete`, which never throws.
- PENDING rows are moved only by their own upload or by the sweep's 1-hour age-out.
- `job/AttachmentSweepJob` runs every 10 minutes on the main server only, 500 rows a pass: it
  ages out PENDING rows older than 1 hour, deletes the DELETING rows' objects, then the rows.
  No transaction is open during the storage call. Storage off: nothing runs. A storage
  exception keeps every row of that call. It reads projections, never entities. The 1-hour age-out is safe
  only because `application.storage.timeout-ms` (10 seconds) caps a storage call: raising it
  toward an hour would let the age-out take a row whose `put` is still running.
- A move to DELETING by bulk update bumps no freshness token, on purpose.

## Gotchas

- Submissions, answers and attachments are hard-deleted. Exercises and questions are
  soft-deleted.
- HIDDEN questions are filtered out for learners only in
  `QuestionService.getQuestionsByExercise`. The `expand=questions` reads return every
  question to every enrolled caller.
- Saving answers does not check the status, so answers can still change after SUBMITTED or
  APPROVED, and each such save that writes an answer bumps the SUBMISSION token.
- Request-revision accepts feedback text and does not store it.

## Verify

- `./gradlew test --tests "com.example.lib4gz.exercise.*"`.
- `exercise/service/SubmissionServiceImplTest.kt` covers saving answers with mocked
  repositories and entity manager: calls on them, what is persisted and in what order, and the
  refusals; and hand-in's ownership and enrolment checks. It counts calls, not SQL.
- `exercise/repo/StudentAnswerDatabaseTest.kt` runs only inside the migration check: it proves the
  one-answer key.
- Open answer and photos: `ExerciseServiceImplTest` (the built-in question, the type lock, the photos on a lesson's list),
  `AttachmentServiceImplTest`, `AttachmentControllerTest`, `AttachmentMapperTest`,
  `AttachmentSweepJobTest` and `ExerciseDeletePhotosTest` run in plain `./gradlew test`.
  `AttachmentDatabaseTest`, `AttachmentReadDatabaseTest` and `AttachmentDeleteDatabaseTest` run
  only in the migration check: they prove the locks and the SQL of the reads and marks.
- Approve and request-revision have no test, and hand-in is tested only for who may do it. The lesson review read is tested only for its photos, in the migration check.
