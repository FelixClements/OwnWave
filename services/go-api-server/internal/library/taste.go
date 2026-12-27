package library

import (
	"context"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/artists"
)

// Taste is what the user thinks of a song. A like or ban on any copy of the
// song counts. Lists of songs always fill in both; nil is "not looked up".
type Taste struct {
	Liked  *bool `json:"liked,omitempty"`
	Banned *bool `json:"banned,omitempty"`
}

// AttachTaste fills in what the user thinks of a list of songs, with one
// query for the whole list: a subquery per song in the lists' own queries
// can make Postgres JIT-compile them (see liked in stations). of returns a
// song's track id ("" for none, which stays without) and where its taste goes.
func AttachTaste[T any](ctx context.Context, q artists.Querier, userID string, songs []T, of func(*T) (trackID string, taste *Taste)) error {
	ids := make([]string, 0, len(songs))
	for i := range songs {
		if id, _ := of(&songs[i]); id != "" {
			ids = append(ids, id)
		}
	}
	if len(ids) == 0 {
		return nil
	}
	rows, err := q.Query(ctx, `
		SELECT s.track_id::text, f.feedback
		FROM track_feedback f
		JOIN songs fs ON fs.track_id = f.track_id
		JOIN songs s ON s.song_id = fs.song_id
		WHERE f.user_id = $1::uuid AND f.feedback IN ('like', 'ban') AND s.track_id = ANY($2::uuid[])
	`, userID, ids)
	if err != nil {
		return err
	}
	rated := map[string]map[string]bool{"like": {}, "ban": {}}
	var track, feedback string
	if _, err := pgx.ForEachRow(rows, []any{&track, &feedback}, func() error {
		rated[feedback][track] = true
		return nil
	}); err != nil {
		return err
	}
	for i := range songs {
		if id, taste := of(&songs[i]); id != "" {
			liked, banned := rated["like"][id], rated["ban"][id]
			*taste = Taste{Liked: &liked, Banned: &banned}
		}
	}
	return nil
}
