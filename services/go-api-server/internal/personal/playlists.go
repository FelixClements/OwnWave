// Package personal keeps what belongs to one user alone (docs/adr/0012):
// personal playlists, which are not the Spotify playlists of package playlists,
// saved releases and followed artists.
//
// It is the only writer of personal_playlists, personal_playlist_entries,
// saved_releases and followed_artists (ADR 0005). Every function for a request
// takes the user and finds only what is theirs: a playlist of anybody else is
// ErrNotFound, for admins too.
package personal

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"ownwave/api/internal/library"
)

const (
	// MaxSongs is how many songs a playlist holds.
	MaxSongs = 10_000
	// maxChange caps the songs or entries of one change. A longer list takes
	// several.
	maxChange = 1000
	// maxNameLen is in characters.
	maxNameLen = 100
)

var (
	// ErrNotFound is a playlist that is not there or not the user's.
	ErrNotFound = errors.New("playlist not found")
	// ErrEntryNotFound is an entry to move that is not on the playlist.
	ErrEntryNotFound = errors.New("this song is no longer on the playlist")
	// ErrStale is an entry to move behind that is not on the playlist.
	ErrStale = errors.New("the playlist has changed; read it again")
	// ErrFull is more than MaxSongs.
	ErrFull = errors.New("a playlist holds at most 10,000 songs")
	// ErrBusy is a library scan that keeps the songs locked for too long.
	ErrBusy = errors.New("the library is being scanned; try again in a minute")
	// ErrInvalid is input that is never right. It is wrapped with the reason.
	ErrInvalid = errors.New("invalid")
)

type Service struct {
	pool *pgxpool.Pool
	// patience is how long a change waits for a library scan.
	patience time.Duration
}

func NewService(pool *pgxpool.Pool) *Service {
	return &Service{pool: pool, patience: 5 * time.Second}
}

// Playlist is a personal playlist without its entries.
type Playlist struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	// SongCount counts the entries, those with a banned song too.
	SongCount       int       `json:"song_count"`
	DurationSeconds float64   `json:"duration_seconds"`
	CreatedAt       time.Time `json:"created_at"`
	// UpdatedAt is when its owner last changed it, LastUsedAt when songs were
	// last added.
	UpdatedAt  time.Time `json:"updated_at"`
	LastUsedAt time.Time `json:"last_used_at"`
	// Version differs whenever the entries or their order do.
	Version string `json:"version"`
	// PreviousVersion is only there in the answer to a change: the version just
	// before it, or the present one when nothing changed. A client that had
	// another one has missed something.
	PreviousVersion string `json:"previous_version,omitempty"`

	revision int64
}

// Entry is a song on a playlist.
type Entry struct {
	ID      string    `json:"id"`
	AddedAt time.Time `json:"added_at"`
	// Track is the file that was added, not its song's best copy.
	Track library.Track `json:"track"`
}

// versionOf tells two states of a playlist's entries apart. Every change by
// its owner takes the next revision. Between two of those, entries can only
// go, with files that leave the library, so then the count differs. Deleting
// a file thus need not write to the playlist, and a scan never waits for one.
func versionOf(revision int64, entries int) string {
	return fmt.Sprintf("%d-%d", revision, entries)
}

// playlists reads the user's playlists p. rest is what follows the WHERE on
// the owner. The entries of all of them are counted in one go.
func playlists(ctx context.Context, q interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
}, userID, rest string, args ...any) ([]Playlist, error) {
	rows, err := q.Query(ctx, `
		SELECT p.id::text, p.name, COUNT(t.id), COALESCE(SUM(t.duration_seconds), 0),
		       p.created_at, p.updated_at, p.last_used_at, p.revision
		FROM personal_playlists p
		LEFT JOIN personal_playlist_entries e ON e.playlist_id = p.id
		LEFT JOIN tracks t ON t.id = e.track_id
		WHERE p.user_id = $1::uuid `+rest+`
		GROUP BY p.id
		ORDER BY p.last_used_at DESC, p.id
	`, append([]any{userID}, args...)...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (Playlist, error) {
		var p Playlist
		err := row.Scan(&p.ID, &p.Name, &p.SongCount, &p.DurationSeconds, &p.CreatedAt, &p.UpdatedAt, &p.LastUsedAt, &p.revision)
		p.Version = versionOf(p.revision, p.SongCount)
		return p, err
	})
}

// playlist reads one of the user's playlists.
func playlist(ctx context.Context, tx pgx.Tx, userID, id string) (Playlist, error) {
	found, err := playlists(ctx, tx, userID, `AND p.id = $2::uuid`, id)
	if err != nil {
		return Playlist{}, err
	}
	if len(found) == 0 {
		return Playlist{}, ErrNotFound
	}
	return found[0], nil
}

// unchanged is the answer to a change that left the entries as they were.
func unchanged(ctx context.Context, tx pgx.Tx, userID, id string) (Playlist, error) {
	p, err := playlist(ctx, tx, userID, id)
	p.PreviousVersion = p.Version
	return p, err
}

// List returns the user's playlists, the last used first.
func (s *Service) List(ctx context.Context, userID string) ([]Playlist, error) {
	return playlists(ctx, s.pool, userID, ``)
}

// ByID returns those of these playlists that are the user's.
func (s *Service) ByID(ctx context.Context, userID string, ids []string) ([]Playlist, error) {
	return playlists(ctx, s.pool, userID, `AND p.id = ANY($2::uuid[])`, ids)
}

// Get returns a playlist and a page of its entries in order. Both are of one
// moment, so the version is that of the page.
func (s *Service) Get(ctx context.Context, userID, id string, limit, offset int) (p Playlist, entries []Entry, err error) {
	err = pgx.BeginTxFunc(ctx, s.pool, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly}, func(tx pgx.Tx) error {
		if p, err = playlist(ctx, tx, userID, id); err != nil {
			return err
		}
		entries, err = page(ctx, tx, userID, id, limit, offset)
		return err
	})
	return p, entries, err
}

func page(ctx context.Context, tx pgx.Tx, userID, id string, limit, offset int) ([]Entry, error) {
	rows, err := tx.Query(ctx, `
		SELECT id::text, track_id::text, added_at FROM personal_playlist_entries
		WHERE playlist_id = $1::uuid ORDER BY position LIMIT $2 OFFSET $3
	`, id, limit, offset)
	if err != nil {
		return nil, err
	}
	entries, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (Entry, error) {
		var e Entry
		err := row.Scan(&e.ID, &e.Track.ID, &e.AddedAt)
		return e, err
	})
	if err != nil {
		return nil, err
	}
	ids := make([]string, len(entries))
	for i, e := range entries {
		ids[i] = e.Track.ID
	}
	tracks, err := library.QueryTracks(ctx, tx, userID, `WHERE t.id = ANY($1::uuid[])`, ids)
	if err != nil {
		return nil, err
	}
	byID := make(map[string]library.Track, len(tracks))
	for _, t := range tracks {
		byID[t.ID] = t
	}
	for i := range entries {
		entries[i].Track = byID[entries[i].Track.ID]
	}
	return entries, nil
}

// CoverCandidates returns up to limit of the playlist's files, in its order,
// to take cover art from.
func (s *Service) CoverCandidates(ctx context.Context, userID, id string, limit int) ([]string, error) {
	var ids []string
	err := s.pool.QueryRow(ctx, `
		SELECT ARRAY(SELECT e.track_id::text FROM personal_playlist_entries e WHERE e.playlist_id = p.id ORDER BY e.position LIMIT $3)
		FROM personal_playlists p WHERE p.id = $2::uuid AND p.user_id = $1::uuid
	`, userID, id, limit).Scan(&ids)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrNotFound
	}
	return ids, err
}

// validName trims a name and checks it.
func validName(name string) (string, error) {
	name = strings.TrimSpace(name)
	switch {
	case strings.IndexFunc(name, unicode.IsControl) >= 0: // Postgres takes no NUL
		return "", fmt.Errorf("%w: name must not contain control characters", ErrInvalid)
	case strings.IndexFunc(name, unicode.IsGraphic) < 0:
		return "", fmt.Errorf("%w: name is required", ErrInvalid)
	case len([]rune(name)) > maxNameLen:
		return "", fmt.Errorf("%w: name is longer than %d characters", ErrInvalid, maxNameLen)
	}
	return name, nil
}

// Create makes an empty playlist.
func (s *Service) Create(ctx context.Context, userID, name string) (p Playlist, err error) {
	if name, err = validName(name); err != nil {
		return p, err
	}
	err = pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		var id string
		if err := tx.QueryRow(ctx, `
			INSERT INTO personal_playlists (user_id, name) VALUES ($1::uuid, $2) RETURNING id::text
		`, userID, name).Scan(&id); err != nil {
			return err
		}
		p, err = playlist(ctx, tx, userID, id)
		return err
	})
	return p, err
}

// Rename gives the playlist another name. That is no new version.
func (s *Service) Rename(ctx context.Context, userID, id, name string) (p Playlist, err error) {
	if name, err = validName(name); err != nil {
		return p, err
	}
	err = s.change(ctx, userID, id, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, `UPDATE personal_playlists SET name = $2, updated_at = clock_timestamp() WHERE id = $1::uuid`, id, name); err != nil {
			return err
		}
		p, err = unchanged(ctx, tx, userID, id)
		return err
	})
	return p, err
}

// Delete removes the playlist with its entries, and with its station if it has
// one (stations.personal_playlist_id).
func (s *Service) Delete(ctx context.Context, userID, id string) error {
	return s.change(ctx, userID, id, func(tx pgx.Tx) error {
		if err := lockEntries(ctx, tx, id); err != nil {
			return err
		}
		if err := lockStation(ctx, tx, userID, id); err != nil {
			return err
		}
		_, err := tx.Exec(ctx, `DELETE FROM personal_playlists WHERE id = $1::uuid`, id)
		return err
	})
}
