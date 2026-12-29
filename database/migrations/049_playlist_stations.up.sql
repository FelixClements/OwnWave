-- Playlist stations (docs/adr/0013, issue #196): a personal station of one
-- personal playlist. Go (internal/stations) writes these columns. Deleting the
-- playlist deletes its station, for which internal/personal takes the locks
-- first.
ALTER TABLE stations ADD COLUMN personal_playlist_id UUID REFERENCES personal_playlists(id) ON DELETE CASCADE;
-- FALSE: the station is called as its playlist is, also after a rename. TRUE:
-- the user gave it stations.name.
ALTER TABLE stations ADD COLUMN own_name BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE stations ADD CONSTRAINT stations_playlist_check CHECK (personal_playlist_id IS NULL OR (
    user_id IS NOT NULL AND auto_genre IS NULL AND artist_id IS NULL AND song_track_id IS NULL AND daily IS NULL
    AND NOT all_playlists AND genres = '{}'
));
-- One station per playlist, and so per user: a playlist has one owner.
CREATE UNIQUE INDEX idx_stations_personal_playlist ON stations (personal_playlist_id) WHERE personal_playlist_id IS NOT NULL;
