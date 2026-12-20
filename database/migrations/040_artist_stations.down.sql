-- Without its artist such a station would play nothing.
DELETE FROM stations WHERE artist_id IS NOT NULL;
DROP INDEX IF EXISTS idx_stations_artist;
ALTER TABLE stations
    DROP CONSTRAINT IF EXISTS stations_artist_personal,
    DROP COLUMN IF EXISTS artist_id;
