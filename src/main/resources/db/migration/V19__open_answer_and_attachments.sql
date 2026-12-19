-- Open answer exercises with photos. A new exercise type in the type check, and an empty table for the
-- photos a student attaches to a submission. No row moves or changes here, and the server deployed
-- before this release reads none of it: it never writes OPEN_ANSWER, and it does not know the table.
-- Guarded: a database baselined at V1 is only assumed to match it.

-- The same five types as V1, plus OPEN_ANSWER. Copies V2. Rechecks every exercise row once, under a
-- short lock on exercises.
ALTER TABLE IF EXISTS exercises DROP CONSTRAINT IF EXISTS exercises_type_check;
ALTER TABLE IF EXISTS exercises ADD CONSTRAINT exercises_type_check
    CHECK (type IN ('TEXT_ANSWER', 'CODE', 'FILE_UPLOAD', 'MULTIPLE_CHOICE', 'PROJECT_LINK', 'OPEN_ANSWER'));

-- One row per file attached to a submission. Hard-deleted, as submissions are. A row is PENDING while
-- its upload runs, READY once stored, and DELETING until its object in storage is gone.
CREATE TABLE IF NOT EXISTS submission_attachments (
    id             varchar(50)  NOT NULL,
    submission_id  varchar(50)  NOT NULL,
    kind           varchar(20)  NOT NULL,
    status         varchar(20)  NOT NULL,
    object_key     varchar(300) NOT NULL,   -- submissions/{submissionId}/{attachmentId}.jpg, never from a file name
    content_type   varchar(100) NOT NULL,
    size_bytes     bigint       NOT NULL,
    created_at     bigint       NOT NULL,
    updated_at     bigint       NOT NULL,
    CONSTRAINT submission_attachments_pkey PRIMARY KEY (id),
    CONSTRAINT submission_attachments_submission_id_fkey FOREIGN KEY (submission_id) REFERENCES submissions (id),
    CONSTRAINT submission_attachments_object_key_key UNIQUE (object_key),
    CONSTRAINT submission_attachments_kind_check CHECK (kind IN ('IMAGE')),
    CONSTRAINT submission_attachments_status_check CHECK (status IN ('PENDING', 'READY', 'DELETING'))
);

CREATE INDEX IF NOT EXISTS submission_attachments_submission_id_idx ON submission_attachments (submission_id);
CREATE INDEX IF NOT EXISTS submission_attachments_status_updated_at_idx ON submission_attachments (status, updated_at);

-- Row level security with no policy, as V10 and V11 do: only the table's owner, the role the server
-- connects as, reaches these rows. Not FORCE: the owner stays outside it.
ALTER TABLE IF EXISTS submission_attachments ENABLE ROW LEVEL SECURITY;
