package library

import (
	"context"
	"errors"
	"strings"
	"unicode"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/artists"
)

// ErrNotFound is returned for an artist that does not exist.
var ErrNotFound = errors.New("not found")

// Artist is a credited artist (CONTEXT.md: Artist).
type Artist struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	// SongCount counts the songs that credit the artist, copies once.
	SongCount int `json:"song_count"`
}

// Release is an artist's songs on one release, or those without a release:
// then ID and Title are nil.
type Release struct {
	ID    *string `json:"id,omitempty"`
	Title *string `json:"title,omitempty"`
	Songs []Track `json:"songs"`
}

// bestCopy is an SQL predicate that holds for a file of track_credits tc
// that is its song's best copy. It is not spelled through songs.best_copy,
// which Postgres estimates badly (see Definition.where in stations).
const bestCopy = `NOT EXISTS (SELECT 1 FROM track_copies c WHERE c.track_id = tc.track_id)`

// artistsSQL selects every artist a with songs as n.songs.
const artistsSQL = `
	SELECT a.id::text, a.name, n.songs
	FROM credited_artists a
	JOIN (
		SELECT tc.artist_id, COUNT(*)::int AS songs FROM track_credits tc WHERE ` + bestCopy + ` GROUP BY tc.artist_id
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

// searchArtists finds up to 20 artists whose name contains every word of the
// query, whatever its case and accents: the whole name first, then names
// that start with the query, then names with a word that does, and among
// those the artists with the most songs first.
func (s *Service) searchArtists(ctx context.Context, query string) ([]Artist, error) {
	key := artists.Key(query)
	return s.queryArtists(ctx, artistsSQL+`
		WHERE NOT EXISTS (SELECT 1 FROM unnest($1::text[]) w WHERE strpos(a.name_key, w) = 0)
		ORDER BY CASE WHEN a.name_key = $2 THEN 0
		              WHEN starts_with(a.name_key, $2) THEN 1
		              WHEN strpos(a.name_key, ' ' || $2) > 0 THEN 2
		              ELSE 3 END,
		         n.songs DESC, a.name_key
		LIMIT 20
	`, searchWords(key), key)
}

// searchWords splits a search into words without the punctuation around
// them, so "carl cox!" finds Carl Cox. A search of punctuation only keeps
// it: !!! is an artist.
func searchWords(key string) []string {
	var words []string
	for _, w := range strings.Fields(key) {
		w = strings.TrimFunc(w, func(r rune) bool { return !unicode.IsLetter(r) && !unicode.IsDigit(r) })
		if w != "" {
			words = append(words, w)
		}
	}
	if len(words) == 0 {
		return strings.Fields(key)
	}
	return words
}

// GetArtist returns an artist; ErrNotFound for an unknown id.
func (s *Service) GetArtist(ctx context.Context, id string) (Artist, error) {
	var a Artist
	err := s.pool.QueryRow(ctx, `
		SELECT a.id::text, a.name, (SELECT COUNT(*) FROM track_credits tc WHERE tc.artist_id = a.id AND `+bestCopy+`)::int
		FROM credited_artists a WHERE a.id = $1::uuid
	`, id).Scan(&a.ID, &a.Name, &a.SongCount)
	if errors.Is(err, pgx.ErrNoRows) {
		return a, ErrNotFound
	}
	return a, err
}

// ArtistReleases returns the songs that credit the artist, by release: the
// release with the most of them first, its songs by track number. Songs
// without a release come last; the scan files songs without an album tag
// under "Unknown Album", which is none.
func (s *Service) ArtistReleases(ctx context.Context, artistID string) ([]Release, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT r.id::text, r.title, t.id::text, t.title, a.name, al.title, t.path, t.track_number,
		       t.duration_seconds, t.sample_rate, t.channels
		FROM track_credits tc
		JOIN tracks t ON t.id = tc.track_id
		LEFT JOIN artists a ON a.id = t.artist_id
		LEFT JOIN albums al ON al.id = t.album_id
		LEFT JOIN releases r ON r.id = t.release_id AND (r.mb_release_id IS NOT NULL OR r.title <> 'Unknown Album')
		WHERE tc.artist_id = $1::uuid AND `+bestCopy+`
		ORDER BY r.id IS NULL, COUNT(*) OVER (PARTITION BY r.id) DESC, r.title, r.id,
		         t.track_number NULLS LAST, t.title, t.id
	`, artistID)
	if err != nil {
		return nil, err
	}
	releases, songs := []Release{}, []Track{}
	var counts []int
	var r Release
	var t Track
	if _, err := pgx.ForEachRow(rows, []any{&r.ID, &r.Title, &t.ID, &t.Title, &t.Artist, &t.Album, &t.Path, &t.TrackNumber,
		&t.DurationSeconds, &t.SampleRate, &t.Channels}, func() error {
		if n := len(releases); n == 0 || !sameID(releases[n-1].ID, r.ID) {
			releases, counts = append(releases, r), append(counts, 0)
		}
		counts[len(counts)-1]++
		songs = append(songs, t)
		return nil
	}); err != nil {
		return nil, err
	}
	if err := AttachArtists(ctx, s.pool, songs); err != nil {
		return nil, err
	}
	for i, n := range counts {
		releases[i].Songs, songs = songs[:n:n], songs[n:]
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
			WHERE tc.artist_id = $1::uuid AND `+bestCopy+`
			ORDER BY COALESCE(t.album_id, t.id), t.id
		) x ORDER BY md5(id) LIMIT $2
	`, artistID, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}
