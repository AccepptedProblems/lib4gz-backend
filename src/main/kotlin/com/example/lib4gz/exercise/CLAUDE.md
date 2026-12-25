# exercise

Owns: exercises, their questions, student submissions and answers, the teacher's
per-lesson review read, the lesson review: a teacher's one text on a student's whole lesson, and the
reviewing reads: a course's lessons, a lesson's students, one student's work, a lesson's questions and one
question's answers, for a teacher.

Entry points: `service/SubmissionService.kt`, `model/entity/Exercise.kt` (the status
transitions live on `Submission`), `service/LessonSubmissionsService.kt`.

## Rules

- One submission per (exercise, student), enforced by a unique key. Saving answers is
  create-or-update and is what the student's autosave calls; it keeps one answer per
  question, and the database enforces that with a unique key on (submission, question).
- Status goes DRAFT, then SUBMITTED, then APPROVED or NEEDS_REVISION. Approve and
  request-revision are allowed only from SUBMITTED; the check is on the entity and the
  service turns a refusal into a 400. Submit is allowed from any status.
- SUBMITTED and APPROVED are what `courses/service/ProgressService.kt` counts as done, and what
  `Submission.isHandedIn` answers, `HANDED_IN` in `service/LessonReviewService.kt` lists, and
  `HANDED_IN_WORK` in `repo/ReviewReadRepo.kt` and `StudentAnswerRepo.markByKey` name in SQL. A new
  status must be placed on one side of that line in all five, and added to the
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
- Do not add a per-exercise or per-submission query to `listLessonExercises` or `LessonSubmissionsService`.
  What the first already runs for each submission is under Gotchas.
- Saving answers runs in one transaction, and its number of SELECTs does not grow with the
  number of answers. Its writes are not fixed: one INSERT per new answer (and for a new submission),
  one UPDATE per answer whose text changed, none for an unchanged one. Do not add a
  per-answer read.
- Save, hand-in, mark, comment, photo upload and photo remove hold the submission's row lock,
  `SubmissionRepo.findForUpdate`, inside one transaction; a first save or first upload has no row to
  lock yet. The sweep, the marks of the four deletes, the row delete after a remove, and the
  `markPendingDeleting` of a failed upload or of one whose exercise is gone take no submission lock.
  Before that lock, a write that takes it reads ids by projection (`findOwner`) and the exercise, never
  a `Submission` or `StudentAnswer`: Hibernate would return the early copy unread and write its whole row back.
  Approve and request-revision read the submission unlocked, and write its row but no answer. The one
  write to answers without that lock is a key change, which holds the exercise's row for writing.
- Save, hand-in, mark and comment on a `MULTIPLE_CHOICE` exercise first hold the exercise's row
  shared, and read the questions, which hold the key, only after it. Other types take no exercise
  lock there. They chose by the type read before any lock, so under the submission's lock, before the
  answers are loaded, they read the type again (`checkType`; a save only on handed-in work, never for an
  open answer): a changed type runs the whole write once more, and a second change is a 409.
- A key is the options marked right of a question whose exercise is `MULTIPLE_CHOICE`; the same options
  under another type are no key. The key marks handed-in answers with text: at hand-in, at a save that
  changed or created them, and all of a question's when its key changes. It never marks a draft, sent-back
  work or a blank answer, and never replaces a mark whose source is TEACHER. A keyed, handed-in answer with
  text still has no mark when a teacher took back their own, or when it was handed in to a server
  older than the key's marks, until the next hand-in, change of the answer, change of the key, or change of
  the exercise's type away from `MULTIPLE_CHOICE` and back.
- `QuestionService` create and update, and an exercise update, first take the exercise's row
  `FOR UPDATE` (`lockVisibleExerciseForUpdate`), in one transaction with all they write. Any new write to
  a question's `meta` or an exercise's type must do the same and then call `followKey`.
- One bad item in a create or update of questions undoes the whole batch.
- A change of type to or from `MULTIPLE_CHOICE` sets or takes back the key's marks. It locks every
  submission of the exercise before that.
- The key compares trimmed text exactly, in Kotlin (`QuestionKey.markOf`) and in SQL
  (`QuestionKey.IS_RIGHT_SQL`): change both together.
- An answer holds its option's text, not an id. Rewording an option after hand-ins leaves those answers
  matching no option, and nothing warns the teacher. Where it was a right option of a question that still
  has a key, the key then marks them wrong, never over a mark whose source is TEACHER.
- A change of an answer's text or photos goes through `StudentAnswer.answerChanged`, which clears the
  mark and always moves `answeredAt`; the comment stays. From one blank text to another is no change
  and is not written. A photo added or removed does this on DRAFT, SUBMITTED and NEEDS_REVISION work;
  APPROVED work takes no photo change.
- `answeredAt` is what a mark is checked against. A mark is refused with 400 on work not handed in
  (NEEDS_REVISION included), then with 409 when it was sent with another `answeredAt`, then with 400 on
  an answer with neither text nor, for an open answer, a READY photo. The web app shows the answer as
  it is now only on the 409.
- Blank text is decided by `AnswerText`: `isBlank` in Kotlin, `BLANK_SQL` in native SQL.
- The web app orders two copies of an answer by `answeredAt`, then `updatedAt`: a statement that
  writes an answer past the entity must move `updated_at` forward by at least 1 ms, as
  `GREATEST(:now, sa.updated_at + 1)` in `markByKey` and `clearKeyMarks`, and a reply is mapped after the
  commit. The one exception is the second statement of `V22__open_answer_rows.sql`, which set
  `answered_at` to 0 on every answer handed in before it ran and left `updated_at`.
- Saving answers persists a new submission and new answers with `EntityManager.persist`,
  never a repository `save`: `save` reads each row by id before inserting it. New answers
  are persisted in question-id order. Changed answers are rows read in the same transaction
  and are written by the commit, with no call.
- One bad question refuses the whole save. A collision on either unique key surfaces at
  commit and `GlobalExceptionHandler` answers 409; the service does not catch or retry it.
- Which option of a question is right reaches only a teacher of its course. The stored `meta`
  holds it, so what is in a question's `meta` goes into a response two ways only: through `QuestionMapper`,
  with `forTeacher` true only after a teacher check on the question's own course, and as the option texts of
  the tally in the lesson's questions read (`optionTexts` in `ReviewReadService`), to teachers only.
  `SubmissionMapper` sends a question's text beside its answer, never its `meta`. The check is made once per
  request, except the lesson read with `questions` and `submissionCount`, which asks once in each of its two services.
- Anyone else receives each option stored as a map as its `text` alone: a new field of an option does not
  reach a learner. An option stored as a plain string passes unchanged.
- Only the `options` key of `meta` is filtered for learners (`withoutKey`): every other key reaches every
  enrolled person. A new key that holds an answer or an explanation needs its own filter.
- `listLessonExercises` also answers the lesson read in `courses/` with
  `expand=exercises,questions`.
- `QuestionKey.rightTexts` does not look at the exercise's type. It returns an empty set when an option
  is not a map, when its `isCorrect` is neither true, false nor missing, or when a right option has no text. A
  wrong option with no text changes nothing, and a right one whose text is blank is left out.
- `Question` holds `exerciseId`, and `LessonReview` holds `lessonId`, as a plain id, not a
  relation.
- A lesson review is written only for a student with handed-in work: an ACTIVE enrolment with role
  LEARNER, and a SUBMITTED or APPROVED submission on a visible exercise of the lesson. A
  blank save removes it with neither check. Whether the caller is a teacher is checked before
  anything about the student or the text.
- The only read that gives a student a lesson review takes the caller's own id and no other. The
  repository checks no access: `LessonReviewRepo.findForStudent` answers for any id it is given.
- A lesson review write reads its row with `LessonReviewRepo.findForUpdate`, so a save that waited
  for another save wins and one that waited for a removal creates the row again. Two first saves
  at once end in the unique-key 409 from the existing handler.
- A lesson review write bumps no freshness token, so no payload the web app caches by token may
  carry one.
- `ReviewReadService` checks the teacher before any query about students and before it looks at the
  list, the limit or the cursor. `ReviewReadRepo` checks no access.
- The read of a question's answers takes the lesson from the question: a question hidden itself or under
  anything hidden is a 404 for every caller, before the teacher check.
- On the reviewing reads a student is an ACTIVE enrolment of this course with role LEARNER. Anyone else's
  work, a teacher's own included, is neither listed nor counted, and one student's read answers 404 for them.
- `ReviewReadRepo` is native SQL, which carries no soft-delete filter: each statement filters
  `deleted_at` itself and reads columns, never entities. What "has an answer" means there and in
  `SubmissionService.markAnswer` is one rule: change both together.
- `BLANK_SQL` holds line breaks: `trimIndent` or `trimMargin` on a statement that contains it changes
  what counts as blank.
- An answer whose `answered_at` is 0 never waits for a mark, but can be given one.
- Each reviewing read costs a fixed number of queries, whatever the course, the page or the lesson holds.
- A question's `answers` count is the number of rows its answers read lists. Its `comments` count also has
  comments on answers the student emptied since, which that read does not list.
- The tally compares as the key does, trimmed text exactly, and only on a `MULTIPLE_CHOICE` exercise: its
  options come from `optionTexts` in `ReviewReadService`, its answers from `ReviewReadRepo.countChoices`.
  Change both with `QuestionKey`. Options whose trimmed text is the same share one line, and a blank one has none.
- `expand=myMarks` on `listLessonExercises` is read by learners: `QuestionRepo.countMarks` checks no access,
  so it is given the caller's own id and no other. The three counts are null on an exercise the caller has not
  handed in, sent-back work included, and always null for a caller who is not a student of the course.
- The reviewing reads and `myMarks` do not look at a question's visibility: HIDDEN ones are in.
- The lesson's questions read and one student's reviewing read run at REPEATABLE READ.
- The web app itself lowers the count of students to review, which one student's reviewing read sends,
  when a mark settles the last answer.
- Each of the four deletes (exercise here; lesson, module and course in `courses/`) is one transaction:
  it takes the rows of the exercises it hides with the `lockForDelete*` queries of `repo/ExerciseRepo.kt`
  (`FOR NO KEY UPDATE`, in id order), hides those exercises' questions, then the exercises, then marks the
  photos. The questions and exercises it hides are the ids that lock answered, never found again by parent: an
  exercise created after the lock keeps its row and its questions as they are.
- An exercise delete that waited for another delete of the same exercise answers success and writes nothing.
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
- Hand-in, or a photo change after it, creates its answer row with no text when there is none.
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
  that order: the exercise row (`FOR SHARE`, `FOR UPDATE` for an exercise update and a create or update
  of questions, or `FOR NO KEY UPDATE` for a delete; only while it is not deleted), then the submission row
  (write lock), then the attachment row.
  A delete hides the exercise first and marks photos after, so an upload either finishes
  before the delete and is marked, or finds the exercise hidden. Keep both halves of that.
- Photos are locked once APPROVED. Text answers are not: saving answers refuses no status.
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
  called with storage off. A batch builder of `SubmissionResponse`s runs one photo query, not one
  for each submission.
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

- Submissions, answers, attachments and lesson reviews are hard-deleted. Exercises and
  questions are soft-deleted.
- HIDDEN questions are filtered out only in `QuestionService.getQuestionsByExercise`, for learners, and
  `getVisibleQuestionsByExercise`, for every caller, which no controller calls. The `expand=questions`
  reads return every question to every enrolled caller.
- Saving answers refuses no status, so answers can still change after SUBMITTED or
  APPROVED, and each such save that writes an answer bumps the SUBMISSION token.
- Request-revision accepts feedback text and does not store it.
- `listLessonExercises` opens no transaction, so each submission row of the caller, drafts included, loads its
  exercise again: one statement for each, on top of the fixed ones.
- `student_answers.question_id` has no index of its own: a statement about one question reaches its answers
  through `submissions.exercise_id`, as `markByKey` and `findAnswerPage` do.
- Every write to the questions of a stored exercise holds the exercise's row first: the four deletes, a create or
  update of questions, an exercise update. The exception is the create of an exercise of another type than
  `OPEN_ANSWER`: it commits the exercise, then saves its questions in a second transaction with no lock, so a delete
  between the two leaves questions with no `deleted_at` under a deleted exercise.
- A student's first save on a text exercise and a delete do not wait for each other: the new submission can
  end up under a deleted exercise.

## Verify

- `./gradlew test --tests "com.example.lib4gz.exercise.*"`.
- `exercise/service/SubmissionServiceImplTest.kt` covers saving answers with mocked
  repositories and entity manager: calls on them, what is persisted and in what order, and the
  refusals; and hand-in, marks, the key's marks and comments, and who is told of a hand-in, approve,
  request-revision, mark and comment. It counts calls, not SQL. Which question's
  marks a change of questions or type sets again is in `ExerciseServiceImplTest`.
- A new database case for a query that picks by a parent or a person needs a second parent under the same
  grandparent, a second person, and a person enrolled in two courses.
- `exercise/repo/StudentAnswerDatabaseTest.kt` runs only inside the migration check: it proves the
  one-answer key. `exercise/repo/AnswerMarkDatabaseTest.kt`, there too, proves that an answer
  inserted without `answered_at` is accepted, that a save, a mark, a comment, a hand-in, a photo
  remove and a photo publish crossing on two connections lose nothing, that a hand-in or a save crossing a
  change of the key or the type ends marked by the new key, that `BLANK_SQL` and `IS_RIGHT_SQL` agree with
  Kotlin, and how many statements a repeat save runs.
- Open answer and photos: `ExerciseServiceImplTest` (the built-in question, the type lock, the photos on a lesson's list),
  `AttachmentServiceImplTest`, `AttachmentControllerTest`, `AttachmentMapperTest`,
  `AttachmentSweepJobTest` and `ExerciseDeletePhotosTest` run in plain `./gradlew test`.
  `AttachmentDatabaseTest`, `AttachmentReadDatabaseTest` and `AttachmentDeleteDatabaseTest` run
  only in the migration check: they prove the locks and the SQL of the reads and marks.
- `exercise/repo/DeleteLockDatabaseTest.kt` runs only in the migration check: each of the four deletes crossing
  a write of questions, a rename, a hand-in, a first save and another delete, what each delete locks and hides,
  and 60 unheld crossings of a save and a delete with no deadlock.
- Approve and request-revision are tested only for who is told and for the refusal of a draft. The lesson submissions read is tested only for its photos, in the migration check, and for who receives a question's right option.
- The lesson review: `LessonReviewServiceImplTest` (who may write and read, each refusal, who is told) and
  `LessonReviewControllerTest` run in plain `./gradlew test`. `LessonReviewDatabaseTest` runs only in
  the migration check: its queries, two writes at once, and the 401 with no token.
- The reviewing reads: `ReviewReadServiceImplTest` (each kind of caller on each read, the refusals, the
  right option on a student's page, the tally's options) and `ReviewControllerTest` run in plain `./gradlew test`.
  `ReviewReadDatabaseTest` runs only in the migration check: what each count counts, the paging, the
  neighbours, the tally, a student's own counts, the number of statements, and 401 and 403 with real tokens.
- `QuestionKeyReadsTest` turns every read that sends a question to JSON, for a teacher and for a
  learner; a new such read gets its case there, unless it refuses every learner. `QuestionKeyTest` covers the key.
