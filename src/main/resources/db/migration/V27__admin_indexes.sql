-- Indexes the admin site reads by. In a file of their own, so writes to these tables wait only while the
-- indexes are built and not while V26 fills its table.
SET LOCAL lock_timeout = '3s';

CREATE INDEX IF NOT EXISTS users_created_at_id_idx ON users (created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS courses_created_by_idx ON courses (created_by);
CREATE INDEX IF NOT EXISTS enrollments_user_id_idx ON enrollments (user_id);
