-- Tangerine Fisher: a game's row says whether its host ended it with Close room over REST. The live
-- server reads it when a save of its game is refused, to word the close its people see.
-- One column with a constant default: no row is rewritten, every existing game reads false, no
-- other column or constraint changes, no index. The server of today neither reads nor writes it.
-- Guarded: a database baselined at V1 is only assumed to match it.

ALTER TABLE IF EXISTS fisher_games
    ADD COLUMN IF NOT EXISTS closed_by_host boolean NOT NULL DEFAULT false;
