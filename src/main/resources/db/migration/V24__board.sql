-- The whiteboard of a lesson: its notes, the comments under a note, the reactions on both, and the
-- pictures attached to both. Four empty tables, and three more names in the type check of the bell.
-- It moves no data, and the server deployed before this release keeps working: it reads and writes none
-- of the four tables, and it never writes the three names.
-- Guarded: a database baselined at V1 is only assumed to match it.

-- The eight types of V23, plus the three of the board. Copies V2. Rechecks every line once, under a
-- short lock on notifications.
ALTER TABLE IF EXISTS notifications DROP CONSTRAINT IF EXISTS notifications_type_check;
ALTER TABLE IF EXISTS notifications ADD CONSTRAINT notifications_type_check CHECK (type IN (
    'ENROLLMENT_REQUESTED', 'ENROLLMENT_APPROVED',
    'SUBMISSION_HANDED_IN', 'SUBMISSION_APPROVED', 'REVISION_REQUESTED',
    'ANSWERS_REVIEWED', 'LESSON_REVIEWED', 'BILL_DUE',
    'BOARD_NOTE_COMMENTED', 'BOARD_COMMENT_REPLIED', 'BOARD_MENTIONED'));

-- One note pinned on a lesson's board. Hard-deleted. A person may delete a note while others comment on
-- it, so everything hanging off a note follows it through its foreign key.
CREATE TABLE IF NOT EXISTS board_notes (
    id          varchar(50)      NOT NULL,
    lesson_id   varchar(50)      NOT NULL,
    course_id   varchar(50)      NOT NULL,
    author_id   varchar(50)      NOT NULL,
    x           integer          NOT NULL,   -- the note's centre, on a board of 2000 by 1500
    y           integer          NOT NULL,
    tilt        double precision NOT NULL,   -- degrees; drawn once, when the note is pinned
    color       varchar(20)      NOT NULL,
    content     text             NOT NULL,   -- markdown as typed
    edited_at   bigint,                      -- null: never edited. A move is not an edit
    created_at  bigint           NOT NULL,
    updated_at  bigint           NOT NULL,
    CONSTRAINT board_notes_pkey PRIMARY KEY (id),
    CONSTRAINT board_notes_lesson_id_fkey FOREIGN KEY (lesson_id) REFERENCES lessons (id) ON DELETE CASCADE,
    CONSTRAINT board_notes_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id) ON DELETE CASCADE,
    CONSTRAINT board_notes_author_id_fkey FOREIGN KEY (author_id) REFERENCES users (id),
    CONSTRAINT board_notes_color_check CHECK (color IN ('YELLOW', 'PINK', 'BLUE', 'GREEN', 'ORANGE'))
);

CREATE INDEX IF NOT EXISTS board_notes_lesson_id_idx ON board_notes (lesson_id);

-- One comment under a note. Hard-deleted.
CREATE TABLE IF NOT EXISTS board_comments (
    id           varchar(50) NOT NULL,
    note_id      varchar(50) NOT NULL,
    author_id    varchar(50) NOT NULL,
    content      text        NOT NULL,   -- markdown as typed
    reply_to_id  varchar(50),            -- the comment answered; null once that one is deleted
    is_reply     boolean     NOT NULL,   -- true with a null reply_to_id: the original was deleted
    edited_at    bigint,                 -- null: never edited
    created_at   bigint      NOT NULL,
    updated_at   bigint      NOT NULL,
    CONSTRAINT board_comments_pkey PRIMARY KEY (id),
    CONSTRAINT board_comments_note_id_fkey FOREIGN KEY (note_id) REFERENCES board_notes (id) ON DELETE CASCADE,
    CONSTRAINT board_comments_author_id_fkey FOREIGN KEY (author_id) REFERENCES users (id),
    CONSTRAINT board_comments_reply_to_id_fkey FOREIGN KEY (reply_to_id) REFERENCES board_comments (id) ON DELETE SET NULL
);

-- A page of a note's comments, newest first.
CREATE INDEX IF NOT EXISTS board_comments_note_recent_idx ON board_comments (note_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS board_comments_reply_to_id_idx ON board_comments (reply_to_id);

-- One reaction of one person on a note or on a comment, never both. Hard-deleted.
CREATE TABLE IF NOT EXISTS board_reactions (
    id          varchar(50) NOT NULL,
    note_id     varchar(50),
    comment_id  varchar(50),
    user_id     varchar(50) NOT NULL,
    emoji       varchar(20) NOT NULL,
    created_at  bigint      NOT NULL,
    CONSTRAINT board_reactions_pkey PRIMARY KEY (id),
    CONSTRAINT board_reactions_note_id_fkey FOREIGN KEY (note_id) REFERENCES board_notes (id) ON DELETE CASCADE,
    CONSTRAINT board_reactions_comment_id_fkey FOREIGN KEY (comment_id) REFERENCES board_comments (id) ON DELETE CASCADE,
    CONSTRAINT board_reactions_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    -- Nulls never conflict, so each holds for its own kind of target. Their indexes also serve the
    -- reads by note_id and by comment_id.
    CONSTRAINT board_reactions_note_id_user_id_emoji_key UNIQUE (note_id, user_id, emoji),
    CONSTRAINT board_reactions_comment_id_user_id_emoji_key UNIQUE (comment_id, user_id, emoji),
    CONSTRAINT board_reactions_target_check CHECK (num_nonnulls(note_id, comment_id) = 1),
    CONSTRAINT board_reactions_emoji_check CHECK (emoji IN ('LIKE', 'LOVE', 'LAUGH', 'WOW', 'SAD', 'THINK'))
);

-- One picture, on a note, on a comment, or on neither: just uploaded, or its parent is gone. A deleted
-- parent leaves the row, because its object is still in storage. Hard-deleted once the object is gone.
CREATE TABLE IF NOT EXISTS board_attachments (
    id            varchar(50)  NOT NULL,
    uploader_id   varchar(50)  NOT NULL,
    lesson_id     varchar(50)  NOT NULL,   -- no foreign key: a lesson delete must not remove the row
    note_id       varchar(50),
    comment_id    varchar(50),
    status        varchar(20)  NOT NULL,
    object_key    varchar(300) NOT NULL,   -- starts with board/, never from a file name
    content_type  varchar(100) NOT NULL,
    size_bytes    bigint       NOT NULL,
    created_at    bigint       NOT NULL,
    updated_at    bigint       NOT NULL,
    CONSTRAINT board_attachments_pkey PRIMARY KEY (id),
    CONSTRAINT board_attachments_uploader_id_fkey FOREIGN KEY (uploader_id) REFERENCES users (id),
    CONSTRAINT board_attachments_note_id_fkey FOREIGN KEY (note_id) REFERENCES board_notes (id) ON DELETE SET NULL,
    CONSTRAINT board_attachments_comment_id_fkey FOREIGN KEY (comment_id) REFERENCES board_comments (id) ON DELETE SET NULL,
    CONSTRAINT board_attachments_object_key_key UNIQUE (object_key),
    CONSTRAINT board_attachments_target_check CHECK (num_nonnulls(note_id, comment_id) <= 1),
    CONSTRAINT board_attachments_status_check CHECK (status IN ('PENDING', 'READY', 'DELETING'))
);

CREATE INDEX IF NOT EXISTS board_attachments_note_id_idx ON board_attachments (note_id);
CREATE INDEX IF NOT EXISTS board_attachments_comment_id_idx ON board_attachments (comment_id);
CREATE INDEX IF NOT EXISTS board_attachments_status_updated_at_idx ON board_attachments (status, updated_at);

-- Row level security with no policy, as V10 and V11 do: only the tables' owner, the role the server
-- connects as, reaches these rows. Not FORCE: the owner stays outside it.
ALTER TABLE IF EXISTS board_notes ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS board_comments ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS board_reactions ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS board_attachments ENABLE ROW LEVEL SECURITY;
