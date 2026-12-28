-- Saved releases and followed artists (docs/adr/0012, issue #189): what one
-- user keeps in their library, and nobody else sees. Go (internal/personal)
-- is the only writer of both tables.
CREATE TABLE saved_releases (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    -- No foreign key on purpose, here and in track_ids: a scan deletes a
    -- release and makes it again under another id when its files gain a
    -- MusicBrainz id or their folder or title changes. The save must live
    -- through that, and a scan never waits for a save or the other way round.
    release_id UUID NOT NULL,
    saved_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- The release's files, by which the save finds it again: a file keeps its
    -- id when it is tagged again or moved (docs/adr/0005).
    track_ids UUID[] NOT NULL,
    -- What the scan knows the release by, to find it when its files have left
    -- the library and come back under new ids.
    mb_release_id TEXT,
    folder TEXT NOT NULL,
    title TEXT NOT NULL,
    album_artist TEXT,
    -- Releases this save was on before. A device that still shows one of them
    -- can take the save off by it.
    former_ids UUID[] NOT NULL DEFAULT '{}',
    UNIQUE (user_id, release_id)
);

CREATE TABLE followed_artists (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    -- Without ON DELETE on purpose, as stations.artist_id: the artist sync
    -- keeps an artist without songs while someone follows them.
    artist_id UUID NOT NULL REFERENCES credited_artists(id),
    followed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, artist_id)
);
-- Who follows an artist: the artist sync asks for each one without songs.
CREATE INDEX idx_followed_artists_artist ON followed_artists (artist_id);
