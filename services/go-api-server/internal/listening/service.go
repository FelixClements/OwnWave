// Package listening records what each user hears and how they react to it:
// listening history, listens, likes and bans, and songs hidden on a station.
//
// It is the only writer of listening_history, listens, track_feedback and
// station_hidden_tracks (ADR 0005). Other packages, such as the station
// queue, may read those tables in SQL.
package listening

import (
	"context"
	"errors"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/library"
)

// ErrNotFound means the track to hide, or the station, does not exist.
var ErrNotFound = errors.New("not found")

// Service writes and reads a user's listening data.
type Service struct {
	pool *pgxpool.Pool
}

func NewService(pool *pgxpool.Pool) *Service {
	return &Service{pool: pool}
}

// byUserOnStation starts a statement by user $1 about station $2. me is the
// user, and station the station if they may see it, both locked until the
// statement is done: neither can go before the row that names them is stored.
// The user is locked first, as when a user is deleted with their stations.
// The other way round, the two could wait for each other.
const byUserOnStation = `
	WITH me AS MATERIALIZED (
		SELECT id FROM users WHERE id = $1::uuid FOR KEY SHARE
	), station AS MATERIALIZED (
		SELECT s.id FROM me JOIN stations s ON s.user_id = me.id OR s.user_id IS NULL
		WHERE s.id = $2::uuid FOR KEY SHARE OF s
	)`

// Record appends listening history. stationID (optional) is the station it
// was played on, the user's own or a shared one. Any other, such as one that
// was deleted meanwhile, is left out: the song was played all the same.
func (s *Service) Record(ctx context.Context, userID, trackID, stationID string) error {
	var station *string
	if id, err := uuid.Parse(stationID); err == nil {
		text := id.String()
		station = &text
	}
	_, err := s.pool.Exec(ctx, byUserOnStation+`
		INSERT INTO listening_history (user_id, track_id, station_id)
		SELECT me.id, $3::uuid, (SELECT id FROM station) FROM me
	`, userID, station, trackID)
	return err
}

// LatePlay is a play that a client reports with an id, a time or both, so that
// it can do so later and more than once.
type LatePlay struct {
	TrackID   string
	StationID string // as in Record
	// ID is made by the client; "" is none, and then every report counts.
	ID string
	// PlayedAt is when the client would have reported it, had it been online;
	// "" is now.
	PlayedAt string
}

// RecordLate appends a play as RecordListens does a listen: an id the user
// already reported is ignored, a time in the future becomes now, and a play
// that cannot be stored is left out. ok is false when that is because of its
// id or its time. A song that is gone is no fault of the client.
func (s *Service) RecordLate(ctx context.Context, userID string, p LatePlay) (ok bool, err error) {
	var id, station *string
	if p.ID != "" {
		v, err := uuid.Parse(p.ID)
		if err != nil {
			return false, nil
		}
		text := v.String()
		id = &text
	}
	if v, err := uuid.Parse(p.StationID); err == nil {
		text := v.String()
		station = &text
	}
	var at *time.Time
	if p.PlayedAt != "" {
		v, err := time.Parse(time.RFC3339, p.PlayedAt)
		if err != nil || time.Since(v) > maxListenAge {
			return false, nil
		}
		at = &v
	}
	// The lock on the track makes this wait for a scan that is deleting it, as
	// in RecordListens. LEAST ignores a NULL.
	_, err = s.pool.Exec(ctx, byUserOnStation+`
		INSERT INTO listening_history (user_id, track_id, station_id, client_id, played_at)
		SELECT me.id, t.id, (SELECT id FROM station), $4::uuid, LEAST($5::timestamptz, NOW())
		FROM me, tracks t WHERE t.id = $3::uuid
		FOR KEY SHARE OF t
		ON CONFLICT (user_id, client_id) WHERE client_id IS NOT NULL DO NOTHING
	`, userID, station, p.TrackID, id, at)
	return true, err
}

type HistoryEntry struct {
	TrackID   string    `json:"track_id"`
	Title     string    `json:"title"`
	Artist    *string   `json:"artist"`
	Album     *string   `json:"album"`
	StationID *string   `json:"station_id"`
	PlayedAt  time.Time `json:"played_at"`
	// Artists are the credited artists in Artist.
	Artists         []artists.Ref `json:"artists,omitempty"`
	DurationSeconds *float64      `json:"duration_seconds,omitempty"`
	ReleaseID       *string       `json:"release_id,omitempty"`
	library.Taste
}

// ListHistory returns the user's plays, newest first, and how many there
// are in all. The page is cut before the joins: a history only grows.
func (s *Service) ListHistory(ctx context.Context, userID string, limit, offset int) (entries []HistoryEntry, total int, err error) {
	if err := s.pool.QueryRow(ctx, `SELECT COUNT(*) FROM listening_history WHERE user_id = $1::uuid`, userID).Scan(&total); err != nil {
		return nil, 0, err
	}
	rows, err := s.pool.Query(ctx, `
		SELECT t.id::text, t.title, a.name, al.title, h.station_id::text, h.played_at, t.duration_seconds, r.id::text
		FROM (
			SELECT * FROM listening_history WHERE user_id = $1::uuid
			ORDER BY played_at DESC, id LIMIT $2 OFFSET $3
		) h
		JOIN tracks t ON h.track_id = t.id
		LEFT JOIN artists a ON t.artist_id = a.id
		LEFT JOIN albums al ON t.album_id = al.id
		`+library.ReleaseJoin+`
		ORDER BY h.played_at DESC, h.id
	`, userID, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	entries = make([]HistoryEntry, 0)
	for rows.Next() {
		var e HistoryEntry
		if err := rows.Scan(&e.TrackID, &e.Title, &e.Artist, &e.Album, &e.StationID, &e.PlayedAt, &e.DurationSeconds, &e.ReleaseID); err != nil {
			return nil, 0, err
		}
		entries = append(entries, e)
	}
	if err := rows.Err(); err != nil {
		return nil, 0, err
	}
	if err := artists.Attach(ctx, s.pool, entries, func(e *HistoryEntry) (string, *[]artists.Ref) { return e.TrackID, &e.Artists }); err != nil {
		return nil, 0, err
	}
	return entries, total, library.AttachTaste(ctx, s.pool, userID, entries, func(e *HistoryEntry) (string, *library.Taste) { return e.TrackID, &e.Taste })
}

// PlayedCount is the number of distinct tracks the user has played on a station.
func (s *Service) PlayedCount(ctx context.Context, userID, stationID string) (int, error) {
	var n int
	err := s.pool.QueryRow(ctx, `
		SELECT COUNT(DISTINCT track_id) FROM listening_history
		WHERE user_id = $1::uuid AND station_id = $2::uuid
	`, userID, stationID).Scan(&n)
	return n, err
}

func (s *Service) RecordFeedback(ctx context.Context, userID, trackID, feedback string) error {
	_, err := s.pool.Exec(ctx, `
		INSERT INTO track_feedback (user_id, track_id, feedback)
		VALUES ($1::uuid, $2, $3)
		ON CONFLICT (user_id, track_id, feedback) DO UPDATE SET created_at = NOW()
	`, userID, trackID, feedback)
	return err
}

// DeleteFeedback takes a like or ban off the whole song, through any of its copies.
func (s *Service) DeleteFeedback(ctx context.Context, userID, trackID, feedback string) error {
	_, err := s.pool.Exec(ctx, `
		DELETE FROM track_feedback f
		USING songs fs, songs ts
		WHERE f.user_id = $1::uuid AND f.feedback = $3 AND fs.track_id = f.track_id
		  AND ts.track_id = $2::uuid AND fs.song_id = ts.song_id
	`, userID, trackID, feedback)
	return err
}

// ListFeedback returns the files the user liked or banned, newest first, and
// how many there are in all.
func (s *Service) ListFeedback(ctx context.Context, userID, feedback string, limit, offset int) (tracks []library.Track, total int, err error) {
	if err := s.pool.QueryRow(ctx, `
		SELECT COUNT(*) FROM track_feedback WHERE user_id = $1::uuid AND feedback = $2
	`, userID, feedback).Scan(&total); err != nil {
		return nil, 0, err
	}
	tracks, err = library.QueryTracks(ctx, s.pool, userID, `
		JOIN (
			SELECT * FROM track_feedback WHERE user_id = $1::uuid AND feedback = $2
			ORDER BY created_at DESC, id LIMIT $3 OFFSET $4
		) f ON f.track_id = t.id
		ORDER BY f.created_at DESC, f.id
	`, userID, feedback, limit, offset)
	return tracks, total, err
}

// HiddenTrack is a song a user hid on a station.
type HiddenTrack struct {
	TrackID string  `json:"track_id"`
	Title   string  `json:"title"`
	Artist  *string `json:"artist,omitempty"`
	// Artists are the credited artists in Artist.
	Artists []artists.Ref `json:"artists,omitempty"`
}

// HideTrack keeps a song off one station for one user. Other stations and
// other users are not affected; a ban is the way to never hear it anywhere.
// An unknown track or station is ErrNotFound.
func (s *Service) HideTrack(ctx context.Context, userID, stationID, trackID string) error {
	var song string
	err := s.pool.QueryRow(ctx, `SELECT song_id::text FROM songs WHERE track_id = $1::uuid`, trackID).Scan(&song)
	if errors.Is(err, pgx.ErrNoRows) {
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	var there bool
	if err := s.pool.QueryRow(ctx, byUserOnStation+`, hidden AS (
			INSERT INTO station_hidden_tracks (user_id, station_id, track_id)
			SELECT me.id, station.id, $3::uuid FROM me, station
			ON CONFLICT DO NOTHING
		)
		SELECT EXISTS (SELECT FROM station)
	`, userID, stationID, song).Scan(&there); err != nil {
		return err
	}
	if !there {
		return ErrNotFound
	}
	return nil
}

// UnhideTrack brings a song back to the station, through any of its copies.
func (s *Service) UnhideTrack(ctx context.Context, userID, stationID, trackID string) error {
	_, err := s.pool.Exec(ctx, `
		DELETE FROM station_hidden_tracks h
		USING songs hs, songs ts
		WHERE h.user_id = $1::uuid AND h.station_id = $2::uuid AND hs.track_id = h.track_id
		  AND ts.track_id = $3::uuid AND hs.song_id = ts.song_id
	`, userID, stationID, trackID)
	return err
}

// HiddenTracks lists what the user hid on the station, newest first.
func (s *Service) HiddenTracks(ctx context.Context, userID, stationID string) ([]HiddenTrack, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT t.id::text, t.title, a.name
		FROM station_hidden_tracks h
		JOIN tracks t ON t.id = h.track_id
		LEFT JOIN artists a ON a.id = t.artist_id
		WHERE h.user_id = $1::uuid AND h.station_id = $2::uuid
		ORDER BY h.created_at DESC, t.id
	`, userID, stationID)
	if err != nil {
		return nil, err
	}
	tracks, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (HiddenTrack, error) {
		var t HiddenTrack
		err := row.Scan(&t.TrackID, &t.Title, &t.Artist)
		return t, err
	})
	if err != nil {
		return nil, err
	}
	return tracks, artists.Attach(ctx, s.pool, tracks, func(t *HiddenTrack) (string, *[]artists.Ref) { return t.TrackID, &t.Artists })
}
