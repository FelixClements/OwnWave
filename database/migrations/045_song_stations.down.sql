-- Without its song such a station would play nothing.
DELETE FROM stations WHERE song_track_id IS NOT NULL;
ALTER TABLE stations
    DROP CONSTRAINT IF EXISTS stations_song_personal,
    DROP COLUMN IF EXISTS similar_ids,
    DROP COLUMN IF EXISTS song_seconds,
    DROP COLUMN IF EXISTS song_artist,
    DROP COLUMN IF EXISTS song_title,
    DROP COLUMN IF EXISTS song_track_id;
