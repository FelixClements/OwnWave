// Package library reads the music library: tracks, albums and artists.
//
// Python's analytics service owns the library's tables, and internal/artists
// the credited artists (ADR 0005); this package only reads them.
package library

import (
	"context"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/search"
)

// Service reads the library tables.
type Service struct {
	pool  *pgxpool.Pool
	texts textCache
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
	// MatchRank is how well a song answers a search; nil elsewhere.
	MatchRank *int `json:"match_rank,omitempty"`
	Taste
	// Artists are the credited artists in Artist.
	Artists []artists.Ref `json:"artists,omitempty"`
}

type Album struct {
	ID    string `json:"id"`
	Title string `json:"title"`
}

// GetTrack returns one file as the user sees it in a list, with its loudness;
// pgx.ErrNoRows when there is none.
func (s *Service) GetTrack(ctx context.Context, userID, id string) (Track, error) {
	tracks, err := QueryTracks(ctx, s.pool, userID, `WHERE t.id = $1::uuid`, id)
	if err != nil {
		return Track{}, err
	}
	if len(tracks) == 0 {
		return Track{}, pgx.ErrNoRows
	}
	err = s.pool.QueryRow(ctx, `SELECT loudness FROM audio_features WHERE track_id = $1::uuid`, id).Scan(&tracks[0].Loudness)
	if errors.Is(err, pgx.ErrNoRows) { // not analysed yet
		err = nil
	}
	return tracks[0], err
}

// GetTrackByID returns what serving the file takes: its path and loudness.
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

// StoredFile is a track's file as the last scan saw it.
type StoredFile struct {
	Path     string
	Size     *int64
	ModTime  *time.Time
	Loudness *float64
}

// StoredFiles returns the files of those tracks that exist, by track id.
func (s *Service) StoredFiles(ctx context.Context, ids []string) (map[string]StoredFile, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT t.id::text, t.path, t.file_size, t.file_mtime, af.loudness
		FROM tracks t
		LEFT JOIN audio_features af ON af.track_id = t.id
		WHERE t.id = ANY($1::uuid[])
	`, ids)
	if err != nil {
		return nil, err
	}
	files := make(map[string]StoredFile, len(ids))
	var id string
	var f StoredFile
	_, err = pgx.ForEachRow(rows, []any{&id, &f.Path, &f.Size, &f.ModTime, &f.Loudness}, func() error { files[id] = f; return nil })
	return files, err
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

// ListTracks is a page of the library: every file by title, or with a text
// to filter by the songs that match it, best first (see Search).
func (s *Service) ListTracks(ctx context.Context, userID string, limit, offset int, text string) ([]Track, error) {
	if q := search.Parse(text); !q.Empty() {
		return s.filterTracks(ctx, userID, limit, offset, q)
	}
	return QueryTracks(ctx, s.pool, userID, `ORDER BY t.title, t.id LIMIT $1 OFFSET $2`, limit, offset)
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

func (s *Service) CountTracks(ctx context.Context) (int, error) {
	var count int
	err := s.pool.QueryRow(ctx, `SELECT COUNT(*) FROM tracks`).Scan(&count)
	return count, err
}
