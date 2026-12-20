-- Credited artists (docs/adr/0009, issue #164). A row in artists is a song's
-- whole credit, such as "Virtua; Akraa"; these tables hold each artist in it.
-- Go's pipeline (internal/artists) is the only writer. The first background
-- run after this migration fills both tables.
CREATE TABLE credited_artists (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    -- The spelling most of the artist's songs use.
    name TEXT NOT NULL,
    -- The name without case, accents and extra spaces (artists.Key): what
    -- makes two names one artist.
    name_key TEXT NOT NULL UNIQUE
);

-- Which artists each library file credits. Copies have their own rows: count
-- songs through the files without a track_copies row.
CREATE TABLE track_credits (
    track_id UUID NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    artist_id UUID NOT NULL REFERENCES credited_artists(id) ON DELETE CASCADE,
    -- The artist's place in the credit, from 0.
    position INT NOT NULL,
    PRIMARY KEY (track_id, artist_id)
);
CREATE INDEX idx_track_credits_artist ON track_credits (artist_id);
