-- Listens (issue #176): one row per time a song was played, with how long it
-- was heard and how it ended. Go (internal/listening) is the only writer.
-- listening_history stays the source for station order and "Recently played".
--
-- Raw data only: whether a listen was a skip is worked out when it is read
-- (listening.Skipped).
CREATE TABLE listens (
    -- Made by the client, so a report sent twice counts once. It is unique
    -- per user only: nobody can take or probe another user's ids.
    id UUID NOT NULL,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    -- A listen says nothing without its song, so it goes with the file, as
    -- listening_history does. A moved file keeps its id (docs/adr/0005).
    track_id UUID NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    started_at TIMESTAMPTZ NOT NULL,
    -- Time spent playing, without pauses and jumps. NaN fails the check too:
    -- Postgres sorts it above every number.
    seconds_heard DOUBLE PRECISION NOT NULL CHECK (seconds_heard BETWEEN 0 AND 86400),
    end_reason TEXT NOT NULL
        CHECK (end_reason IN ('finished', 'next', 'previous', 'removed', 'replaced', 'stopped')),
    -- What it was played from, such as 'station' or 'liked'. No CHECK on the
    -- type: later features add their own.
    from_type TEXT NOT NULL,
    -- The station, release, playlist or artist. It points to several tables,
    -- so it has no foreign key and may name something that is gone by now.
    from_id UUID,
    PRIMARY KEY (user_id, id)
);

-- A user's listens by time: what was played last, and since when.
CREATE INDEX idx_listens_user_started ON listens (user_id, started_at DESC);
-- A song's listens, also for the cascade when a scan deletes tracks.
CREATE INDEX idx_listens_track ON listens (track_id);
