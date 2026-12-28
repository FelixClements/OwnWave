//go:build integration

package personal

import (
	"context"
	"fmt"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/artists"
)

func (f *fixture) exec(sql string, args ...any) {
	f.t.Helper()
	_, err := f.pool.Exec(f.ctx, sql, args...)
	require.NoError(f.t, err)
}

// release adds a release with n files, each credited to the artist, and
// returns its id and theirs.
func (f *fixture) release(title string, n int) (string, []string) {
	f.t.Helper()
	id := f.one(`INSERT INTO releases (folder, title) VALUES ($1, $1) RETURNING id::text`, title)
	files := f.tracks(n)
	f.exec(`INSERT INTO artists (name) VALUES ('Virtua') ON CONFLICT DO NOTHING`)
	f.exec(`UPDATE tracks SET release_id = $1::uuid, title = path, artist_id = (SELECT id FROM artists) WHERE id = ANY($2::uuid[])`, id, files)
	return id, files
}

// again does what the scan does when the release's files are tagged again: it
// deletes the old release together with moving the last file.
func (f *fixture) again(id string) (next string) {
	f.t.Helper()
	require.NoError(f.t, pgx.BeginFunc(f.ctx, f.pool, func(tx pgx.Tx) error {
		if err := tx.QueryRow(f.ctx, `INSERT INTO releases (folder, title) VALUES (gen_random_uuid()::text, 'Again') RETURNING id::text`).Scan(&next); err != nil {
			return err
		}
		if _, err := tx.Exec(f.ctx, `UPDATE tracks SET release_id = $2::uuid WHERE release_id = $1::uuid`, id, next); err != nil {
			return err
		}
		_, err := tx.Exec(f.ctx, `DELETE FROM releases WHERE id = $1::uuid`, id)
		return err
	}))
	return next
}

func (f *fixture) savedIDs(user string) []string {
	f.t.Helper()
	list, err := f.s.SavedReleases(f.ctx, user)
	require.NoError(f.t, err)
	ids := []string{}
	for _, r := range list {
		ids = append(ids, r.ID)
	}
	return ids
}

// waiting returns once n connections wait for a lock.
func (f *fixture) waiting(n int, for_ string) {
	f.t.Helper()
	require.Eventually(f.t, func() bool {
		return f.one(`SELECT COUNT(*)::text FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()`) == fmt.Sprint(n)
	}, 10*time.Second, 5*time.Millisecond, for_)
}

// after runs fn beside this test and returns its error.
func after(fn func() error) chan error {
	done := make(chan error, 1)
	go func() { done <- fn() }()
	return done
}

// Two saves change places: the one goes to where the other was, and the other
// way round, in one scan.
func TestSyncReleasesThatChangePlaces(t *testing.T) {
	f := newFixture(t)
	a, inA := f.release("A", 3)
	b, inB := f.release("B", 3)
	require.NoError(t, f.s.Save(f.ctx, f.user, a))
	require.NoError(t, f.s.Save(f.ctx, f.user, b))
	f.exec(`UPDATE tracks SET release_id = $1::uuid WHERE id = ANY($2::uuid[])`, b, inA)
	f.exec(`UPDATE tracks SET release_id = $1::uuid WHERE id = ANY($2::uuid[])`, a, inB)
	n, err := f.s.SyncReleases(f.ctx)
	require.NoError(t, err)
	require.Equal(t, 2, n)
	require.Equal(t, []string{a, b}, f.savedIDs(f.user), "B's songs were saved last, and are on A now")
	n, err = f.s.SyncReleases(f.ctx)
	require.NoError(t, err)
	require.Zero(t, n, "running it again changes nothing")
}

// Devices save and take off while scans make the releases again. Every step
// must succeed, and the last word of the user counts.
func TestSavesWhileReleasesAreMadeAgain(t *testing.T) {
	f := newFixture(t)
	kept, _ := f.release("Kept", 2)
	other, _ := f.release("Other", 2)
	require.NoError(t, f.s.Save(f.ctx, f.user, kept))
	for range 5 {
		next := make(chan string, 1)
		together(4, func(i int) {
			switch i {
			case 0:
				next <- f.again(kept)
			case 1:
				for range 5 {
					_, err := f.s.SyncReleases(f.ctx)
					assert.NoError(t, err)
				}
			case 2:
				for range 5 {
					assert.NoError(t, f.s.Save(f.ctx, f.user, other))
					assert.NoError(t, f.s.Unsave(f.ctx, f.user, other))
				}
			case 3:
				for range 10 {
					list, err := f.s.SavedReleases(f.ctx, f.user)
					assert.NoError(t, err)
					n := 0
					for _, r := range list {
						if r.ID != other {
							n++
						}
					}
					assert.Equal(t, 1, n, "the save is there at every moment")
				}
			}
		})
		kept = <-next
		_, err := f.s.SyncReleases(f.ctx)
		require.NoError(t, err)
		require.Equal(t, []string{kept}, f.savedIDs(f.user))
	}
	require.Equal(t, "1", f.one(`SELECT COUNT(*)::text FROM saved_releases`))

	// Taken off under its old id while the sync gives it the new one.
	for range 10 {
		old := kept
		kept = f.again(old)
		together(2, func(i int) {
			if i == 0 {
				assert.NoError(t, f.s.Unsave(f.ctx, f.user, old))
				return
			}
			_, err := f.s.SyncReleases(f.ctx)
			assert.NoError(t, err)
		})
		require.Empty(t, f.savedIDs(f.user))
		require.NoError(t, f.s.Save(f.ctx, f.user, kept))
	}
}

// The sync has the saves while the deletion of a user has the user, and each
// of them goes through.
func TestDeletingAUserWhileSavesAndArtistsSync(t *testing.T) {
	f := newFixture(t)
	credits := artists.NewService(f.pool)
	keeper := f.one(`INSERT INTO users (username, password_hash) VALUES ('keeper', 'x') RETURNING id::text`)
	release, _ := f.release("Album", 2)
	_, err := credits.Sync(f.ctx)
	require.NoError(t, err)
	artist := f.one(`SELECT id::text FROM credited_artists`)
	require.NoError(t, f.s.Save(f.ctx, keeper, release))
	for i := range 10 {
		user := f.one(`INSERT INTO users (username, password_hash) VALUES ($1, 'x') RETURNING id::text`, fmt.Sprint(i))
		require.NoError(t, f.s.Save(f.ctx, user, release))
		require.NoError(t, f.s.Follow(f.ctx, user, artist))
		f.exec(`INSERT INTO stations (user_id, name, artist_id) VALUES ($1::uuid, 'Virtua', $2::uuid)`, user, artist)
		release = f.again(release)
		together(4, func(i int) {
			var err error
			switch i {
			case 0:
				_, err = f.pool.Exec(f.ctx, `DELETE FROM users WHERE id = $1::uuid`, user)
			case 1:
				_, err = f.s.SyncReleases(f.ctx)
			case 2:
				_, err = credits.Sync(f.ctx)
			case 3:
				err = f.s.Save(f.ctx, keeper, release)
			}
			assert.NoError(t, err)
		})
	}
	_, err = f.s.SyncReleases(f.ctx)
	require.NoError(t, err)
	require.Equal(t, []string{release}, f.savedIDs(keeper))
	require.Equal(t, "1 0", f.one(`SELECT concat_ws(' ', (SELECT COUNT(*) FROM saved_releases), (SELECT COUNT(*) FROM followed_artists))`))
}

// A scan that has rows in hand never waits for a save or the sync, and they
// do not wait for it.
func TestSavesDoNotWaitForAScan(t *testing.T) {
	f := newFixture(t)
	release, files := f.release("Album", 2)
	scan, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer scan.Rollback(f.ctx)
	_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, files[0])
	require.NoError(t, err)
	_, err = scan.Exec(f.ctx, `UPDATE releases SET title = 'New' WHERE id = $1::uuid`, release)
	require.NoError(t, err)
	ctx, cancel := context.WithTimeout(f.ctx, 5*time.Second)
	defer cancel()
	require.NoError(t, f.s.Save(ctx, f.user, release))
	_, err = f.s.SyncReleases(ctx)
	require.NoError(t, err)
	require.Equal(t, []string{release}, f.savedIDs(f.user))
}

// Somebody follows an artist at the moment the artist sync finds that they
// have no songs left. Either comes first; neither fails.
func TestFollowWhileTheArtistSyncRemovesThem(t *testing.T) {
	setup := func(t *testing.T) (*fixture, *artists.Service, string) {
		f := newFixture(t)
		credits := artists.NewService(f.pool)
		f.release("Album", 1)
		_, err := credits.Sync(f.ctx)
		require.NoError(t, err)
		return f, credits, f.one(`SELECT id::text FROM credited_artists`)
	}

	t.Run("the follow is first", func(t *testing.T) {
		f, credits, artist := setup(t)
		// Holding the user stops the follow right after it has the artist.
		hold, err := f.pool.Begin(f.ctx)
		require.NoError(t, err)
		defer hold.Rollback(f.ctx)
		_, err = hold.Exec(f.ctx, `SELECT FROM users FOR UPDATE`)
		require.NoError(t, err)
		follow := after(func() error { return f.s.Follow(f.ctx, f.user, artist) })
		f.waiting(1, "the follow waits for the user")
		f.exec(`DELETE FROM tracks`)
		sync := after(func() error { _, err := credits.Sync(f.ctx); return err })
		f.waiting(2, "the sync waits for the follow")
		require.NoError(t, hold.Rollback(f.ctx))
		require.NoError(t, <-follow)
		require.NoError(t, <-sync)
		list, err := f.s.FollowedArtists(f.ctx, f.user)
		require.NoError(t, err)
		require.Len(t, list, 1)
		require.Equal(t, artist, list[0].ID)
		require.Zero(t, list[0].SongCount)
	})

	t.Run("the sync is first", func(t *testing.T) {
		f, _, artist := setup(t)
		sync, err := f.pool.Begin(f.ctx)
		require.NoError(t, err)
		defer sync.Rollback(f.ctx)
		for _, sql := range []string{`DELETE FROM track_credits`, `SELECT FROM credited_artists FOR UPDATE`, `DELETE FROM credited_artists`} {
			_, err = sync.Exec(f.ctx, sql)
			require.NoError(t, err)
		}
		follow := after(func() error { return f.s.Follow(f.ctx, f.user, artist) })
		f.waiting(1, "the follow waits for the sync")
		require.NoError(t, sync.Commit(f.ctx))
		require.ErrorIs(t, <-follow, ErrArtistNotFound)
	})

	t.Run("at any moment", func(t *testing.T) {
		f, credits, artist := setup(t)
		for range 10 {
			f.exec(`DELETE FROM tracks`)
			var followed error
			together(2, func(i int) {
				if i == 0 {
					followed = f.s.Follow(f.ctx, f.user, artist)
					return
				}
				_, err := credits.Sync(f.ctx)
				assert.NoError(t, err)
			})
			list, err := f.s.FollowedArtists(f.ctx, f.user)
			require.NoError(t, err)
			if followed != nil {
				require.ErrorIs(t, followed, ErrArtistNotFound)
				require.Empty(t, list)
			} else {
				require.Len(t, list, 1)
			}
			require.NoError(t, f.s.Unfollow(f.ctx, f.user, artist))
			f.release(fmt.Sprint(time.Now().UnixNano()), 1)
			_, err = credits.Sync(f.ctx)
			require.NoError(t, err)
			artist = f.one(`SELECT id::text FROM credited_artists`)
		}
	})
}
