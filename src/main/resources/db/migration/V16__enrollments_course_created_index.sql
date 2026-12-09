-- The enrollment list of a course, a page at a time: newest first by (created_at, id), each page
-- starting after the last row of the one before. This index serves that order and that start.
-- No row changes, no column is added, nothing is dropped.
-- Guarded: a database baselined at V1 is only assumed to match it.

CREATE INDEX IF NOT EXISTS enrollments_course_id_created_at_id_idx ON enrollments (course_id, created_at DESC, id DESC);
