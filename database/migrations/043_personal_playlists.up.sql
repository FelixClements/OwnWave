-- Personal playlists (docs/adr/0012, issue #186): made by one user from
-- library songs, and seen by nobody else. They are not rows in playlists,
-- which holds the Spotify playlists. Go (internal/personal) is the only
-- writer of both tables.
CREATE TABLE personal_playlists (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    -- Two playlists of one user may have the same name.
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- When its owner last changed it.
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- When songs were last added, or when it was made.
    last_used_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- Goes up with every change its owner makes to the entries. The database
    -- also deletes entries, with their file. That does not count here, and
    -- need not: together with the number of entries this still tells any two
    -- states apart (personal.versionOf).
    revision BIGINT NOT NULL DEFAULT 0
);
CREATE INDEX idx_personal_playlists_user ON personal_playlists (user_id);

CREATE TABLE personal_playlist_entries (
    -- An entry has its own id: a song can be on a playlist twice.
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    playlist_id UUID NOT NULL REFERENCES personal_playlists(id) ON DELETE CASCADE,
    -- The file that was added. The entry goes with it. A moved file keeps its
    -- id (docs/adr/0005) and so its entries.
    track_id UUID NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    -- The order, with room between two entries for others. Deferrable, so
    -- that one UPDATE can number all entries again.
    position BIGINT NOT NULL,
    added_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT personal_playlist_entries_position UNIQUE (playlist_id, position) DEFERRABLE INITIALLY IMMEDIATE
);
-- For the cascade when a scan deletes tracks.
CREATE INDEX idx_personal_playlist_entries_track ON personal_playlist_entries (track_id);
