-- Lightning Kart, phase 2 release 1: gold. A right answer adds its gold to the race row in the
-- answer statement; a finish pays the race's gold, within the daily limit, into the racer's wallet
-- for that course and game, and records the amount paid on the result.
-- Back pay: every result saved before this pays 5 gold per right answer, once, with no limit, into
-- the wallet of the course it was raced in. Ship this file only with the code that pays gold: a
-- race saved by the old code after this ran earns neither back pay nor gold.
-- Guarded: a database baselined at V1 is only assumed to match it.

ALTER TABLE IF EXISTS races ADD COLUMN IF NOT EXISTS gold integer NOT NULL DEFAULT 0;
ALTER TABLE IF EXISTS race_results ADD COLUMN IF NOT EXISTS gold integer NOT NULL DEFAULT 0;  -- the amount paid

-- One balance per person, per course, per game. `game` is the game's word on the Games page.
CREATE TABLE IF NOT EXISTS game_wallets (
    user_id     varchar(50) NOT NULL,
    course_id   varchar(50) NOT NULL,
    game        varchar(50) NOT NULL,
    gold        integer     NOT NULL DEFAULT 0,
    updated_at  bigint      NOT NULL,
    CONSTRAINT game_wallets_pkey PRIMARY KEY (user_id, course_id, game),
    CONSTRAINT game_wallets_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT game_wallets_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id)
);

-- A finish counts the person's results in the course since midnight.
CREATE INDEX IF NOT EXISTS race_results_user_id_course_id_created_at_idx
    ON race_results (user_id, course_id, created_at);

INSERT INTO game_wallets (user_id, course_id, game, gold, updated_at)
SELECT user_id, course_id, 'lightning-kart', 5 * sum(correct_count),
       CAST(extract(epoch FROM clock_timestamp()) * 1000 AS bigint)
FROM race_results
GROUP BY user_id, course_id
ON CONFLICT (user_id, course_id, game) DO NOTHING;
