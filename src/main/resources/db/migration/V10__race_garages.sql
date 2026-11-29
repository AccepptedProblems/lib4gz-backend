-- Lightning Kart, phase 2 release 2: the Garage. What the kart keeps per person and course, apart
-- from gold (which stays in game_wallets): the chosen look, and from Lucky Draw the guarantee counts.
-- An empty table, and row level security on it and on game_wallets: no data moves here. The copy of
-- each account's look into this table is a separate migration that ships with the code that reads it.
-- Guarded: a database baselined at V1 is only assumed to match it.

CREATE TABLE IF NOT EXISTS race_garages (
    user_id     varchar(50) NOT NULL,
    course_id   varchar(50) NOT NULL,
    look        jsonb,                  -- {"characterId": "...", "kartId": "..."}; null is the default look
    updated_at  bigint      NOT NULL,
    CONSTRAINT race_garages_pkey PRIMARY KEY (user_id, course_id),
    CONSTRAINT race_garages_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT race_garages_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id)
);

-- Row level security with no policy: only the tables' owner, the role the server connects as, reaches
-- these rows. Supabase's Data API reaches the public schema with other roles; without this, anyone
-- holding the project's public key could read every look and write a look or a gold balance past the
-- server. Not FORCE: the owner stays outside row level security, so the server is unchanged. The
-- server deployed before phase 2 reads neither table.
ALTER TABLE IF EXISTS race_garages ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS game_wallets ENABLE ROW LEVEL SECURITY;
