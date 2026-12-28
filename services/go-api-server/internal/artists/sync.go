package artists

import (
	"context"
	"log/slog"
	"slices"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// creditsLock serialises Sync across API instances.
const creditsLock = 4_242_104

// Service keeps the credited artists.
type Service struct {
	pool *pgxpool.Pool
}

func NewService(pool *pgxpool.Pool) *Service {
	return &Service{pool: pool}
}

// file is a library file and its credit. best: it is its song's best copy.
type file struct {
	id, credit string
	best       bool
}

// credits is who the library credits.
type credits struct {
	// names is every artist's name by key.
	names map[string]string
	// byFile is the artists' keys of each file that credits one, in order.
	byFile map[string][]string
}

// readCredits splits every file's credit. An artist needs a song, so one
// that only copies of a song credit, and not its best copy, is left out.
// Of several spellings of a name, the one on most songs wins, then the
// first in byte order, so the choice is stable between runs.
func readCredits(files []file) credits {
	spellings := map[string]map[string]int{} // key -> name -> songs
	for _, f := range files {
		if !f.best {
			continue
		}
		for _, name := range Split(f.credit) {
			key := Key(name)
			if spellings[key] == nil {
				spellings[key] = map[string]int{}
			}
			spellings[key][name]++
		}
	}
	out := credits{names: map[string]string{}, byFile: map[string][]string{}}
	for key, names := range spellings {
		best, songs := "", 0
		for name, n := range names {
			if n > songs || n == songs && name < best {
				best, songs = name, n
			}
		}
		out.names[key] = best
	}
	for _, f := range files {
		for _, name := range Split(f.credit) {
			if key := Key(name); out.names[key] != "" {
				out.byFile[f.id] = append(out.byFile[f.id], key)
			}
		}
	}
	return out
}

// Sync brings the credited artists in line with the library: new artists are
// added, those without songs removed, and a known artist keeps their id. An
// artist without songs stays while a station uses them or someone follows
// them, so that both go on when songs return under that name; other lists and
// searches leave them out by their songs. It returns how many artists and
// files changed. Running it again changes nothing. Run it after the copies are
// grouped: they decide what a song is.
func (s *Service) Sync(ctx context.Context) (int, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback(ctx)
	if _, err := tx.Exec(ctx, `SELECT pg_advisory_xact_lock($1)`, creditsLock); err != nil {
		return 0, err
	}
	rows, err := tx.Query(ctx, `
		SELECT t.id::text, a.name, c.track_id IS NULL
		FROM tracks t
		JOIN artists a ON a.id = t.artist_id
		LEFT JOIN track_copies c ON c.track_id = t.id
	`)
	if err != nil {
		return 0, err
	}
	files, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (file, error) {
		var f file
		err := row.Scan(&f.id, &f.credit, &f.best)
		return f, err
	})
	if err != nil {
		return 0, err
	}
	want := readCredits(files)

	artists, ids, err := s.syncArtists(ctx, tx, want.names)
	if err != nil {
		return 0, err
	}
	changed, err := s.syncCredits(ctx, tx, want.byFile, ids)
	if err != nil {
		return 0, err
	}
	if artists+changed == 0 {
		return 0, nil
	}
	if err := tx.Commit(ctx); err != nil {
		return 0, err
	}
	slog.Info("credited artists updated", "artists", len(want.names), "artists_changed", artists, "files_changed", changed)
	return artists + changed, nil
}

// syncArtists stores the artists and returns how many changed, and every
// wanted artist's id by key.
func (s *Service) syncArtists(ctx context.Context, tx pgx.Tx, want map[string]string) (int, map[string]string, error) {
	rows, err := tx.Query(ctx, `SELECT id::text, name, name_key FROM credited_artists`)
	if err != nil {
		return 0, nil, err
	}
	ids, gone := map[string]string{}, []string{}
	same := map[string]bool{}
	var id, name, key string
	if _, err := pgx.ForEachRow(rows, []any{&id, &name, &key}, func() error {
		if want[key] == "" {
			gone = append(gone, id)
			return nil
		}
		ids[key], same[key] = id, want[key] == name
		return nil
	}); err != nil {
		return 0, nil, err
	}

	var keys, names []string
	for key, name := range want {
		if !same[key] {
			keys, names = append(keys, key), append(names, name)
		}
	}
	if len(keys) > 0 {
		rows, err := tx.Query(ctx, `
			INSERT INTO credited_artists (name_key, name)
			SELECT * FROM unnest($1::text[], $2::text[])
			ON CONFLICT (name_key) DO UPDATE SET name = EXCLUDED.name
			RETURNING id::text, name_key
		`, keys, names)
		if err != nil {
			return 0, nil, err
		}
		if _, err := pgx.ForEachRow(rows, []any{&id, &key}, func() error { ids[key] = id; return nil }); err != nil {
			return 0, nil, err
		}
	}
	changed := len(keys)
	if len(gone) > 0 {
		// Lock them first: the DELETE then sees a station or follow another
		// transaction made for one meanwhile (stations.createForArtist and
		// personal.Follow lock it too).
		if _, err := tx.Exec(ctx, `SELECT FROM credited_artists WHERE id = ANY($1::uuid[]) FOR UPDATE`, gone); err != nil {
			return 0, nil, err
		}
		tag, err := tx.Exec(ctx, `
			DELETE FROM credited_artists a WHERE a.id = ANY($1::uuid[])
			  AND NOT EXISTS (SELECT 1 FROM stations s WHERE s.artist_id = a.id)
			  AND NOT EXISTS (SELECT 1 FROM followed_artists f WHERE f.artist_id = a.id)
		`, gone)
		if err != nil {
			return 0, nil, err
		}
		changed += int(tag.RowsAffected())
	}
	return changed, ids, nil
}

// syncCredits stores who each file credits and returns how many files
// changed. ids is every artist's id by key.
func (s *Service) syncCredits(ctx context.Context, tx pgx.Tx, want map[string][]string, ids map[string]string) (int, error) {
	rows, err := tx.Query(ctx, `
		SELECT track_id::text, array_agg(artist_id::text ORDER BY position) FROM track_credits GROUP BY track_id
	`)
	if err != nil {
		return 0, err
	}
	have := map[string][]string{}
	var id string
	var artists []string
	if _, err := pgx.ForEachRow(rows, []any{&id, &artists}, func() error {
		have[id] = slices.Clone(artists)
		return nil
	}); err != nil {
		return 0, err
	}

	stale := []string{}
	for id := range have {
		if len(want[id]) == 0 {
			stale = append(stale, id)
		}
	}
	var tracks, credited []string
	var positions []int32
	for id, keys := range want {
		list := make([]string, len(keys))
		for i, key := range keys {
			list[i] = ids[key]
		}
		if slices.Equal(list, have[id]) {
			continue
		}
		stale = append(stale, id)
		for i, artist := range list {
			tracks, credited, positions = append(tracks, id), append(credited, artist), append(positions, int32(i))
		}
	}
	if len(stale) == 0 {
		return 0, nil
	}
	if _, err := tx.Exec(ctx, `DELETE FROM track_credits WHERE track_id = ANY($1::uuid[])`, stale); err != nil {
		return 0, err
	}
	// The join skips a file the scan deleted since Sync read it.
	_, err = tx.Exec(ctx, `
		INSERT INTO track_credits (track_id, artist_id, position)
		SELECT v.track, v.artist, v.position
		FROM unnest($1::uuid[], $2::uuid[], $3::int[]) AS v(track, artist, position)
		JOIN tracks t ON t.id = v.track
	`, tracks, credited, positions)
	return len(stale), err
}
