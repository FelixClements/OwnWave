package stations

import (
	"context"
	"errors"
	"fmt"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/auth"
)

// Artist stations (docs/adr/0009): a personal station that plays every song
// crediting one artist and, with Enhance, similar songs. They are custom
// stations to clients, marked by Station.Artist: a kind of their own would
// break the installed Android apps, whose client knows only two.
const (
	// similarPerSong is how many of each song's nearest songs may be similar
	// songs. Some lists have grown longer for a playlist (ADR 0007) and would
	// otherwise count for more.
	similarPerSong = 20
	// artistStationSongs is how many songs an artist station has at least,
	// when there are enough similar songs. An artist with more than half of
	// it gets one similar song per song. A playlist station goes by it too.
	artistStationSongs = 40

	anArtistStation = "an artist station"
)

// artistSongs is Definition.where for an artist station. The set follows from
// the library alone: what the user banned or hid leaves it without another
// song taking its place.
func (d Definition) artistSongs(args *sqlArgs) string {
	return songsOfArtist(args.add(d.ArtistID)+`::uuid`, d.Enhance)
}

// songsOfArtist is artistSongs for the artist whose id this SQL gives.
func songsOfArtist(artist string, similar bool) string {
	return withSimilarSongs(`SELECT tc.track_id FROM track_credits tc
		WHERE tc.artist_id = `+artist+`
		  AND NOT EXISTS (SELECT 1 FROM track_copies c WHERE c.track_id = tc.track_id)`, `own`, similar)
}

// withSimilarSongs is an SQL predicate on `tracks t` for the songs of the query
// own and, if they are asked for, similar songs. Those come from the neighbour
// lists of leads, which are songs of own: the ones on most lists first.
func withSimilarSongs(own, leads string, similar bool) string {
	if !similar {
		return `t.id IN (` + own + `)`
	}
	// A neighbour that was deleted or became a copy since the lists were last
	// updated is skipped. LATERAL reads each song's list by its key; a window
	// over the lists made Postgres read all of them for the larger artists.
	return `t.id IN (
		WITH own AS MATERIALIZED (` + own + `)
		SELECT track_id FROM own
		UNION ALL
		(SELECT n.neighbour_id
		 FROM ` + leads + ` lead CROSS JOIN LATERAL (
			SELECT sn.neighbour_id, sn.similarity FROM song_neighbours sn
			WHERE sn.song_id = lead.track_id
			ORDER BY sn.similarity DESC, sn.neighbour_id LIMIT ` + fmt.Sprint(similarPerSong) + `
		 ) n
		 JOIN tracks nt ON nt.id = n.neighbour_id
		 WHERE n.neighbour_id NOT IN (SELECT track_id FROM own)
		   AND NOT EXISTS (SELECT 1 FROM track_copies c WHERE c.track_id = n.neighbour_id)
		 GROUP BY n.neighbour_id
		 ORDER BY COUNT(*) DESC, MAX(n.similarity) DESC, n.neighbour_id
		 LIMIT (SELECT GREATEST(COUNT(*), ` + fmt.Sprint(artistStationSongs) + ` - COUNT(*)) FROM own)))`
}

// similar is an SQL predicate on the songs `tracks t` the definition plays:
// this one is a similar song of an artist or playlist station, not the
// artist's or on the playlist.
func (d Definition) similar(args *sqlArgs) string {
	if d.PersonalPlaylistID != "" {
		return `t.id NOT IN (` + d.playlistSongs(args) + `)`
	}
	if d.ArtistID == "" {
		return `FALSE`
	}
	return `NOT EXISTS (SELECT 1 FROM track_credits oc WHERE oc.track_id = t.id AND oc.artist_id = ` + args.add(d.ArtistID) + `::uuid)`
}

// SimilarCount is how many similar songs a station of the artist plays, the
// user's bans and hides aside.
func (s *Service) SimilarCount(ctx context.Context, artistID string) (int, error) {
	d := Definition{ArtistID: artistID, Enhance: true}
	args := sqlArgs{}
	var n int
	err := s.pool.QueryRow(ctx, `SELECT COUNT(*) FROM tracks t WHERE `+d.where(&args)+` AND `+d.similar(&args), args...).Scan(&n)
	return n, err
}

// ForArtist returns the user's station of the artist, nil when they have none.
func (s *Service) ForArtist(ctx context.Context, userID, artistID string) (*Station, error) {
	var id string
	err := s.pool.QueryRow(ctx, `
		SELECT id::text FROM stations WHERE artist_id = $1::uuid AND user_id = $2::uuid
	`, artistID, userID).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	st, err := s.Get(ctx, userID, id)
	if errors.Is(err, ErrNotFound) { // deleted in between
		return nil, nil
	}
	return &st, err
}

// createForArtist stores the user's station of an artist, or returns the one
// they have as it is. It is personal, for admins too.
func (s *Service) createForArtist(ctx context.Context, user auth.User, req Request) (Station, error) {
	if err := req.refusePool(anArtistStation); err != nil {
		return Station{}, err
	}
	artist, err := uuid.Parse(*req.ArtistID)
	if err != nil {
		return Station{}, fmt.Errorf("%w: artist_id must be a valid id", ErrInvalid)
	}
	name, err := req.givenName()
	if err != nil {
		return Station{}, err
	}
	// The unique index settles two requests at once: the second waits for the
	// first and then inserts nothing. The lock keeps the artist sync from
	// removing the artist in between.
	if _, err := s.pool.Exec(ctx, `
		INSERT INTO stations (user_id, name, artist_id, enhance)
		SELECT $1::uuid, COALESCE($3, rtrim(left(a.name, $4))), a.id, $5
		FROM credited_artists a
		WHERE a.id = $2::uuid AND EXISTS (
			SELECT 1 FROM track_credits tc WHERE tc.artist_id = a.id
			  AND NOT EXISTS (SELECT 1 FROM track_copies c WHERE c.track_id = tc.track_id))
		FOR KEY SHARE OF a
		ON CONFLICT (artist_id, user_id) WHERE artist_id IS NOT NULL DO NOTHING
	`, user.ID, artist.String(), name, maxNameLen, req.similarSongs(true)); err != nil {
		return Station{}, err
	}
	st, err := s.ForArtist(ctx, user.ID, artist.String())
	if err != nil {
		return Station{}, err
	}
	if st == nil {
		return Station{}, fmt.Errorf("%w: no song in the library credits this artist", ErrInvalid)
	}
	return *st, nil
}

// updateArtistStation changes an artist station's name and similar songs.
func (s *Service) updateArtistStation(ctx context.Context, userID string, st Station, name string, req Request) (Station, error) {
	if err := req.refusePool(anArtistStation); err != nil {
		return Station{}, err
	}
	if _, err := s.pool.Exec(ctx, `
		UPDATE stations SET name = $2, enhance = $3, updated_at = NOW() WHERE id = $1::uuid
	`, st.ID, name, req.similarSongs(st.Enhance)); err != nil {
		return Station{}, err
	}
	return s.Get(ctx, userID, st.ID)
}

// similarSongs is the similar songs switch of an artist or playlist station as
// the request sets it. Enhance does too: it is the button apps from before
// these stations show.
func (r Request) similarSongs(current bool) bool {
	switch {
	case r.SimilarSongs != nil:
		return *r.SimilarSongs
	case r.Enhance != nil:
		return *r.Enhance
	}
	return current
}
