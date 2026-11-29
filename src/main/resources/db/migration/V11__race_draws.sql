-- Lightning Kart, phase 2 release 3: Lucky Draw. The items a person has drawn in a course, one row per
-- draw for checking a complaint, and on race_garages the four counts towards the guarantees.
-- Empty tables and columns only, with defaults: no row moves or changes here, and the server of today
-- reads none of it. Guarded: a database baselined at V1 is only assumed to match it.

-- What a person owns in a course beyond the seven starters, which everyone owns and are never stored.
CREATE TABLE IF NOT EXISTS race_items (
    user_id     varchar(50) NOT NULL,
    course_id   varchar(50) NOT NULL,
    item_id     varchar(50) NOT NULL,   -- an id of application.race.items and of the game's catalogue
    created_at  bigint      NOT NULL,
    CONSTRAINT race_items_pkey PRIMARY KEY (user_id, course_id, item_id),
    CONSTRAINT race_items_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT race_items_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id)
);

-- One row per draw: a ten-draw writes ten. Never updated or deleted by the code.
CREATE TABLE IF NOT EXISTS race_draws (
    id          varchar(50) NOT NULL,
    user_id     varchar(50) NOT NULL,
    course_id   varchar(50) NOT NULL,
    kind        varchar(20) NOT NULL,   -- the tab: character or kart
    item_id     varchar(50) NOT NULL,
    duplicate   boolean     NOT NULL,   -- already owned, so it turned into gold
    refund      integer     NOT NULL,   -- the gold it turned into; 0 when granted
    created_at  bigint      NOT NULL,
    CONSTRAINT race_draws_pkey PRIMARY KEY (id),
    CONSTRAINT race_draws_user_id_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT race_draws_course_id_fkey FOREIGN KEY (course_id) REFERENCES courses (id),
    CONSTRAINT race_draws_kind_check CHECK (kind IN ('character', 'kart'))
);

-- Per tab: draws since the last Rare or better, and draws since the last Legendary.
ALTER TABLE IF EXISTS race_garages ADD COLUMN IF NOT EXISTS character_since_rare integer NOT NULL DEFAULT 0;
ALTER TABLE IF EXISTS race_garages ADD COLUMN IF NOT EXISTS character_since_legendary integer NOT NULL DEFAULT 0;
ALTER TABLE IF EXISTS race_garages ADD COLUMN IF NOT EXISTS kart_since_rare integer NOT NULL DEFAULT 0;
ALTER TABLE IF EXISTS race_garages ADD COLUMN IF NOT EXISTS kart_since_legendary integer NOT NULL DEFAULT 0;

-- Row level security with no policy, as V10 does for race_garages and game_wallets: only the tables'
-- owner, the role the server connects as, reaches these rows. Not FORCE: the owner stays outside it.
ALTER TABLE IF EXISTS race_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE IF EXISTS race_draws ENABLE ROW LEVEL SECURITY;
