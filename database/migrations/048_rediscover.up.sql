-- Rediscover (docs/adr/0013, issue #195) is a second sort of daily station,
-- 'rediscover' in stations.daily. Unlike the mixes it is also made for users who
-- have stopped listening. FALSE says that a day's run was for such a user, so
-- the mixes are still to come if they listen again that day.
ALTER TABLE daily_station_runs ADD COLUMN listened BOOLEAN NOT NULL DEFAULT TRUE;
