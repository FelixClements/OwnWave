-- Artist stations (docs/adr/0009, issue #165): a personal station that plays
-- one credited artist's songs. Its enhance column is the "similar songs"
-- switch. Without ON DELETE on purpose: the artist sync keeps an artist
-- without songs while a station uses them, so the station fills again when
-- songs return.
ALTER TABLE stations
    ADD COLUMN artist_id UUID REFERENCES credited_artists(id),
    ADD CONSTRAINT stations_artist_personal CHECK (
        artist_id IS NULL
        OR (user_id IS NOT NULL AND auto_genre IS NULL AND NOT all_playlists AND genres = '{}')
    );

-- At most one station per user and artist. The artist comes first, so it
-- also finds the stations that use an artist.
CREATE UNIQUE INDEX idx_stations_artist ON stations (artist_id, user_id) WHERE artist_id IS NOT NULL;
