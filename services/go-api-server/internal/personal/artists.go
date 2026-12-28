package personal

import (
	"context"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/library"
)

// ErrArtistNotFound is an artist that is not there.
var ErrArtistNotFound = errors.New("artist not found")

// FollowedArtist is an artist the user follows.
type FollowedArtist struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	// SongCount is that of the artist's page. It is 0 when all their songs
	// have left the library: the artist stays, and so does the follow.
	SongCount  int       `json:"song_count"`
	FollowedAt time.Time `json:"followed_at"`
}

// FollowedArtists returns the artists the user follows, newest first.
func (s *Service) FollowedArtists(ctx context.Context, userID string) ([]FollowedArtist, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT a.id::text, a.name, COALESCE(n.songs, 0), f.followed_at
		FROM followed_artists f
		JOIN credited_artists a ON a.id = f.artist_id
		LEFT JOIN (
			SELECT tc.artist_id, COUNT(*)::int AS songs
			FROM followed_artists mine JOIN track_credits tc ON tc.artist_id = mine.artist_id
			WHERE mine.user_id = $1::uuid AND `+library.BestCopy+`
			GROUP BY tc.artist_id
		) n ON n.artist_id = f.artist_id
		WHERE f.user_id = $1::uuid
		ORDER BY f.followed_at DESC, f.artist_id
	`, userID)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (FollowedArtist, error) {
		var a FollowedArtist
		err := row.Scan(&a.ID, &a.Name, &a.SongCount, &a.FollowedAt)
		return a, err
	})
}

// Follows reports whether the user follows the artist.
func (s *Service) Follows(ctx context.Context, userID, artistID string) (follows bool, err error) {
	err = s.pool.QueryRow(ctx, `
		SELECT EXISTS (SELECT 1 FROM followed_artists WHERE user_id = $1::uuid AND artist_id = $2::uuid)
	`, userID, artistID).Scan(&follows)
	return follows, err
}

// Follow makes the user follow the artist, from now on or since they first
// did. The lock on the artist keeps the artist sync from removing them in
// between: the sync then sees the follow, or this finds no artist.
func (s *Service) Follow(ctx context.Context, userID, artistID string) error {
	var found bool
	if err := s.pool.QueryRow(ctx, `
		WITH artist AS MATERIALIZED (
			SELECT a.id FROM credited_artists a
			WHERE a.id = $2::uuid AND `+library.ArtistVisible("$1")+`
			FOR KEY SHARE OF a
		), followed AS (
			INSERT INTO followed_artists (user_id, artist_id) SELECT $1::uuid, id FROM artist
			ON CONFLICT (user_id, artist_id) DO NOTHING
		)
		SELECT EXISTS (SELECT FROM artist)
	`, userID, artistID).Scan(&found); err != nil {
		return err
	}
	if !found {
		return ErrArtistNotFound
	}
	return nil
}

// Unfollow ends a follow. That there is none is fine. An artist nobody needs
// any more goes with the next artist sync.
func (s *Service) Unfollow(ctx context.Context, userID, artistID string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM followed_artists WHERE user_id = $1::uuid AND artist_id = $2::uuid`, userID, artistID)
	return err
}
