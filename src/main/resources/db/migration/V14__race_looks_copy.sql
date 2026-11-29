-- Lightning Kart, phase 2, the Garage: the look moves from the account to the course. Each account's
-- saved look (users.race_appearance) is copied into the person's race_garages row of every course
-- they may race in: one they have an enrolment in (any status), one they created (the server counts
-- its creator as enrolled), or one they have a race result in.
-- Only a look whose two ids are both starters is copied: any other id names something nobody owns
-- yet. The starter ids below copy application.race.items as it stands at this release.
-- A row that already holds a look keeps it and its stamp: it was saved through the new code, so it is
-- newer. A row that exists with a null look (created by other new code, such as a draw) gets the copy.
-- Nothing is deleted and users.race_appearance stays as it is.
-- Ship this file only with the code that reads the look from race_garages; it takes its number at the
-- release sitting, after V10__race_garages.sql. Running it again fills only rows still missing or with a
-- null look.
-- Guarded: a database baselined at V1 is only assumed to match it.

DO $$
BEGIN
    IF to_regclass('race_garages') IS NOT NULL
       AND to_regclass('race_results') IS NOT NULL
       AND EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = current_schema() AND table_name = 'users'
                     AND column_name = 'race_appearance') THEN
        INSERT INTO race_garages (user_id, course_id, look, updated_at)
        SELECT u.id, c.course_id,
               jsonb_build_object('characterId', u.race_appearance ->> 'characterId',
                                  'kartId', u.race_appearance ->> 'kartId'),
               CAST(extract(epoch FROM clock_timestamp()) * 1000 AS bigint)
        FROM users u
        JOIN (SELECT user_id, course_id FROM enrollments
              UNION
              SELECT created_by, id FROM courses
              UNION
              SELECT user_id, course_id FROM race_results) c ON c.user_id = u.id
        WHERE u.race_appearance ->> 'characterId' IN ('chr_bolt', 'chr_nova', 'chr_pip', 'chr_rex')
          AND u.race_appearance ->> 'kartId' IN ('krt_classic', 'krt_rocket', 'krt_tank')
        ON CONFLICT (user_id, course_id) DO UPDATE
            SET look = EXCLUDED.look, updated_at = EXCLUDED.updated_at
            WHERE race_garages.look IS NULL;
    END IF;
END $$;
