-- The bell: one line per recipient, the messages the app sends to everyone, and when each person last
-- opened the bell. Three empty tables and their indexes. It moves no data, and the server deployed
-- before this release keeps working: it reads and writes none of them.
-- Guarded: a database baselined at V1 is only assumed to match it.

-- One line in one person's list. While a line is unread, more events of its group update it.
-- course_id and lesson_id carry no foreign key on purpose: a deleted course or lesson must be neither
-- blocked by someone's list nor cascade into it.
CREATE TABLE IF NOT EXISTS notifications (
    id            varchar(50)  NOT NULL,
    recipient_id  varchar(50)  NOT NULL,
    type          varchar(40)  NOT NULL,
    group_key     varchar(120) NOT NULL,               -- '<TYPE>:<id of what lines collapse per>'
    course_id     varchar(50),                         -- null for a line from the app
    lesson_id     varchar(50),
    actor_ids     text[]       NOT NULL DEFAULT '{}',  -- distinct people, newest first; empty: the app
    params        jsonb        NOT NULL DEFAULT '{}',  -- titles as they were: courseTitle, lessonTitle, exerciseTitle
    created_at    bigint       NOT NULL,
    updated_at    bigint       NOT NULL,               -- bumped by each collapsed event; the sort key
    read_at       bigint,
    CONSTRAINT notifications_pkey PRIMARY KEY (id),
    CONSTRAINT notifications_recipient_id_fkey FOREIGN KEY (recipient_id) REFERENCES users (id),
    CONSTRAINT notifications_type_check CHECK (type IN (
        'ENROLLMENT_REQUESTED', 'ENROLLMENT_APPROVED',
        'SUBMISSION_HANDED_IN', 'SUBMISSION_APPROVED', 'REVISION_REQUESTED',
        'ANSWERS_REVIEWED', 'LESSON_REVIEWED', 'BILL_DUE'))
);

-- At most one unread line per person and group: what the collapsing write conflicts on.
CREATE UNIQUE INDEX IF NOT EXISTS notifications_unread_group_idx
    ON notifications (recipient_id, group_key) WHERE read_at IS NULL;
CREATE INDEX IF NOT EXISTS notifications_recipient_recent_idx
    ON notifications (recipient_id, updated_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS notifications_recipient_course_idx
    ON notifications (recipient_id, course_id);
CREATE INDEX IF NOT EXISTS notifications_updated_at_idx ON notifications (updated_at);

-- A message from the app to everyone, or to teachers only. One row, never copied per person.
CREATE TABLE IF NOT EXISTS announcements (
    id          varchar(50)  NOT NULL,                 -- 'anc_...', typed by hand
    audience    varchar(20)  NOT NULL,
    title       varchar(200) NOT NULL,
    body        text         NOT NULL,
    link        text,
    publish_at  bigint       NOT NULL,
    expires_at  bigint,
    CONSTRAINT announcements_pkey PRIMARY KEY (id),
    CONSTRAINT announcements_audience_check CHECK (audience IN ('ALL', 'TEACHERS'))
);

-- When each person last opened the bell. No row: never.
CREATE TABLE IF NOT EXISTS notification_cursors (
    user_id  varchar(50) NOT NULL,
    seen_at  bigint      NOT NULL,
    CONSTRAINT notification_cursors_pkey PRIMARY KEY (user_id),
    CONSTRAINT notification_cursors_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id)
);

-- Row level security with no policy, as V10 and V11 do: only the tables' owner, the role the server
-- connects as, reaches these rows. Not FORCE: the owner stays outside it.
ALTER TABLE IF EXISTS notifications ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS announcements ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS notification_cursors ENABLE ROW LEVEL SECURITY;
