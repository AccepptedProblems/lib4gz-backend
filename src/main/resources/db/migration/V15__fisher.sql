-- Tangerine Fisher, a live quiz game: a course's quizzes and their questions, every game played, and
-- one row per player of a game. Empty tables only: no row moves or changes here, and the server of
-- today reads none of it. Guarded: a database baselined at V1 is only assumed to match it.

-- A quiz belongs to its course; any teacher of the course may change it. Soft-deleted.
CREATE TABLE IF NOT EXISTS fisher_quizzes (
    id          varchar(50) NOT NULL,
    course_id   varchar(50) NOT NULL,
    author_id   varchar(50) NOT NULL,
    title       text        NOT NULL,
    created_at  bigint      NOT NULL,
    updated_at  bigint      NOT NULL,
    deleted_at  bigint,
    CONSTRAINT fisher_quizzes_pkey PRIMARY KEY (id),
    CONSTRAINT fisher_quizzes_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id),
    CONSTRAINT fisher_quizzes_author_id_fkey FOREIGN KEY (author_id) REFERENCES users (id)
);

CREATE INDEX IF NOT EXISTS fisher_quizzes_course_id_idx ON fisher_quizzes (course_id);

-- A quiz's own questions. A copy from the course's game question bank is a new row here that keeps
-- no link to the bank. Soft-deleted.
CREATE TABLE IF NOT EXISTS fisher_questions (
    id             varchar(50) NOT NULL,
    quiz_id        varchar(50) NOT NULL,
    course_id      varchar(50) NOT NULL,
    kind           varchar(10) NOT NULL,
    content        text        NOT NULL,
    options        jsonb       NOT NULL,   -- ["...", "...", "...", "..."] for CHOICE; [] for FILL
    correct_index  integer,                -- index into options for CHOICE; null for FILL
    accepted       jsonb       NOT NULL,   -- ["...", ...] for FILL; [] for CHOICE
    seconds        integer     NOT NULL,
    order_index    integer     NOT NULL,
    created_at     bigint      NOT NULL,
    updated_at     bigint      NOT NULL,
    deleted_at     bigint,
    CONSTRAINT fisher_questions_pkey PRIMARY KEY (id),
    CONSTRAINT fisher_questions_quiz_id_fkey FOREIGN KEY (quiz_id) REFERENCES fisher_quizzes (id),
    CONSTRAINT fisher_questions_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id),
    CONSTRAINT fisher_questions_kind_check CHECK (kind IN ('CHOICE', 'FILL'))
);

CREATE INDEX IF NOT EXISTS fisher_questions_quiz_id_idx ON fisher_questions (quiz_id);

-- One row per room opened, from the lobby to its end. Never deleted, so a ranking outlives its quiz:
-- the quiz reference stays valid after a soft delete, and the title and questions are copies.
CREATE TABLE IF NOT EXISTS fisher_games (
    id                varchar(50) NOT NULL,
    course_id         varchar(50) NOT NULL,
    quiz_id           varchar(50) NOT NULL,
    quiz_title        text        NOT NULL,
    host_id           varchar(50) NOT NULL,
    host_plays        boolean     NOT NULL,
    state             varchar(20) NOT NULL,
    questions         jsonb,                 -- the quiz's questions copied at Start; null before it
    questions_done    integer     NOT NULL,  -- questions ended and saved; the next one is at this index
    opened_at         bigint      NOT NULL,
    last_activity_at  bigint      NOT NULL,
    started_at        bigint,
    finished_at       bigint,
    ended_early       boolean     NOT NULL,
    server_name       varchar(50),           -- the live server that runs the game; null until one does
    server_counter    integer     NOT NULL,  -- raised by a takeover and by a close over REST
    fastest_user_id   varchar(50),           -- the fastest right answer of the last question ended
    CONSTRAINT fisher_games_pkey PRIMARY KEY (id),
    CONSTRAINT fisher_games_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id),
    CONSTRAINT fisher_games_quiz_id_fkey FOREIGN KEY (quiz_id) REFERENCES fisher_quizzes (id),
    CONSTRAINT fisher_games_host_id_fkey FOREIGN KEY (host_id) REFERENCES users (id),
    CONSTRAINT fisher_games_fastest_user_id_fkey FOREIGN KEY (fastest_user_id) REFERENCES users (id),
    CONSTRAINT fisher_games_state_check CHECK (state IN ('LOBBY', 'RUNNING', 'FINISHED', 'CLOSED'))
);

-- One unfinished game per course. Two opens at once: the second insert fails here. The same index
-- serves the count of unfinished games over all courses.
CREATE UNIQUE INDEX IF NOT EXISTS fisher_games_course_id_unfinished_key
    ON fisher_games (course_id) WHERE state IN ('LOBBY', 'RUNNING');

-- A quiz with an unfinished game cannot be deleted.
CREATE INDEX IF NOT EXISTS fisher_games_quiz_id_unfinished_idx
    ON fisher_games (quiz_id) WHERE state IN ('LOBBY', 'RUNNING');

-- A course's finished games, newest first.
CREATE INDEX IF NOT EXISTS fisher_games_course_id_finished_at_idx
    ON fisher_games (course_id, finished_at DESC) WHERE state = 'FINISHED';

-- One row per player of a game, written at join. A watching host has none. Never deleted.
CREATE TABLE IF NOT EXISTS fisher_game_players (
    id              varchar(50) NOT NULL,
    game_id         varchar(50) NOT NULL,
    user_id         varchar(50) NOT NULL,
    course_id       varchar(50) NOT NULL,
    look            varchar(50) NOT NULL,   -- a fish id such as tangerine; the ids are settings, so no check
    slot            integer     NOT NULL,   -- join order, 0 to 29
    points          integer     NOT NULL,
    streak          integer     NOT NULL,
    right_ms        bigint      NOT NULL,   -- total elapsedMs over right answers, the tie-break
    slimed          boolean     NOT NULL,   -- no answer to the last hook question ended
    joined_at       bigint      NOT NULL,
    place           integer,                -- final place, 1 first; null until the game is FINISHED
    CONSTRAINT fisher_game_players_pkey PRIMARY KEY (id),
    CONSTRAINT fisher_game_players_game_id_fkey FOREIGN KEY (game_id) REFERENCES fisher_games (id),
    CONSTRAINT fisher_game_players_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT fisher_game_players_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id),
    CONSTRAINT fisher_game_players_game_id_user_id_key UNIQUE (game_id, user_id),
    CONSTRAINT fisher_game_players_game_id_slot_key UNIQUE (game_id, slot)
);

-- A join reads the look of the person's latest player row in the course.
CREATE INDEX IF NOT EXISTS fisher_game_players_user_id_course_id_joined_at_idx
    ON fisher_game_players (user_id, course_id, joined_at DESC);

-- Row level security with no policy, as V10 and V11 do: only the tables' owner, the role the server
-- connects as, reaches these rows. Not FORCE: the owner stays outside it.
ALTER TABLE IF EXISTS fisher_quizzes ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS fisher_questions ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS fisher_games ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS fisher_game_players ENABLE ROW LEVEL SECURITY;
