//go:build integration

package personal

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/testutil/testdb"
)

type fixture struct {
	t    *testing.T
	ctx  context.Context
	pool *pgxpool.Pool
	s    *Service
	user string
}

func newFixture(t *testing.T) *fixture {
	pool := testdb.NewPool(t)
	f := &fixture{t: t, ctx: t.Context(), pool: pool, s: NewService(pool)}
	f.user = f.one(`INSERT INTO users (username, password_hash) VALUES ('u', 'x') RETURNING id::text`)
	return f
}

func (f *fixture) one(sql string, args ...any) string {
	f.t.Helper()
	var v string
	require.NoError(f.t, f.pool.QueryRow(f.ctx, sql, args...).Scan(&v))
	return v
}

func (f *fixture) tracks(n int) []string {
	f.t.Helper()
	rows, err := f.pool.Query(f.ctx, `
		INSERT INTO tracks (path, title) SELECT '/m/' || gen_random_uuid(), 'Song' FROM generate_series(1, $1::int) RETURNING id::text`, n)
	require.NoError(f.t, err)
	ids, err := pgx.CollectRows(rows, pgx.RowTo[string])
	require.NoError(f.t, err)
	return ids
}

func (f *fixture) list(trackIDs ...string) string {
	f.t.Helper()
	p, err := f.s.Create(f.ctx, f.user, "List")
	require.NoError(f.t, err)
	if len(trackIDs) > 0 {
		_, err = f.s.Add(f.ctx, f.user, p.ID, AddRequest{TrackIDs: trackIDs})
		require.NoError(f.t, err)
	}
	return p.ID
}

// all returns every entry of a playlist.
func (f *fixture) all(id string) []Entry {
	f.t.Helper()
	_, entries, err := f.s.Get(f.ctx, f.user, id, MaxSongs, 0)
	require.NoError(f.t, err)
	return entries
}

// together runs fn n times at once.
func together(n int, fn func(i int)) {
	var ready, done sync.WaitGroup
	start := make(chan struct{})
	for i := range n {
		ready.Add(1)
		done.Go(func() {
			ready.Done()
			<-start
			fn(i)
		})
	}
	ready.Wait()
	close(start)
	done.Wait()
}

func TestTwoAddsOfOneSongAtOnce(t *testing.T) {
	f := newFixture(t)
	songs := f.tracks(20)
	id := f.list()
	results := make([]AddResult, 4)
	together(len(results), func(i int) {
		var err error
		results[i], err = f.s.Add(f.ctx, f.user, id, AddRequest{TrackIDs: songs})
		assert.NoError(t, err)
	})
	added, there := 0, 0
	for _, r := range results {
		added, there = added+len(r.Added), there+len(r.AlreadyThere)
	}
	require.Equal(t, 20, added)
	require.Equal(t, 60, there)
	for i, e := range f.all(id) {
		require.Equal(t, songs[i], e.Track.ID)
	}
}

func TestTwoAddsAtOnceNeverPassTheLimit(t *testing.T) {
	f := newFixture(t)
	songs := f.tracks(300)
	id := f.list()
	_, err := f.pool.Exec(f.ctx, `INSERT INTO personal_playlist_entries (playlist_id, track_id, position)
		SELECT $1::uuid, $2::uuid, i FROM generate_series(1, 9800) i`, id, songs[0])
	require.NoError(t, err)
	errs := make([]error, 3)
	together(3, func(i int) {
		_, errs[i] = f.s.Add(f.ctx, f.user, id, AddRequest{TrackIDs: songs[i*100 : i*100+100], AllowDuplicates: true})
	})
	full := 0
	for _, err := range errs {
		if err != nil {
			require.ErrorIs(t, err, ErrFull)
			full++
		}
	}
	require.Equal(t, 1, full)
	require.Len(t, f.all(id), MaxSongs)
}

// Several devices add, move and remove on two playlists while a scan deletes
// files. Nothing fails, no entry is lost or there twice, and the scan is never
// ended by a deadlock.
func TestChangesAtOnce(t *testing.T) {
	f := newFixture(t)
	const devices, changes = 6, 40
	songs := f.tracks(400)
	lists := []string{f.list(songs[:40]...), f.list(songs[:40]...)}

	var mu sync.Mutex
	want := map[string]string{} // the track of every entry that should be left
	for _, id := range lists {
		for _, e := range f.all(id) {
			want[e.ID] = e.Track.ID
		}
	}
	versions := map[string]bool{}
	changedTo := func(p Playlist) {
		mu.Lock()
		defer mu.Unlock()
		assert.False(t, versions[p.ID+p.Version], "a version twice")
		versions[p.ID+p.Version] = true
	}

	stop := make(chan struct{})
	var scan sync.WaitGroup
	gone := map[string]bool{}
	scan.Go(func() {
		for order := rand.Perm(200); len(order) >= 10; order = order[10:] {
			select {
			case <-stop:
				return
			default:
			}
			// As prune does it: some one by one, the others together.
			var ids []string
			for _, i := range order[:10] {
				ids = append(ids, songs[i])
				gone[songs[i]] = true
			}
			assert.NoError(t, pgx.BeginFunc(f.ctx, f.pool, func(tx pgx.Tx) error {
				for _, id := range ids[:5] {
					if _, err := tx.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, id); err != nil {
						return err
					}
				}
				_, err := tx.Exec(f.ctx, `DELETE FROM tracks WHERE id = ANY($1::uuid[])`, ids[5:])
				return err
			}))
			time.Sleep(2 * time.Millisecond)
		}
	})

	together(devices, func(int) {
		for range changes {
			id := lists[rand.IntN(2)]
			_, entries, err := f.s.Get(f.ctx, f.user, id, MaxSongs, 0)
			if !assert.NoError(t, err) {
				return
			}
			pick := func() string { return entries[rand.IntN(len(entries))].ID }
			place := Place{First: true}
			if len(entries) > 0 && rand.IntN(3) > 0 {
				place = Place{After: pick()}
			}
			switch kind := rand.IntN(4); {
			case kind == 0 || len(entries) < 4:
				req := AddRequest{Place: place, AllowDuplicates: rand.IntN(2) == 0}
				for range 1 + rand.IntN(8) {
					req.TrackIDs = append(req.TrackIDs, songs[rand.IntN(len(songs))])
				}
				r, err := f.s.Add(f.ctx, f.user, id, req)
				assert.NoError(t, err)
				assert.Len(t, req.TrackIDs, len(r.Added)+len(r.AlreadyThere)+len(r.Missing))
				if len(r.Added) > 0 {
					changedTo(r.Playlist)
				}
				mu.Lock()
				for _, a := range r.Added {
					want[a.ID] = a.TrackID
				}
				mu.Unlock()
			case kind == 1:
				ids := []string{pick(), pick(), pick()}
				r, err := f.s.Remove(f.ctx, f.user, id, ids)
				assert.NoError(t, err)
				if len(r.Removed) > 0 {
					changedTo(r.Playlist)
				}
				mu.Lock()
				for _, e := range ids {
					delete(want, e)
				}
				mu.Unlock()
			default:
				entry := pick()
				if place.After == entry {
					continue
				}
				_, err := f.s.Move(f.ctx, f.user, id, entry, place)
				if !errors.Is(err, ErrStale) && !errors.Is(err, ErrEntryNotFound) {
					assert.NoError(t, err)
				}
			}
		}
	})
	close(stop)
	scan.Wait()

	left := map[string]string{}
	for _, id := range lists {
		for _, e := range f.all(id) {
			left[e.ID] = e.Track.ID
		}
	}
	for entry, track := range want {
		if gone[track] {
			delete(want, entry)
		}
	}
	require.Equal(t, want, left)
	require.Equal(t, "0", f.one(`SELECT COUNT(*)::text FROM (SELECT 1 FROM personal_playlist_entries GROUP BY playlist_id, position HAVING COUNT(*) > 1) x`))
}

// Two devices move entries between the same two others, so that the entries
// are numbered again while others wait.
func TestMovesAtOnceKeepEveryEntry(t *testing.T) {
	f := newFixture(t)
	id := f.list(f.tracks(12)...)
	first := f.all(id)[0].ID
	together(4, func(i int) {
		for range 30 {
			entries := f.all(id)
			entry := entries[1+rand.IntN(len(entries)-1)].ID
			if entry == first {
				continue
			}
			_, err := f.s.Move(f.ctx, f.user, id, entry, Place{After: first})
			assert.NoError(t, err)
		}
	})
	entries := f.all(id)
	require.Len(t, entries, 12)
	require.Equal(t, first, entries[0].ID)
}

// A scan has deleted one file and goes on to another. A change that needs
// both must not hold the second while it waits for the first: that would be
// a deadlock, and Postgres could end the scan.
func TestAChangeNeverHoldsUpAScan(t *testing.T) {
	for name, change := range map[string]func(f *fixture, id string, songs []string, entries []Entry) error{
		"add": func(f *fixture, _ string, songs []string, _ []Entry) error {
			r, err := f.s.Add(f.ctx, f.user, f.list(), AddRequest{TrackIDs: songs})
			assert.Equal(f.t, songs[:2], r.Missing)
			assert.Len(f.t, r.Added, 1)
			return err
		},
		"remove": func(f *fixture, id string, _ []string, e []Entry) error {
			_, err := f.s.Remove(f.ctx, f.user, id, []string{e[0].ID, e[1].ID})
			return err
		},
		"delete": func(f *fixture, id string, _ []string, _ []Entry) error { return f.s.Delete(f.ctx, f.user, id) },
		"number again": func(f *fixture, id string, _ []string, e []Entry) error {
			_, err := f.s.Move(f.ctx, f.user, id, e[2].ID, Place{After: e[0].ID})
			if errors.Is(err, ErrStale) { // e[0] is gone by then
				return nil
			}
			return err
		},
	} {
		t.Run(name, func(t *testing.T) {
			f := newFixture(t)
			songs := f.tracks(3)
			id := f.list(songs...)
			entries := f.all(id)
			_, err := f.pool.Exec(f.ctx, `
				UPDATE personal_playlist_entries SET position = array_position($1::uuid[], track_id)`, songs)
			require.NoError(t, err)

			scan, err := f.pool.Begin(f.ctx)
			require.NoError(t, err)
			defer scan.Rollback(f.ctx)
			_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, songs[0])
			require.NoError(t, err)
			done := make(chan error)
			go func() { done <- change(f, id, songs, entries) }()
			time.Sleep(200 * time.Millisecond) // it is waiting by now
			began := time.Now()
			_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, songs[1])
			require.NoError(t, err)
			require.Less(t, time.Since(began), 500*time.Millisecond, "the scan waited")
			require.NoError(t, scan.Commit(f.ctx))
			require.NoError(t, <-done)
		})
	}
}

// A scan that takes very long is an error the user can act on, and leaves the
// playlist as it was.
func TestAChangeGivesUpOnALongScan(t *testing.T) {
	f := newFixture(t)
	f.s.patience = 100 * time.Millisecond
	songs := f.tracks(2)
	id := f.list(songs[0])
	scan, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer scan.Rollback(f.ctx)
	_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, songs[1])
	require.NoError(t, err)
	_, err = f.s.Add(f.ctx, f.user, id, AddRequest{TrackIDs: songs, AllowDuplicates: true})
	require.ErrorIs(t, err, ErrBusy)
	require.Len(t, f.all(id), 1)
	// Songs the scan does not touch can be changed meanwhile.
	_, err = f.s.Add(f.ctx, f.user, id, AddRequest{TrackIDs: f.tracks(1)})
	require.NoError(t, err)
}

// Entries come back in the order they are numbered, whatever makes room.
func TestNumberingAgainKeepsTheOrder(t *testing.T) {
	f := newFixture(t)
	songs := f.tracks(60)
	id := f.list(songs[:10]...)
	_, err := f.pool.Exec(f.ctx, `UPDATE personal_playlist_entries SET position = array_position($1::uuid[], track_id)`, songs)
	require.NoError(t, err)
	r, err := f.s.Add(f.ctx, f.user, id, AddRequest{TrackIDs: songs[10:], Place: Place{After: f.all(id)[4].ID}})
	require.NoError(t, err)
	want := append(append(append([]string{}, songs[:5]...), songs[10:]...), songs[5:10]...)
	entries := f.all(id)
	require.Len(t, entries, 60)
	for i, e := range entries {
		require.Equal(t, want[i], e.Track.ID, fmt.Sprint(i))
	}
	for i, a := range r.Added {
		require.Equal(t, entries[5+i].ID, a.ID)
	}
}
