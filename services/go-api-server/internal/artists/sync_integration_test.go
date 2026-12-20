//go:build integration

package artists_test

import (
	"context"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/playlists"
	"ownwave/api/internal/testutil/testdb"
)

type fixture struct {
	t    *testing.T
	ctx  context.Context
	pool *pgxpool.Pool
	svc  *artists.Service
}

func newFixture(t *testing.T) *fixture {
	pool := testdb.NewPool(t)
	return &fixture{t: t, ctx: context.Background(), pool: pool, svc: artists.NewService(pool)}
}

func (f *fixture) one(sql string, args ...any) string {
	f.t.Helper()
	var v string
	require.NoError(f.t, f.pool.QueryRow(f.ctx, sql, args...).Scan(&v))
	return v
}

func (f *fixture) exec(sql string, args ...any) {
	f.t.Helper()
	_, err := f.pool.Exec(f.ctx, sql, args...)
	require.NoError(f.t, err)
}

// credit stores a whole credit as the scan does and returns its id.
func (f *fixture) credit(name string) string {
	f.t.Helper()
	return f.one(`INSERT INTO artists (name) VALUES ($1) ON CONFLICT (name) DO UPDATE SET name = EXCLUDED.name RETURNING id::text`, name)
}

func (f *fixture) track(path, credit string, rate int) string {
	f.t.Helper()
	return f.one(`INSERT INTO tracks (path, title, artist_id, duration_seconds, sample_rate)
		VALUES ($1, 'Song ' || split_part($1, '.', 1), $2::uuid, 200, $3) RETURNING id::text`, path, f.credit(credit), rate)
}

func (f *fixture) sync() int {
	f.t.Helper()
	n, err := f.svc.Sync(f.ctx)
	require.NoError(f.t, err)
	return n
}

// songs is how many files credit each artist.
func (f *fixture) songs() map[string]int {
	f.t.Helper()
	rows, err := f.pool.Query(f.ctx, `SELECT a.name, COUNT(tc.track_id)::int
		FROM credited_artists a LEFT JOIN track_credits tc ON tc.artist_id = a.id GROUP BY a.id`)
	require.NoError(f.t, err)
	out := map[string]int{}
	var name string
	var n int
	_, err = pgx.ForEachRow(rows, []any{&name, &n}, func() error { out[name] = n; return nil })
	require.NoError(f.t, err)
	return out
}

func (f *fixture) id(key string) string {
	f.t.Helper()
	return f.one(`SELECT id::text FROM credited_artists WHERE name_key = $1`, key)
}

// rows is every stored row, down to the physical version of each.
func (f *fixture) rows() string {
	f.t.Helper()
	return f.one(`SELECT (SELECT string_agg(a.xmin::text || a::text, '' ORDER BY a.id) FROM credited_artists a)
		|| (SELECT string_agg(c.xmin::text || c::text, '' ORDER BY c.track_id, c.artist_id) FROM track_credits c)`)
}

func TestSyncFollowsTheLibrary(t *testing.T) {
	f := newFixture(t)
	require.Zero(t, f.sync(), "an empty library has no artists")

	joint := f.track("joint.flac", "Virtua; Akraa", 44100)
	f.track("solo.flac", "Virtua", 44100)
	f.track("acdc.flac", "AC/DC", 44100)
	f.track("kiki.flac", "KI/KI", 44100)
	f.track("ewf.flac", "Earth, Wind & Fire", 44100)
	f.track("bey1.flac", "Beyoncé", 44100)
	f.track("bey2.flac", "beyonce", 44100)
	bey3 := f.track("bey3.flac", "Jay-Z feat. Beyoncé", 44100)
	f.track("untagged.flac", "Unknown Artist", 44100)
	require.Positive(t, f.sync())
	require.Equal(t, map[string]int{
		"Virtua": 2, "Akraa": 1, "AC/DC": 1, "KI/KI": 1, "Earth, Wind & Fire": 1, "Beyoncé": 3, "Jay-Z": 1,
	}, f.songs())

	// Running it again changes nothing, down to the stored rows.
	before := f.rows()
	require.Zero(t, f.sync())
	require.Equal(t, before, f.rows())

	// A scan adds, retags and removes songs. Known artists keep their ids.
	virtua, beyonce := f.id("virtua"), f.id("beyonce")
	f.track("new.flac", "Newcomer", 44100)
	f.exec(`UPDATE tracks SET artist_id = $2::uuid WHERE id = $1::uuid`, joint, f.credit("Akraa ft. Virtua"))
	f.exec(`UPDATE tracks SET artist_id = $2::uuid WHERE id = $1::uuid`, bey3, f.credit("beyonce"))
	f.exec(`DELETE FROM tracks WHERE path = 'acdc.flac'`)
	require.Positive(t, f.sync())
	require.Equal(t, map[string]int{
		"Virtua": 2, "Akraa": 1, "KI/KI": 1, "Earth, Wind & Fire": 1, "beyonce": 3, "Newcomer": 1,
	}, f.songs(), "Jay-Z and AC/DC have no songs left; most songs now spell beyonce so")
	require.Equal(t, virtua, f.id("virtua"))
	require.Equal(t, beyonce, f.id("beyonce"))
	require.Equal(t, "Akraa, Virtua", f.one(`SELECT string_agg(a.name, ', ' ORDER BY tc.position)
		FROM track_credits tc JOIN credited_artists a ON a.id = tc.artist_id WHERE tc.track_id = $1::uuid`, joint))
	require.Zero(t, f.sync())

	f.exec(`DELETE FROM tracks`)
	require.Positive(t, f.sync())
	require.Empty(t, f.songs())
}

func TestAnArtistNeedsASong(t *testing.T) {
	f := newFixture(t)
	copies := playlists.NewService(f.pool, nil)
	// Two files of one song; only the worse one names the guest.
	low := f.track("a.mp3", "Oxia feat. Guest", 44100)
	high := f.track("a.flac", "Oxia", 96000)
	_, err := copies.GroupCopies(f.ctx)
	require.NoError(t, err)
	require.Equal(t, high, f.one(`SELECT song_id::text FROM songs WHERE track_id = $1::uuid`, low))
	f.sync()
	require.Equal(t, map[string]int{"Oxia": 2}, f.songs(), "both files credit Oxia, no song credits Guest")

	// The better file goes, and the other one is the song.
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, high)
	_, err = copies.GroupCopies(f.ctx)
	require.NoError(t, err)
	f.sync()
	require.Equal(t, map[string]int{"Oxia": 1, "Guest": 1}, f.songs())
}

// An artist without songs stays while a station uses them, also when the
// station is made while Sync runs.
func TestSyncKeepsAnArtistAStationUses(t *testing.T) {
	f := newFixture(t)
	f.track("a.flac", "Virtua; Akraa", 44100)
	f.sync()
	virtua := f.id("virtua")
	f.exec(`INSERT INTO users (username, password_hash) VALUES ('listener', 'x')`)
	f.exec(`DELETE FROM tracks`)

	tx, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer tx.Rollback(f.ctx)
	_, err = tx.Exec(f.ctx, `INSERT INTO stations (user_id, name, artist_id) SELECT id, 'Virtua', $1::uuid FROM users`, virtua)
	require.NoError(t, err)
	done := make(chan error, 1)
	go func() {
		_, err := f.svc.Sync(f.ctx)
		done <- err
	}()
	require.Eventually(t, func() bool {
		return f.one(`SELECT COUNT(*)::text FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()`) == "1"
	}, 10*time.Second, 10*time.Millisecond, "Sync waits for the station")
	require.NoError(t, tx.Commit(f.ctx))
	require.NoError(t, <-done)
	require.Equal(t, map[string]int{"Virtua": 0}, f.songs(), "Akraa, whom no station uses, is gone")
	require.Equal(t, virtua, f.id("virtua"))
	require.Zero(t, f.sync(), "keeping the artist is no change")

	f.exec(`DELETE FROM stations`)
	require.Equal(t, 1, f.sync())
	require.Empty(t, f.songs())
}
