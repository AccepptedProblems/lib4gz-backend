-- Lightning Kart, phase 2 release 1: catch-up for the early back pay. V9 reached this database before
-- the code that pays gold, so a result the old code saved after V9 ran holds 0 gold and was paid
-- nothing. Per person and course, the wallet should hold 5 gold per right answer of the results that
-- hold 0 gold (V9's rule) plus the gold the other results hold (what the finish paid). Where the
-- lightning-kart row holds less, or is missing, this adds the difference, to the row that exists or in a
-- new one; a balance at or above that sum is left alone. It adds to the row as it stands when written,
-- so a finish that pays in while this runs keeps its gold.
-- Right only while nothing spends gold and only V9 and the finish pay into the wallet: it must run
-- before anything can spend gold: in phase 2's one release it runs before the server serves a draw.
-- Run it once, in the deploy that first ships the code that pays gold: never by hand afterwards and
-- never in a later deploy. Once racers use that code, a race past the daily limit holds 0 gold with
-- right answers, and a later run would pay each of them 5 per right answer.
-- What it cannot get right, each small: a result the gold code saved past the daily limit (0 gold, with
-- right answers) is paid 5 per right answer; a result the old server saves after this runs and before
-- traffic moves to the new server is missed. Ship this file only with the code that pays gold.
-- Guarded: a database baselined at V1 is only assumed to match it.

DO $$
BEGIN
    IF to_regclass('race_results') IS NOT NULL AND to_regclass('game_wallets') IS NOT NULL THEN
        INSERT INTO game_wallets (user_id, course_id, game, gold, updated_at)
        SELECT owed.user_id, owed.course_id, 'lightning-kart', owed.gold - coalesce(w.gold, 0),
               CAST(extract(epoch FROM clock_timestamp()) * 1000 AS bigint)
        FROM (SELECT user_id, course_id, sum(CASE WHEN gold = 0 THEN 5 * correct_count ELSE gold END) AS gold
              FROM race_results
              GROUP BY user_id, course_id) owed
        LEFT JOIN game_wallets w
               ON w.user_id = owed.user_id AND w.course_id = owed.course_id AND w.game = 'lightning-kart'
        WHERE owed.gold > coalesce(w.gold, 0)
        ON CONFLICT (user_id, course_id, game)
            DO UPDATE SET gold = game_wallets.gold + EXCLUDED.gold, updated_at = EXCLUDED.updated_at;
    END IF;
END $$;
