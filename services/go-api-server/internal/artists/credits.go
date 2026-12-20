package artists

import (
	"context"

	"github.com/jackc/pgx/v5"
)

// Ref is an artist a song credits, as responses with the song name them.
type Ref struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// Querier is a pool or a transaction.
type Querier interface {
	Query(ctx context.Context, sql string, args ...any) (pgx.Rows, error)
}

// Attach fills in the credited artists of a list of songs, in the order of
// their credit, with one query for the whole list. of returns a song's track
// id ("" for none) and where its artists go. A song whose file was added or
// retagged since the last pipeline run gets its new artists at the next one.
func Attach[T any](ctx context.Context, q Querier, songs []T, of func(*T) (trackID string, artists *[]Ref)) error {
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
		SELECT tc.track_id::text, a.id::text, a.name
		FROM track_credits tc
		JOIN credited_artists a ON a.id = tc.artist_id
		WHERE tc.track_id = ANY($1::uuid[])
		ORDER BY tc.track_id, tc.position
	`, ids)
	if err != nil {
		return err
	}
	byTrack := map[string][]Ref{}
	var track string
	var ref Ref
	if _, err := pgx.ForEachRow(rows, []any{&track, &ref.ID, &ref.Name}, func() error {
		byTrack[track] = append(byTrack[track], ref)
		return nil
	}); err != nil {
		return err
	}
	for i := range songs {
		id, artists := of(&songs[i])
		*artists = byTrack[id]
	}
	return nil
}
