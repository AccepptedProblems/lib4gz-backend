-- Invite link to a course: one row per course, holding the link's secret part and its end date.
-- The token is kept readable, not hashed: Copy hands the same link back later. A course delete hides
-- the course and leaves this row; the read through the course's filter makes that link dead.
-- An empty table only: no row moves or changes here, and the server of today reads none of it.
-- Guarded: a database baselined at V1 is only assumed to match it.

CREATE TABLE IF NOT EXISTS course_invites (
    id          varchar(50) NOT NULL,
    course_id   varchar(50) NOT NULL,
    token       varchar(64) NOT NULL,
    expires_at  bigint,                 -- epoch ms; null is forever
    created_by  varchar(50) NOT NULL,   -- the teacher who first copied the link
    created_at  bigint      NOT NULL,
    updated_at  bigint      NOT NULL,
    CONSTRAINT course_invites_pkey PRIMARY KEY (id),
    CONSTRAINT course_invites_course_id_key UNIQUE (course_id),
    CONSTRAINT course_invites_token_key UNIQUE (token),
    CONSTRAINT course_invites_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id) ON DELETE CASCADE,
    CONSTRAINT course_invites_created_by_fkey FOREIGN KEY (created_by) REFERENCES users (id)
);

-- Row level security with no policy, as V10: only the owner, the role the server connects as, reaches
-- these rows. Not FORCE: the owner stays outside it, so the server is unchanged.
ALTER TABLE IF EXISTS course_invites ENABLE ROW LEVEL SECURITY;
