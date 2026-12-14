-- One answer per question in a submission. Saving answers already keeps one; this key makes the
-- database refuse a second, and it is the index that finds a submission's answers.
-- No row changes, no column is added, nothing is dropped.
-- Guarded: a database baselined at V1 is only assumed to match it, and its unique keys carry
-- Hibernate-generated names (uk...). A unique key on these two columns, in either order and under
-- any name, is found by its table and columns, and then nothing is added.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint con
        WHERE con.conrelid = 'student_answers'::regclass
          AND con.contype = 'u'
          AND (SELECT array_agg(att.attname::text ORDER BY att.attname)
               FROM pg_attribute att
               WHERE att.attrelid = con.conrelid AND att.attnum = ANY (con.conkey))
              = ARRAY['question_id', 'submission_id']
    ) THEN
        ALTER TABLE student_answers
            ADD CONSTRAINT student_answers_submission_id_question_id_key UNIQUE (submission_id, question_id);
    END IF;
END $$;
