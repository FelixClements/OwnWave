-- The version before does not know this sort.
DELETE FROM stations WHERE daily = 'rediscover';
-- There, a day that is taken has its mixes.
DELETE FROM daily_station_runs WHERE NOT listened;
ALTER TABLE daily_station_runs DROP COLUMN IF EXISTS listened;
