// Package library reads the music library: tracks, albums and artists.
//
// Python's analytics service owns the library's tables, and internal/artists
// the credited artists (ADR 0005); this package only reads them.
package library

import (
	"context"
	"strings"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"ownwave/api/internal/artists"
)

// Service reads the library tables.
type Service struct {
	pool *pgxpool.Pool
}

func NewService(pool *pgxpool.Pool) *Service {
	return &Service{pool: pool}
}

type Track struct {
	ID              string   `json:"id"`
	Title           string   `json:"title"`
	Artist          *string  `json:"artist,omitempty"`
	Album           *string  `json:"album,omitempty"`
	Path            string   `json:"-"`
	DiscNumber      *int     `json:"disc_number,omitempty"`
	TrackNumber     *int     `json:"track_number,omitempty"`
	DurationSeconds *float64 `json:"duration_seconds,omitempty"`
	SampleRate      *int     `json:"sample_rate,omitempty"`
	Channels        *int     `json:"channels,omitempty"`
	Loudness        *float64 `json:"loudness,omitempty"`
	// ReleaseID is the release of this file, which for a song with several
	// copies need not be the only one it is on.
	ReleaseID *string `json:"release_id,omitempty"`
	Taste
	// Artists are the credited artists in Artist.
	Artists []artists.Ref `json:"artists,omitempty"`
}

type Album struct {
	ID    string `json:"id"`
	Title string `json:"title"`
}

type SearchResults struct {
	Tracks  []Track  `json:"tracks"`
	Albums  []Album  `json:"albums"`
	Artists []Artist `json:"artists"`
}

func (s *Service) GetTrackByID(ctx context.Context, id string) (Track, error) {
	var t Track
	err := s.pool.QueryRow(ctx, `
		SELECT t.id::text, t.title, t.path, af.loudness
		FROM tracks t
		LEFT JOIN audio_features af ON t.id = af.track_id
		WHERE t.id = $1
	`, id).Scan(&t.ID, &t.Title, &t.Path, &t.Loudness)
	return t, err
}

// trackColumns are the columns Track.columns reads, from tracks t with
// trackJoins.
const (
	trackColumns = `t.id::text, t.title, a.name, al.title, t.path, t.disc_number, t.track_number,
		t.duration_seconds, t.sample_rate, t.channels, r.id::text`
	trackJoins = `
		LEFT JOIN artists a ON a.id = t.artist_id
		LEFT JOIN albums al ON al.id = t.album_id
		` + ReleaseJoin
)

func (t *Track) columns() []any {
	return []any{&t.ID, &t.Title, &t.Artist, &t.Album, &t.Path, &t.DiscNumber, &t.TrackNumber,
		&t.DurationSeconds, &t.SampleRate, &t.Channels, &t.ReleaseID}
}

// QueryTracks lists tracks t as the user sees them: with their release,
// credited artists and the user's taste. rest is the query after the joins
// to artists a, albums al and releases r, such as "WHERE t.id = $1".
func QueryTracks(ctx context.Context, q artists.Querier, userID, rest string, args ...any) ([]Track, error) {
	rows, err := q.Query(ctx, `SELECT `+trackColumns+` FROM tracks t`+trackJoins+` `+rest, args...)
	if err != nil {
		return nil, err
	}
	tracks := make([]Track, 0)
	var t Track
	if _, err := pgx.ForEachRow(rows, t.columns(), func() error { tracks = append(tracks, t); return nil }); err != nil {
		return nil, err
	}
	return tracks, attach(ctx, q, userID, tracks)
}

// attach fills in what does not come from the tracks' own query.
func attach(ctx context.Context, q artists.Querier, userID string, tracks []Track) error {
	if err := artists.Attach(ctx, q, tracks, func(t *Track) (string, *[]artists.Ref) { return t.ID, &t.Artists }); err != nil {
		return err
	}
	return AttachTaste(ctx, q, userID, tracks, func(t *Track) (string, *Taste) { return t.ID, &t.Taste })
}

func (s *Service) ListTracks(ctx context.Context, userID string, limit, offset int, q string) ([]Track, error) {
	args := []any{limit, offset}
	where := ""
	if q != "" {
		where = `WHERE t.title ILIKE $3 OR a.name ILIKE $3 OR al.title ILIKE $3`
		args = append(args, "%"+q+"%")
	}
	return QueryTracks(ctx, s.pool, userID, where+` ORDER BY t.title, t.id LIMIT $1 OFFSET $2`, args...)
}

func (s *Service) ListAlbums(ctx context.Context) ([]Album, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT id::text, title
		FROM albums
		ORDER BY title
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	albums := make([]Album, 0)
	for rows.Next() {
		var a Album
		if err := rows.Scan(&a.ID, &a.Title); err != nil {
			return nil, err
		}
		albums = append(albums, a)
	}
	return albums, rows.Err()
}

func (s *Service) Search(ctx context.Context, userID, query string) (SearchResults, error) {
	results := SearchResults{
		Tracks:  make([]Track, 0),
		Albums:  make([]Album, 0),
		Artists: make([]Artist, 0),
	}
	tsquery := strings.TrimSpace(query)
	if tsquery == "" {
		return results, nil
	}

	var err error
	if results.Artists, err = s.searchArtists(ctx, tsquery); err != nil {
		return results, err
	}

	albumRows, err := s.pool.Query(ctx, `
		SELECT id::text, title
		FROM albums
		WHERE to_tsvector('simple', title) @@ plainto_tsquery('simple', $1)
		LIMIT 20
	`, tsquery)
	if err != nil {
		return results, err
	}
	defer albumRows.Close()
	for albumRows.Next() {
		var a Album
		if err := albumRows.Scan(&a.ID, &a.Title); err != nil {
			return results, err
		}
		results.Albums = append(results.Albums, a)
	}
	if err := albumRows.Err(); err != nil {
		return results, err
	}

	results.Tracks, err = QueryTracks(ctx, s.pool, userID, `
		WHERE to_tsvector('simple', coalesce(t.title, '') || ' ' || coalesce(a.name, '') || ' ' || coalesce(al.title, '')) @@ plainto_tsquery('simple', $1)
		LIMIT 20
	`, tsquery)
	return results, err
}

func (s *Service) CountTracks(ctx context.Context) (int, error) {
	var count int
	err := s.pool.QueryRow(ctx, `SELECT COUNT(*) FROM tracks`).Scan(&count)
	return count, err
}
