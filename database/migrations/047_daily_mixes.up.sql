-- Daily mixes (docs/adr/0013, issue #194): personal stations that OwnWave makes
-- once a day from what a user listens to. To clients they are custom stations.
ALTER TABLE stations
    -- What sort of daily station this is ('mix'); NULL for every other station.
    -- No CHECK on the sort: later ones add theirs.
    ADD COLUMN daily TEXT,
    -- The genre of a mix.
    ADD COLUMN daily_genre TEXT NOT NULL DEFAULT '',
    -- The day its songs are for, and its place among the user's daily stations.
    ADD COLUMN daily_on DATE,
    ADD COLUMN daily_place INT NOT NULL DEFAULT 0,
    -- FALSE when the last run made none: it is not listed, and still plays its
    -- last songs for a client that has its id. It is never deleted, so that it
    -- comes back with its history and hides.
    ADD COLUMN daily_active BOOLEAN NOT NULL DEFAULT FALSE,
    -- Its songs in the order they play. No foreign key, as with similar_ids.
    ADD COLUMN daily_songs UUID[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT stations_daily_personal CHECK (
        daily IS NULL
        OR (user_id IS NOT NULL AND daily_on IS NOT NULL AND auto_genre IS NULL
            AND artist_id IS NULL AND song_track_id IS NULL AND NOT all_playlists AND genres = '{}')
    );
-- One of each for a user, so that two servers cannot make it twice.
CREATE UNIQUE INDEX idx_stations_daily ON stations (user_id, daily, daily_genre) WHERE daily IS NOT NULL;

-- The last day a user's daily stations were made for, also when there was too
-- little to make any. Go (internal/stations) is the only writer.
CREATE TABLE daily_station_runs (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    day DATE NOT NULL
);
