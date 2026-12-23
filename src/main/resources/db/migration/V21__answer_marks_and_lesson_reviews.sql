-- A teacher's mark on an answer, and one written review for each student of a lesson. New columns, an
-- empty table and indexes. It moves no data: the only values it fills in are the default of answered_at.
-- The server deployed before this release keeps working: it inserts answers without these columns, and
-- two of them take null while answered_at takes its default.
-- Guarded: a database baselined at V1 is only assumed to match it.

-- Null mark: not marked. mark_source says who set the mark: a teacher, or the question's own key.
ALTER TABLE IF EXISTS student_answers ADD COLUMN IF NOT EXISTS mark varchar(10);
ALTER TABLE IF EXISTS student_answers DROP CONSTRAINT IF EXISTS student_answers_mark_check;
ALTER TABLE IF EXISTS student_answers ADD CONSTRAINT student_answers_mark_check
    CHECK (mark IN ('RIGHT', 'WRONG'));

ALTER TABLE IF EXISTS student_answers ADD COLUMN IF NOT EXISTS mark_source varchar(10);
ALTER TABLE IF EXISTS student_answers DROP CONSTRAINT IF EXISTS student_answers_mark_source_check;
ALTER TABLE IF EXISTS student_answers ADD CONSTRAINT student_answers_mark_source_check
    CHECK (mark_source IN ('TEACHER', 'KEY'));

-- Epoch ms of the last change of the answer's text or photos. Rows that exist take the time of this
-- migration. NOW() is one value for the whole statement, so Postgres stores it once and rewrites no row.
ALTER TABLE IF EXISTS student_answers ADD COLUMN IF NOT EXISTS answered_at bigint NOT NULL
    DEFAULT (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint;

CREATE INDEX IF NOT EXISTS student_answers_unmarked_idx ON student_answers (submission_id) WHERE mark IS NULL;

-- The way from a course down to its questions.
CREATE INDEX IF NOT EXISTS modules_course_id_idx ON modules (course_id);
CREATE INDEX IF NOT EXISTS lessons_module_id_idx ON lessons (module_id);
CREATE INDEX IF NOT EXISTS exercises_lesson_id_idx ON exercises (lesson_id);
CREATE INDEX IF NOT EXISTS questions_exercise_id_idx ON questions (exercise_id);

-- One review for each student of a lesson. Hard-deleted: a blank review removes the row.
CREATE TABLE IF NOT EXISTS lesson_reviews (
    id          varchar(50) NOT NULL,
    lesson_id   varchar(50) NOT NULL,
    user_id     varchar(50) NOT NULL,   -- the student the review is for
    written_by  varchar(50) NOT NULL,   -- the teacher who wrote it last
    content     text        NOT NULL,
    created_at  bigint      NOT NULL,
    updated_at  bigint      NOT NULL,
    CONSTRAINT lesson_reviews_pkey PRIMARY KEY (id),
    CONSTRAINT lesson_reviews_lesson_id_user_id_key UNIQUE (lesson_id, user_id),
    CONSTRAINT lesson_reviews_lesson_id_fkey FOREIGN KEY (lesson_id) REFERENCES lessons (id),
    CONSTRAINT lesson_reviews_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT lesson_reviews_written_by_fkey FOREIGN KEY (written_by) REFERENCES users (id)
);

-- Row level security with no policy, as V10 and V11 do: only the table's owner, the role the server
-- connects as, reaches these rows. Not FORCE: the owner stays outside it.
ALTER TABLE IF EXISTS lesson_reviews ENABLE ROW LEVEL SECURITY;
