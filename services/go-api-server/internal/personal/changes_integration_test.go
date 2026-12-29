//go:build integration

package personal

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"slices"
	"sync"
	"sync/atomic"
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
	// Another device can remove an entry before the one that added it notes that.
	removed := map[string]bool{}
	versions := map[string]bool{}
	var known atomic.Int32
	// As a client does it: one that had the version before the change, and makes
	// the change to what it had, has what the server has.
	follows := func(id string, had Playlist, entries []string, now Playlist, change func([]string) []string) {
		if now.PreviousVersion != had.Version {
			return
		}
		p, after, err := f.s.Get(f.ctx, f.user, id, MaxSongs, 0)
		assert.NoError(t, err)
		if p.Version != now.Version { // changed again meanwhile
			return
		}
		known.Add(1)
		assert.Equal(t, idsOf(after), change(entries))
	}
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
			had, entries, err := f.s.Get(f.ctx, f.user, id, MaxSongs, 0)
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
				follows(id, had, idsOf(entries), r.Playlist, func(ids []string) []string {
					var added []string
					for _, a := range r.Added {
						added = append(added, a.ID)
					}
					return slices.Insert(ids, placeIn(ids, place), added...)
				})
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
				follows(id, had, idsOf(entries), r.Playlist, func(all []string) []string {
					return slices.DeleteFunc(all, func(e string) bool { return slices.Contains(ids, e) })
				})
				mu.Lock()
				for _, e := range ids {
					removed[e] = true
				}
				mu.Unlock()
			default:
				entry := pick()
				if place.After == entry {
					continue
				}
				p, err := f.s.Move(f.ctx, f.user, id, entry, place)
				if errors.Is(err, ErrStale) || errors.Is(err, ErrEntryNotFound) {
					continue
				}
				assert.NoError(t, err)
				follows(id, had, idsOf(entries), p, func(ids []string) []string {
					ids = slices.DeleteFunc(ids, func(e string) bool { return e == entry })
					return slices.Insert(ids, placeIn(ids, place), entry)
				})
			}
		}
	})
	close(stop)
	scan.Wait()
	require.NotZero(t, known.Load())

	left := map[string]string{}
	for _, id := range lists {
		for _, e := range f.all(id) {
			left[e.ID] = e.Track.ID
		}
	}
	for entry, track := range want {
		if gone[track] || removed[entry] {
			delete(want, entry)
		}
	}
	require.Equal(t, want, left)
	require.Equal(t, "0", f.one(`SELECT COUNT(*)::text FROM (SELECT 1 FROM personal_playlist_entries GROUP BY playlist_id, position HAVING COUNT(*) > 1) x`))
}

func idsOf(entries []Entry) []string {
	ids := make([]string, len(entries))
	for i, e := range entries {
		ids[i] = e.ID
	}
	return ids
}

// placeIn is the index of a place in a list of entries.
func placeIn(ids []string, at Place) int {
	if at.First {
		return 0
	}
	return slices.Index(ids, at.After) + 1
}

// Every answer to a change says which version the playlist had just before
// it, so that a client notices what happened since it last read it.
func TestPreviousVersion(t *testing.T) {
	f := newFixture(t)
	songs := f.tracks(6)
	id := f.list(songs[:3]...)
	version := func() string {
		p, _, err := f.s.Get(f.ctx, f.user, id, 1, 0)
		require.NoError(t, err)
		require.Empty(t, p.PreviousVersion, "only an answer to a change has it")
		return p.Version
	}
	add := func(req AddRequest) func() (Playlist, error) {
		return func() (Playlist, error) { r, err := f.s.Add(f.ctx, f.user, id, req); return r.Playlist, err }
	}
	remove := func(ids ...string) func() (Playlist, error) {
		return func() (Playlist, error) { r, err := f.s.Remove(f.ctx, f.user, id, ids); return r.Playlist, err }
	}
	move := func(entry string, to Place) func() (Playlist, error) {
		return func() (Playlist, error) { return f.s.Move(f.ctx, f.user, id, entry, to) }
	}
	e := idsOf(f.all(id))
	for _, c := range []struct {
		name    string
		same    bool
		request func() (Playlist, error)
	}{
		{"add two", false, add(AddRequest{TrackIDs: songs[3:5]})},
		{"add one that is there and one that is not", false, add(AddRequest{TrackIDs: []string{songs[0], songs[5]}})},
		{"add what is there", true, add(AddRequest{TrackIDs: songs[:2]})},
		{"add what is there again", false, add(AddRequest{TrackIDs: songs[:2], AllowDuplicates: true})},
		{"move", false, move(e[0], Place{After: e[2]})},
		{"move to where it is", true, move(e[0], Place{After: e[2]})},
		{"remove two", false, remove(e[0], e[1])},
		{"remove one that is there and two that are not", false, remove(e[0], e[1], e[2])},
		{"remove what is gone", true, remove(e[0])},
		{"rename", true, func() (Playlist, error) { return f.s.Rename(f.ctx, f.user, id, "Other") }},
	} {
		before := version()
		p, err := c.request()
		require.NoError(t, err, c.name)
		require.Equal(t, before, p.PreviousVersion, c.name)
		require.Equal(t, version(), p.Version, c.name)
		require.Equal(t, c.same, p.Version == p.PreviousVersion, c.name)
	}

	// A file that left the library since the client read the playlist.
	before := version()
	_, err := f.pool.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, songs[3])
	require.NoError(t, err)
	p, err := f.s.Rename(f.ctx, f.user, id, "List")
	require.NoError(t, err)
	require.NotEqual(t, before, p.PreviousVersion)
	require.Equal(t, p.Version, p.PreviousVersion)
}

// A scan does not wait for a change, so a file can also go while one is on
// its way. The client has not heard of that either.
func TestPreviousVersionWithADeletionDuringTheChange(t *testing.T) {
	for name, change := range map[string]func(f *fixture, id string, entries []string) (Playlist, error){
		"add": func(f *fixture, id string, _ []string) (Playlist, error) {
			r, err := f.s.Add(f.ctx, f.user, id, AddRequest{TrackIDs: f.tracks(1)})
			return r.Playlist, err
		},
		"remove": func(f *fixture, id string, e []string) (Playlist, error) {
			r, err := f.s.Remove(f.ctx, f.user, id, e[:1])
			return r.Playlist, err
		},
		"move": func(f *fixture, id string, e []string) (Playlist, error) {
			return f.s.Move(f.ctx, f.user, id, e[1], Place{First: true})
		},
		"rename": func(f *fixture, id string, _ []string) (Playlist, error) {
			return f.s.Rename(f.ctx, f.user, id, "Other")
		},
	} {
		t.Run(name, func(t *testing.T) {
			f := newFixture(t)
			songs := f.tracks(3)
			id := f.list(songs...)
			read, entries, err := f.s.Get(f.ctx, f.user, id, 10, 0)
			require.NoError(t, err)
			// The change stops at the end, before it looks at what it has done.
			_, err = f.pool.Exec(f.ctx, `
				CREATE FUNCTION stop_here() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_advisory_xact_lock(187); RETURN NEW; END $$;
				CREATE TRIGGER stop_here BEFORE UPDATE ON personal_playlists FOR EACH ROW EXECUTE FUNCTION stop_here()`)
			require.NoError(t, err)
			hold, err := f.pool.Begin(f.ctx)
			require.NoError(t, err)
			defer hold.Rollback(f.ctx)
			_, err = hold.Exec(f.ctx, `SELECT pg_advisory_xact_lock(187)`)
			require.NoError(t, err)
			type answer struct {
				p   Playlist
				err error
			}
			done := make(chan answer)
			go func() { p, err := change(f, id, idsOf(entries)); done <- answer{p, err} }()
			require.Eventually(t, func() bool {
				return f.one(`SELECT COUNT(*)::text FROM pg_locks WHERE locktype = 'advisory' AND NOT granted`) == "1"
			}, 5*time.Second, 5*time.Millisecond)
			_, err = f.pool.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, songs[2])
			require.NoError(t, err)
			require.NoError(t, hold.Rollback(f.ctx))
			got := <-done
			require.NoError(t, got.err)
			require.NotEqual(t, read.Version, got.p.PreviousVersion)
			now, _, err := f.s.Get(f.ctx, f.user, id, 1, 0)
			require.NoError(t, err)
			require.Equal(t, now.Version, got.p.Version)
		})
	}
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

// Deleting a playlist takes its station along, and with that touches what was
// heard and hidden there: songs the scan may be deleting, on the playlist or
// not.
func TestDeletingAPlaylistWithAStationNeverHoldsUpAScan(t *testing.T) {
	for name, sql := range map[string]string{
		"heard":  `INSERT INTO listening_history (user_id, track_id, station_id) SELECT $1::uuid, unnest($2::uuid[]), $3::uuid`,
		"hidden": `INSERT INTO station_hidden_tracks (user_id, track_id, station_id) SELECT $1::uuid, unnest($2::uuid[]), $3::uuid`,
	} {
		t.Run(name, func(t *testing.T) {
			f := newFixture(t)
			songs := f.tracks(2)
			id := f.list(f.tracks(1)...)
			var station string
			require.NoError(t, f.pool.QueryRow(f.ctx, `
				INSERT INTO stations (user_id, name, personal_playlist_id) VALUES ($1::uuid, 'List', $2::uuid) RETURNING id::text
			`, f.user, id).Scan(&station))
			_, err := f.pool.Exec(f.ctx, sql, f.user, songs, station)
			require.NoError(t, err)

			scan, err := f.pool.Begin(f.ctx)
			require.NoError(t, err)
			defer scan.Rollback(f.ctx)
			// The second first: a cascade goes through the rows in their order.
			_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, songs[1])
			require.NoError(t, err)
			done := make(chan error)
			go func() { done <- f.s.Delete(f.ctx, f.user, id) }()
			time.Sleep(200 * time.Millisecond) // it is waiting by now
			began := time.Now()
			_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, songs[0])
			require.NoError(t, err)
			require.Less(t, time.Since(began), 500*time.Millisecond, "the scan waited")
			require.NoError(t, scan.Commit(f.ctx))
			require.NoError(t, <-done)
			var left int
			require.NoError(t, f.pool.QueryRow(f.ctx, `SELECT COUNT(*) FROM stations`).Scan(&left))
			require.Zero(t, left)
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
