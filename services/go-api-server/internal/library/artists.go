package library

import (
	"context"
	"errors"

	"github.com/jackc/pgx/v5"
)

// ErrNotFound is returned for an artist that does not exist.
var ErrNotFound = errors.New("not found")

// Artist is a credited artist (CONTEXT.md: Artist).
type Artist struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	// SongCount counts the songs that credit the artist, copies once.
	SongCount int `json:"song_count"`
	// MatchRank is how well the artist answers a search; nil elsewhere.
	MatchRank *int `json:"match_rank,omitempty"`
}

// Release is an artist's songs on one release, or those without a release:
// then ID and Title are nil.
type Release struct {
	ID    *string `json:"id,omitempty"`
	Title *string `json:"title,omitempty"`
	Songs []Track `json:"songs"`
}

// BestCopy is an SQL predicate that holds for a file of track_credits tc
// that is its song's best copy. It is not spelled through songs.best_copy,
// which Postgres estimates badly (see Definition.where in stations).
const BestCopy = `NOT EXISTS (SELECT 1 FROM track_copies c WHERE c.track_id = tc.track_id)`

// artistsSQL selects every artist a with songs as n.songs.
const artistsSQL = `
	SELECT a.id::text, a.name, n.songs
	FROM credited_artists a
	JOIN (
		SELECT tc.artist_id, COUNT(*)::int AS songs FROM track_credits tc WHERE ` + BestCopy + ` GROUP BY tc.artist_id
	) n ON n.artist_id = a.id`

func (s *Service) queryArtists(ctx context.Context, sql string, args ...any) ([]Artist, error) {
	rows, err := s.pool.Query(ctx, sql, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (Artist, error) {
		var a Artist
		err := row.Scan(&a.ID, &a.Name, &a.SongCount)
		return a, err
	})
}

// ListArtists returns every artist with songs, by name.
func (s *Service) ListArtists(ctx context.Context) ([]Artist, error) {
	return s.queryArtists(ctx, artistsSQL+` ORDER BY a.name_key`)
}

// ArtistVisible is an SQL predicate on credited_artists a: the user at this
// argument may know of the artist. One without songs is only kept because
// someone follows them or has a station of them (artists.Sync), so to anybody
// else they do not exist: their page would tell that somebody does.
func ArtistVisible(userArg string) string {
	return `(EXISTS (SELECT 1 FROM track_credits tc WHERE tc.artist_id = a.id AND ` + BestCopy + `)
		OR EXISTS (SELECT 1 FROM followed_artists f WHERE f.artist_id = a.id AND f.user_id = ` + userArg + `::uuid)
		OR EXISTS (SELECT 1 FROM stations st WHERE st.artist_id = a.id AND st.user_id = ` + userArg + `::uuid))`
}

// GetArtist returns an artist; ErrNotFound for one the user may not know of.
func (s *Service) GetArtist(ctx context.Context, userID, id string) (Artist, error) {
	var a Artist
	err := s.pool.QueryRow(ctx, `
		SELECT a.id::text, a.name, (SELECT COUNT(*) FROM track_credits tc WHERE tc.artist_id = a.id AND `+BestCopy+`)::int
		FROM credited_artists a WHERE a.id = $1::uuid AND `+ArtistVisible("$2")+`
	`, id, userID).Scan(&a.ID, &a.Name, &a.SongCount)
	if errors.Is(err, pgx.ErrNoRows) {
		return a, ErrNotFound
	}
	return a, err
}

// ArtistReleases returns the songs that credit the artist, by release: the
// release with the most of them first, its songs in the order of its page.
// Songs without a release come last.
func (s *Service) ArtistReleases(ctx context.Context, userID, artistID string) ([]Release, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT r.title, `+trackColumns+`
		FROM track_credits tc
		JOIN tracks t ON t.id = tc.track_id`+trackJoins+`
		WHERE tc.artist_id = $1::uuid AND `+BestCopy+`
		ORDER BY r.id IS NULL, COUNT(*) OVER (PARTITION BY r.id) DESC, r.title, r.id,
		         t.track_number NULLS LAST, t.title, t.id
	`, artistID)
	if err != nil {
		return nil, err
	}
	releases, songs := []Release{}, []Track{}
	var counts []int
	var title *string
	var t Track
	if _, err := pgx.ForEachRow(rows, append([]any{&title}, t.columns()...), func() error {
		if n := len(releases); n == 0 || !sameID(releases[n-1].ID, t.ReleaseID) {
			releases, counts = append(releases, Release{ID: t.ReleaseID, Title: title}), append(counts, 0)
		}
		counts[len(counts)-1]++
		songs = append(songs, t)
		return nil
	}); err != nil {
		return nil, err
	}
	if err := attach(ctx, s.pool, userID, songs); err != nil {
		return nil, err
	}
	for i, n := range counts {
		releases[i].Songs, songs = songs[:n:n], songs[n:]
		if releases[i].ID != nil {
			sortByDisc(releases[i].Songs)
		}
	}
	return releases, nil
}

func sameID(a, b *string) bool {
	if a == nil || b == nil {
		return a == b
	}
	return *a == *b
}

// ArtistCoverCandidates returns up to limit of the artist's songs, one per
// album, in a stable order, to take cover art from.
func (s *Service) ArtistCoverCandidates(ctx context.Context, artistID string, limit int) ([]string, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT id FROM (
			SELECT DISTINCT ON (COALESCE(t.album_id, t.id)) t.id::text AS id
			FROM track_credits tc JOIN tracks t ON t.id = tc.track_id
			WHERE tc.artist_id = $1::uuid AND `+BestCopy+`
			ORDER BY COALESCE(t.album_id, t.id), t.id
		) x ORDER BY md5(id) LIMIT $2
	`, artistID, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}
