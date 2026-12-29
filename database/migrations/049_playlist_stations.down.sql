-- The version before would show them as stations without playlists.
DELETE FROM stations WHERE personal_playlist_id IS NOT NULL;
DROP INDEX IF EXISTS idx_stations_personal_playlist;
ALTER TABLE stations DROP CONSTRAINT IF EXISTS stations_playlist_check;
ALTER TABLE stations DROP COLUMN IF EXISTS own_name;
ALTER TABLE stations DROP COLUMN IF EXISTS personal_playlist_id;
