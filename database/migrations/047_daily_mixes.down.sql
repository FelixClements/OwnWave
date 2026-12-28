DROP TABLE IF EXISTS daily_station_runs;
-- Without its songs such a station would play nothing.
DELETE FROM stations WHERE daily IS NOT NULL;
DROP INDEX IF EXISTS idx_stations_daily;
ALTER TABLE stations
    DROP CONSTRAINT IF EXISTS stations_daily_personal,
    DROP COLUMN IF EXISTS daily_songs,
    DROP COLUMN IF EXISTS daily_active,
    DROP COLUMN IF EXISTS daily_place,
    DROP COLUMN IF EXISTS daily_on,
    DROP COLUMN IF EXISTS daily_genre,
    DROP COLUMN IF EXISTS daily;
