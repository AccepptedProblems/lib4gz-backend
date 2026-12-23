-- One-time change of data for the release of answer review. It waits outside the migration folder and
-- moves there with that release. It needs V21.

-- 1. An answer row with no text for every handed-in open answer that has none (photos only), so there is
--    a row to mark. The id has the shape of IdGenerator.generate("ans"): a version 7 UUID as 26
--    lowercase Crockford base32 characters, that is two zero bits and then the 128 bits, 5 at a time.
--    MATERIALIZED, with the random part made in the row's own select list, gives each row its own id.
--    ON CONFLICT: a student may save the same answer while this runs.
WITH missing AS MATERIALIZED (
    SELECT s.id AS submission_id,
           q.id AS question_id,
           lpad(to_hex((EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::bigint), 12, '0')
               || '7' || substr(replace(gen_random_uuid()::text, '-', ''), 14) AS uuid_hex
    FROM submissions s
    JOIN exercises e ON e.id = s.exercise_id AND e.deleted_at IS NULL
    JOIN questions q ON q.exercise_id = e.id AND q.deleted_at IS NULL
    WHERE e.type = 'OPEN_ANSWER'
      AND s.status IN ('SUBMITTED', 'APPROVED')
      AND NOT EXISTS (SELECT 1 FROM student_answers a WHERE a.submission_id = s.id)
)
INSERT INTO student_answers (id, question_id, submission_id, created_at, updated_at)
SELECT 'ans_' || (
           SELECT string_agg(
                      substr('0123456789abcdefghjkmnpqrstvwxyz',
                             substring(B'00' || ('x' || m.uuid_hex)::bit(128) FROM i * 5 + 1 FOR 5)::bit(5)::int + 1,
                             1),
                      '' ORDER BY i)
           FROM generate_series(0, 25) AS i
       ),
       m.question_id,
       m.submission_id,
       (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint,
       (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint
FROM missing m
ON CONFLICT (submission_id, question_id) DO NOTHING;

-- 2. Reviewing starts clean: 0 on every answer of handed-in work, the rows just inserted included, so
--    none of it waits for a mark. A draft keeps its value.
UPDATE student_answers a
SET answered_at = 0
FROM submissions s
WHERE s.id = a.submission_id
  AND s.status IN ('SUBMITTED', 'APPROVED');
