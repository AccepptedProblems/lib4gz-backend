-- The admin site: who used the app on which day, and what each admin did. Two new tables with
-- their indexes. No existing row changes, no column is added, nothing is dropped, and the server deployed
-- before this release keeps working.
-- Guarded: a database baselined at V1 is only assumed to match it.

-- The foreign keys lock `users` against writes until this commits. A lock that is not free in time fails
-- the release instead of holding everyone up; the old server keeps running and the release can be retried.
SET LOCAL lock_timeout = '3s';

-- One row per person per day the app was used, in Vietnam time. The server adds it when a session starts
-- or renews. `recovered` marks the rows made below from older data: those days miss people.
CREATE TABLE IF NOT EXISTS user_activity_days (
    user_id    varchar(50) NOT NULL,
    day        date        NOT NULL,
    recovered  boolean     NOT NULL DEFAULT false,
    CONSTRAINT user_activity_days_pkey PRIMARY KEY (user_id, day),
    CONSTRAINT user_activity_days_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE TABLE IF NOT EXISTS admin_actions (
    id              varchar(50) NOT NULL,
    admin_id        varchar(50) NOT NULL,
    action          varchar(40) NOT NULL,
    target_user_id  varchar(50),
    detail          text,
    created_at      bigint      NOT NULL,
    CONSTRAINT admin_actions_pkey PRIMARY KEY (id),
    CONSTRAINT admin_actions_admin_id_fkey FOREIGN KEY (admin_id) REFERENCES users (id),
    CONSTRAINT admin_actions_target_user_id_fkey FOREIGN KEY (target_user_id) REFERENCES users (id)
);

INSERT INTO user_activity_days (user_id, day, recovered)
SELECT DISTINCT seen.user_id, (to_timestamp(seen.at / 1000.0) AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, true
FROM (
    SELECT id AS user_id, created_at AS at FROM users
    UNION ALL SELECT user_id, created_at FROM refresh_tokens
    UNION ALL SELECT user_id, last_visited_at FROM enrollments
    UNION ALL SELECT user_id, submitted_at FROM submissions
    UNION ALL SELECT user_id, created_at FROM race_results
    UNION ALL SELECT user_id, joined_at FROM fisher_game_players
    UNION ALL SELECT author_id, created_at FROM board_notes
    UNION ALL SELECT author_id, created_at FROM board_comments
    UNION ALL SELECT user_id, created_at FROM board_reactions
    UNION ALL SELECT created_by, created_at FROM courses
) seen
WHERE seen.at IS NOT NULL
ON CONFLICT DO NOTHING;

CREATE INDEX IF NOT EXISTS user_activity_days_day_user_id_idx ON user_activity_days (day, user_id);
CREATE INDEX IF NOT EXISTS admin_actions_created_at_id_idx ON admin_actions (created_at DESC, id DESC);

-- Row level security with no policy, as V24 does: only the tables' owner, the role the server connects
-- as, reaches these rows. Not FORCE: the owner stays outside it.
ALTER TABLE IF EXISTS user_activity_days ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS admin_actions ENABLE ROW LEVEL SECURITY;
