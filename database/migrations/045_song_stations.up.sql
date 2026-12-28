-- Song stations (docs/adr/0013, issue #192): a personal station that starts
-- from one song and plays songs like it. To clients it is a custom station.
ALTER TABLE stations
    -- The file the user picked, or the one that took its place. The song is
    -- the one this file is a copy of now (the songs view). No foreign key on
    -- purpose, here and in similar_ids: the station outlives the file, and a
    -- scan never waits for a station or the other way round.
    ADD COLUMN song_track_id UUID,
    -- What the song was called when it was last in the library, to name it
    -- while it is gone and to find it when it returns as another file.
    ADD COLUMN song_title TEXT,
    ADD COLUMN song_artist TEXT,
    ADD COLUMN song_seconds DOUBLE PRECISION,
    -- The similar songs, the nearest first. Kept here so that a station still
    -- plays while its song has no neighbour list or is not in the library, and
    -- so that stations are counted without working them out again.
    ADD COLUMN similar_ids UUID[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT stations_song_personal CHECK (
        song_track_id IS NULL
        OR (user_id IS NOT NULL AND song_title IS NOT NULL AND auto_genre IS NULL
            AND artist_id IS NULL AND NOT all_playlists AND genres = '{}')
    );
