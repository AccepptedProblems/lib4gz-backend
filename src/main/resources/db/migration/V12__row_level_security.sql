-- Row level security on every table, with no policy (owner, 2026-11-26). V10 and V11 did this for the
-- four game tables; this does it for the rest: the tables of V1 to V9, any table that exists only on
-- the real database, and Flyway's own history table. No row changes, no column is added, nothing is
-- dropped, and no policy is made.
--
-- It finds the tables itself: every ordinary or partitioned table (partitions included) in the schema
-- Flyway migrates, current_schema(), where the history table and every unqualified table of V1 to V11
-- live. It turns row level security on where it is off and the role running this owns the table,
-- directly or through a role whose rights it has. Each WARNING below names an object this leaves open,
-- or one a policy decides; it never fails on one, so a stray object cannot stop the server from starting:
--   - a table the role does not own: left as it is;
--   - a table with FORCE set and row level security off: left as it is, since turning it on would
--     shut the owner, the server, out of it;
--   - a table that carries a policy: turned on all the same, and that policy now decides who reaches it;
--   - every view, materialized view and foreign table: not tables, left as they are, and one owned by
--     the tables' owner reads past row level security.
--
-- The server is unaffected: it connects as the role that runs the migrations and owns the tables, and
-- the owner is outside row level security unless it is forced, which is never done here. That holds for
-- the server deployed before this migration too. Supabase's Data API roles (anon, authenticated) see no
-- row and write none; a role that bypasses row level security, such as service_role, still reaches them.
--
-- Locks: each ALTER takes an ACCESS EXCLUSIVE lock on its table. The ALTER itself is a change to the
-- catalog alone, no rewrite, but the lock is held until Flyway commits, a few round trips to the client
-- after this block; every query on that table waits meanwhile. lock_timeout bounds each wait for a lock
-- behind a transaction already running on that table: past it this fails. A wait under it on each of
-- several tables adds up, and while this waits, queries on the tables it already holds wait too.
-- idle_in_transaction_session_timeout ends the session, and frees every lock, if the client goes silent
-- before the commit. A failed run changes nothing: the migration rolls back whole, it is not recorded,
-- the server does not start, and the next start runs it again.
-- Running it twice changes nothing: a table already on is skipped.

SET LOCAL lock_timeout = '3s';
SET LOCAL idle_in_transaction_session_timeout = '15s';

DO $$
DECLARE
    t record;
BEGIN
    FOR t IN
        SELECT c.oid::regclass AS name,
               c.relkind AS kind,
               c.relrowsecurity AS on,
               c.relforcerowsecurity AS forced,
               EXISTS (SELECT 1 FROM pg_policy p WHERE p.polrelid = c.oid) AS has_policy,
               pg_get_userbyid(c.relowner) AS owner,
               pg_has_role(current_user, c.relowner, 'USAGE') AS owned
        FROM pg_class c
        WHERE c.relnamespace = (SELECT n.oid FROM pg_namespace n WHERE n.nspname = current_schema())
          AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
        ORDER BY c.relname
    LOOP
        IF t.kind IN ('v', 'm', 'f') THEN
            RAISE WARNING '% is a view, materialized view or foreign table: row level security does not cover it, and one owned by the tables'' owner reads past it (owner %)',
                t.name, t.owner;
        ELSIF NOT t.on AND NOT t.owned THEN
            RAISE WARNING 'Row level security left off on table %, owned by %, not by %',
                t.name, t.owner, current_user;
        ELSIF NOT t.on AND t.forced THEN
            RAISE WARNING 'Row level security left off on table %: FORCE is set, so turning it on would shut its owner % out',
                t.name, t.owner;
        ELSE
            IF NOT t.on THEN
                EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t.name);
            END IF;
            IF t.has_policy THEN
                RAISE WARNING 'Table % carries a policy: row level security is on, and that policy decides who reaches it',
                    t.name;
            END IF;
        END IF;
    END LOOP;
END $$;
