-- Two indexes. No row changes, no column is added, nothing is dropped, and the server deployed before
-- this release keeps working. Building one holds up writes to its table, not reads, for as long as it takes.
-- Guarded: a database baselined at V1 is only assumed to match it.

-- The Hall of notes: the notes of a course, a page at a time, newest first by (created_at, id), each page
-- starting after the last note of the one before. This index serves that order and that start.
CREATE INDEX IF NOT EXISTS board_notes_course_id_created_at_id_idx ON board_notes (course_id, created_at DESC, id DESC);

-- The roles of a person, read whenever their user row is loaded. Without it each read goes through the
-- whole table.
CREATE INDEX IF NOT EXISTS user_global_roles_user_id_idx ON user_global_roles (user_id);
