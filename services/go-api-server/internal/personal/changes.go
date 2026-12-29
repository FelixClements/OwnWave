package personal

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

const (
	// step is the room left between two entries. Half of it is used up each
	// time something goes between the same two, so after 32 times or so the
	// entries are numbered again.
	step = int64(1) << 32
	// pause is how long to wait before another try.
	pause = 50 * time.Millisecond
	// lockNotAvailable is Postgres's code for a NOWAIT that would have waited.
	lockNotAvailable = "55P03"
)

// change runs one change to a playlist in a transaction. It takes the lock
// on the playlist first, so changes to it take turns, and each sees what the
// one before did. That lock is also the check that it is the user's.
//
// A library scan that deletes files locks them, then their entries, many at
// a time and in no order that is known here. So fn must never wait for a
// lock on a track or an entry: the scan could be waiting for this change, and
// Postgres would end one of the two. It asks for those locks with NOWAIT. When
// one is taken, everything is let go of, and the change starts again.
func (s *Service) change(ctx context.Context, userID, id string, fn func(tx pgx.Tx) error) error {
	for deadline := time.Now().Add(s.patience); ; {
		err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
			var locked bool
			err := tx.QueryRow(ctx, `
				SELECT TRUE FROM personal_playlists WHERE id = $1::uuid AND user_id = $2::uuid FOR UPDATE
			`, id, userID).Scan(&locked)
			if errors.Is(err, pgx.ErrNoRows) {
				return ErrNotFound
			}
			if err != nil {
				return err
			}
			return fn(tx)
		})
		var pgErr *pgconn.PgError
		if !errors.As(err, &pgErr) || pgErr.Code != lockNotAvailable {
			return err
		}
		if time.Now().After(deadline) {
			return ErrBusy
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(pause):
		}
	}
}

// lockEntries locks every entry of a playlist that change has locked.
func lockEntries(ctx context.Context, tx pgx.Tx, id string) error {
	_, err := tx.Exec(ctx, `SELECT 1 FROM personal_playlist_entries WHERE playlist_id = $1::uuid FOR UPDATE NOWAIT`, id)
	return err
}

// lockStation locks the station of a playlist and what goes or changes with it:
// what was heard there, which stays without the station, and what was hidden.
// A scan locks those rows too when it deletes their songs.
func lockStation(ctx context.Context, tx pgx.Tx, userID, id string) error {
	var station string
	err := tx.QueryRow(ctx, `SELECT id::text FROM stations WHERE personal_playlist_id = $1::uuid FOR UPDATE NOWAIT`, id).Scan(&station)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	for _, table := range []string{"listening_history", "station_hidden_tracks"} {
		if _, err := tx.Exec(ctx, `SELECT 1 FROM `+table+` WHERE user_id = $1::uuid AND station_id = $2::uuid FOR UPDATE NOWAIT`, userID, station); err != nil {
			return err
		}
	}
	return nil
}

// changed records a change to the entries and returns the playlist after it.
// more is how many entries it made, or below zero how many it took away.
// NOW() would be the time before the wait for the lock, so times could go back.
//
// The version before is worked out from the state after. A scan can delete
// entries at any moment of the change, and those are then missing in both:
// had it been read when the change began, they would go unnoticed.
func changed(ctx context.Context, tx pgx.Tx, userID, id string, used bool, more int) (Playlist, error) {
	if _, err := tx.Exec(ctx, `
		UPDATE personal_playlists SET revision = revision + 1, updated_at = clock_timestamp(),
		       last_used_at = CASE WHEN $2 THEN clock_timestamp() ELSE last_used_at END
		WHERE id = $1::uuid
	`, id, used); err != nil {
		return Playlist{}, err
	}
	p, err := playlist(ctx, tx, userID, id)
	p.PreviousVersion = versionOf(p.revision-1, p.SongCount-more)
	return p, err
}

// Place is where entries go: behind another entry, or first.
type Place struct {
	After string `json:"after,omitempty"`
	First bool   `json:"first,omitempty"`
}

func (p *Place) check() error {
	if p.After == "" {
		return nil
	}
	if p.First {
		return fmt.Errorf("%w: give after or first, not both", ErrInvalid)
	}
	ids, err := parseIDs("after", []string{p.After})
	if err == nil {
		p.After = ids[0]
	}
	return err
}

// parseIDs checks a list of 1 to maxChange ids and returns them as Postgres
// writes them.
func parseIDs(field string, ids []string) ([]string, error) {
	if len(ids) == 0 || len(ids) > maxChange {
		return nil, fmt.Errorf("%w: %s must be a list of 1 to %d ids", ErrInvalid, field, maxChange)
	}
	out := make([]string, len(ids))
	for i, id := range ids {
		v, err := uuid.Parse(id)
		if err != nil {
			return nil, fmt.Errorf("%w: %s has an id that is not a UUID", ErrInvalid, field)
		}
		out[i] = v.String()
	}
	return out, nil
}

// AddRequest is what to add, and where: at the end unless Place says
// otherwise.
type AddRequest struct {
	TrackIDs []string `json:"track_ids"`
	Place
	// AllowDuplicates adds songs that are on the playlist once more.
	AllowDuplicates bool `json:"allow_duplicates"`
}

// Added is an entry that was made.
type Added struct {
	ID      string `json:"id"`
	TrackID string `json:"track_id"`
}

// AddResult says what became of each song, in the order given.
type AddResult struct {
	Playlist Playlist `json:"playlist"`
	Added    []Added  `json:"added"`
	// AlreadyThere are the songs left out because the playlist has them, or
	// because they came before in the same request.
	AlreadyThere []string `json:"already_there"`
	// Missing are the songs the library does not have.
	Missing []string `json:"missing"`
}

// Add puts songs on a playlist, all together and in the order given. When
// they do not all fit it is ErrFull, and none is added. If the entry they
// should follow is gone, they go to the end: this is how a client undoes a
// removal, and then the song must not be lost.
func (s *Service) Add(ctx context.Context, userID, id string, req AddRequest) (AddResult, error) {
	trackIDs, err := parseIDs("track_ids", req.TrackIDs)
	if err != nil {
		return AddResult{}, err
	}
	if err := req.check(); err != nil {
		return AddResult{}, err
	}
	var out AddResult
	err = s.change(ctx, userID, id, func(tx pgx.Tx) error {
		out = AddResult{Added: []Added{}, AlreadyThere: []string{}, Missing: []string{}}
		songs, err := lockSongs(ctx, tx, trackIDs)
		if err != nil {
			return err
		}
		there := map[string]bool{}
		if !req.AllowDuplicates {
			if there, err = songsOn(ctx, tx, id, songs); err != nil {
				return err
			}
		}
		for _, trackID := range trackIDs {
			switch song, ok := songs[trackID]; {
			case !ok:
				out.Missing = append(out.Missing, trackID)
			case there[song]:
				out.AlreadyThere = append(out.AlreadyThere, trackID)
			default:
				there[song] = !req.AllowDuplicates
				out.Added = append(out.Added, Added{TrackID: trackID})
			}
		}
		if len(out.Added) == 0 {
			out.Playlist, err = unchanged(ctx, tx, userID, id)
			return err
		}
		if err := insert(ctx, tx, id, req.Place, out.Added); err != nil {
			return err
		}
		out.Playlist, err = changed(ctx, tx, userID, id, true, len(out.Added))
		return err
	})
	return out, err
}

// lockSongs returns the song of each of the files that exists, and keeps the
// files from being deleted before the change is done.
func lockSongs(ctx context.Context, tx pgx.Tx, trackIDs []string) (map[string]string, error) {
	rows, err := tx.Query(ctx, `
		SELECT t.id::text, COALESCE(c.copy_of, t.id)::text
		FROM tracks t LEFT JOIN track_copies c ON c.track_id = t.id
		WHERE t.id = ANY($1::uuid[])
		FOR KEY SHARE OF t NOWAIT
	`, trackIDs)
	if err != nil {
		return nil, err
	}
	songs := map[string]string{}
	var trackID, song string
	_, err = pgx.ForEachRow(rows, []any{&trackID, &song}, func() error { songs[trackID] = song; return nil })
	return songs, err
}

// songsOn returns which of the songs are on the playlist, through any copy.
func songsOn(ctx context.Context, tx pgx.Tx, id string, songs map[string]string) (map[string]bool, error) {
	ids := make([]string, 0, len(songs))
	for _, song := range songs {
		ids = append(ids, song)
	}
	rows, err := tx.Query(ctx, `
		SELECT DISTINCT s.song_id::text
		FROM personal_playlist_entries e JOIN songs s ON s.track_id = e.track_id
		WHERE e.playlist_id = $1::uuid AND s.song_id = ANY($2::uuid[])
	`, id, ids)
	if err != nil {
		return nil, err
	}
	there := map[string]bool{}
	var song string
	_, err = pgx.ForEachRow(rows, []any{&song}, func() error { there[song] = true; return nil })
	return there, err
}

// insert makes the entries at the place and fills in their ids.
func insert(ctx context.Context, tx pgx.Tx, id string, at Place, added []Added) error {
	var count int
	if err := tx.QueryRow(ctx, `SELECT COUNT(*) FROM personal_playlist_entries WHERE playlist_id = $1::uuid`, id).Scan(&count); err != nil {
		return err
	}
	if count+len(added) > MaxSongs {
		return ErrFull
	}
	positions, err := makeRoom(ctx, tx, id, at, len(added))
	if errors.Is(err, ErrStale) {
		positions, err = makeRoom(ctx, tx, id, Place{}, len(added))
	}
	if err != nil {
		return err
	}
	trackIDs := make([]string, len(added))
	for i := range added {
		trackIDs[i] = added[i].TrackID
	}
	rows, err := tx.Query(ctx, `
		INSERT INTO personal_playlist_entries (playlist_id, track_id, position)
		SELECT $1::uuid, v.track_id, v.position FROM unnest($2::uuid[], $3::bigint[]) AS v(track_id, position)
		RETURNING id::text, position
	`, id, trackIDs, positions)
	if err != nil {
		return err
	}
	var entryID string
	var position int64
	_, err = pgx.ForEachRow(rows, []any{&entryID, &position}, func() error {
		i, _ := slices.BinarySearch(positions, position)
		added[i].ID = entryID
		return nil
	})
	return err
}

// makeRoom returns n free positions at the place, in order; the zero Place is
// the end. It numbers the entries again when there is no room. ErrStale if
// the entry to follow is not on the playlist.
func makeRoom(ctx context.Context, tx pgx.Tx, id string, at Place, n int) ([]int64, error) {
	for numbered := false; ; numbered = true {
		// The positions the new ones go between; nil is no entry on that side.
		var before, after *int64
		var err error
		switch {
		case at.First:
			err = tx.QueryRow(ctx, `SELECT MIN(position) FROM personal_playlist_entries WHERE playlist_id = $1::uuid`, id).Scan(&after)
		case at.After == "":
			err = tx.QueryRow(ctx, `SELECT MAX(position) FROM personal_playlist_entries WHERE playlist_id = $1::uuid`, id).Scan(&before)
		default:
			err = tx.QueryRow(ctx, `
				SELECT e.position, (SELECT MIN(n.position) FROM personal_playlist_entries n WHERE n.playlist_id = e.playlist_id AND n.position > e.position)
				FROM personal_playlist_entries e WHERE e.id = $2::uuid AND e.playlist_id = $1::uuid
			`, id, at.After).Scan(&before, &after)
			if errors.Is(err, pgx.ErrNoRows) {
				return nil, ErrStale
			}
		}
		if err != nil {
			return nil, err
		}
		if positions := between(before, after, n); positions != nil {
			return positions, nil
		}
		if numbered {
			return nil, fmt.Errorf("no room for %d entries", n)
		}
		if err := lockEntries(ctx, tx, id); err != nil {
			return nil, err
		}
		if _, err := tx.Exec(ctx, `
			UPDATE personal_playlist_entries e SET position = n.place * $2::bigint
			FROM (SELECT id, ROW_NUMBER() OVER (ORDER BY position) AS place FROM personal_playlist_entries WHERE playlist_id = $1::uuid) n
			WHERE e.id = n.id
		`, id, step); err != nil {
			return nil, err
		}
	}
}

// between returns n positions between two others, evenly spread, or nil when
// there are not as many.
func between(before, after *int64, n int) []int64 {
	from, by := int64(0), step
	switch {
	case before != nil && after != nil:
		from, by = *before, (*after-*before)/int64(n+1)
	case before != nil:
		from = *before
	case after != nil:
		from = *after - step*int64(n+1)
	}
	if by == 0 {
		return nil
	}
	positions := make([]int64, n)
	for i := range positions {
		positions[i] = from + by*int64(i+1)
	}
	return positions
}

// Run is a row of entries that were removed. It is what to add, with
// AllowDuplicates, to have them back in their old place.
type Run struct {
	TrackIDs []string `json:"track_ids"`
	Place
}

// RemoveResult has the entries that were removed as runs, in order.
type RemoveResult struct {
	Playlist Playlist `json:"playlist"`
	Removed  []Run    `json:"removed"`
}

// Remove takes entries off a playlist. Those that are gone already are no
// error: another device was first.
func (s *Service) Remove(ctx context.Context, userID, id string, entryIDs []string) (RemoveResult, error) {
	entryIDs, err := parseIDs("entry_ids", entryIDs)
	if err != nil {
		return RemoveResult{}, err
	}
	var out RemoveResult
	err = s.change(ctx, userID, id, func(tx pgx.Tx) error {
		out = RemoveResult{Removed: []Run{}}
		rows, err := tx.Query(ctx, `
			SELECT e.id::text, e.track_id::text, `+previousEntry+`
			FROM personal_playlist_entries e WHERE e.playlist_id = $1::uuid AND e.id = ANY($2::uuid[])
			ORDER BY e.position FOR UPDATE OF e NOWAIT
		`, id, entryIDs)
		if err != nil {
			return err
		}
		removed := 0
		var entryID, trackID, previous, last string
		if _, err := pgx.ForEachRow(rows, []any{&entryID, &trackID, &previous}, func() error {
			if last == "" || previous != last {
				out.Removed = append(out.Removed, Run{Place: Place{After: previous, First: previous == ""}})
			}
			run := &out.Removed[len(out.Removed)-1]
			run.TrackIDs = append(run.TrackIDs, trackID)
			last = entryID
			removed++
			return nil
		}); err != nil {
			return err
		}
		if len(out.Removed) == 0 {
			out.Playlist, err = unchanged(ctx, tx, userID, id)
			return err
		}
		if _, err := tx.Exec(ctx, `
			DELETE FROM personal_playlist_entries WHERE playlist_id = $1::uuid AND id = ANY($2::uuid[])
		`, id, entryIDs); err != nil {
			return err
		}
		out.Playlist, err = changed(ctx, tx, userID, id, false, -removed)
		return err
	})
	return out, err
}

// previousEntry is SQL for the id of the entry before entry e, ” for none.
const previousEntry = `COALESCE((
	SELECT o.id::text FROM personal_playlist_entries o
	WHERE o.playlist_id = e.playlist_id AND o.position < e.position ORDER BY o.position DESC LIMIT 1), '')`

// Move puts an entry behind another one, or first. It is ErrEntryNotFound
// when the entry is gone and ErrStale when the one to follow is; nothing
// moves then. A place it already has is no change.
func (s *Service) Move(ctx context.Context, userID, id, entryID string, to Place) (p Playlist, err error) {
	if to == (Place{}) {
		return p, fmt.Errorf("%w: give after or first", ErrInvalid)
	}
	if err := to.check(); err != nil {
		return p, err
	}
	ids, err := parseIDs("entry id", []string{entryID})
	if err != nil {
		return p, err
	}
	if entryID = ids[0]; to.After == entryID {
		return p, fmt.Errorf("%w: an entry cannot follow itself", ErrInvalid)
	}
	err = s.change(ctx, userID, id, func(tx pgx.Tx) error {
		var previous string
		err := tx.QueryRow(ctx, `
			SELECT `+previousEntry+` FROM personal_playlist_entries e WHERE e.id = $2::uuid AND e.playlist_id = $1::uuid
			FOR UPDATE OF e NOWAIT
		`, id, entryID).Scan(&previous)
		if errors.Is(err, pgx.ErrNoRows) {
			return ErrEntryNotFound
		}
		if err != nil {
			return err
		}
		if previous == to.After {
			p, err = unchanged(ctx, tx, userID, id)
			return err
		}
		positions, err := makeRoom(ctx, tx, id, to, 1)
		if err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `UPDATE personal_playlist_entries SET position = $2 WHERE id = $1::uuid`, entryID, positions[0]); err != nil {
			return err
		}
		p, err = changed(ctx, tx, userID, id, false, 0)
		return err
	})
	return p, err
}
