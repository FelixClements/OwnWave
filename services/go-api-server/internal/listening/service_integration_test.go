//go:build integration

package listening_test

import (
	"context"
	"fmt"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/listening"
	"ownwave/api/internal/testutil/testdb"
)

type fixture struct {
	t    *testing.T
	pool *pgxpool.Pool
	ctx  context.Context
	user string
}

func newFixture(t *testing.T) *fixture {
	f := &fixture{t: t, pool: testdb.NewPool(t), ctx: context.Background()}
	f.user = f.newUser()
	return f
}

func (f *fixture) scalar(query string, args ...any) string {
	f.t.Helper()
	var v string
	require.NoError(f.t, f.pool.QueryRow(f.ctx, query, args...).Scan(&v))
	return v
}

func (f *fixture) exec(query string, args ...any) {
	f.t.Helper()
	_, err := f.pool.Exec(f.ctx, query, args...)
	require.NoError(f.t, err)
}

func (f *fixture) newUser() string {
	return f.scalar(`INSERT INTO users (username, password_hash) VALUES ($1, 'x') RETURNING id::text`, uuid.NewString())
}

func (f *fixture) addTrack(title string) string {
	f.t.Helper()
	return f.scalar(`INSERT INTO tracks (path, title, duration_seconds) VALUES ($1, $2, 180) RETURNING id::text`,
		fmt.Sprintf("/music/%s.flac", uuid.NewString()), title)
}

func TestRecord_WritesHistoryAndChecksStationOwner(t *testing.T) {
	f := newFixture(t)
	trackID := f.addTrack("History")
	station := f.scalar(`INSERT INTO stations (user_id, name) VALUES ($1::uuid, 'Mine') RETURNING id::text`, f.user)
	svc := listening.NewService(f.pool)

	require.NoError(t, svc.Record(f.ctx, f.user, trackID, ""))
	require.NoError(t, svc.Record(f.ctx, f.user, trackID, station))
	assert.Equal(t, "2", f.scalar(`SELECT COUNT(*)::text FROM listening_history WHERE track_id = $1::uuid`, trackID))
	assert.Equal(t, "1", f.scalar(`SELECT COUNT(*)::text FROM listening_history WHERE station_id = $1::uuid`, station))

	// Another user's station gets the answer of one that does not exist: the
	// play counts, and is never tied to that station.
	other := f.newUser()
	require.NoError(t, svc.Record(f.ctx, other, trackID, station))
	assert.Equal(t, "1", f.scalar(`SELECT COUNT(*)::text FROM listening_history WHERE user_id = $1::uuid AND station_id IS NULL`, other))
	assert.Equal(t, "1", f.scalar(`SELECT COUNT(*)::text FROM listening_history WHERE station_id = $1::uuid`, station))

	shared := f.scalar(`INSERT INTO stations (name) VALUES ('Shared') RETURNING id::text`)
	require.NoError(t, svc.Record(f.ctx, other, trackID, shared))
}

// The song was heard, whatever became of the station meanwhile.
func TestRecordAfterTheStationWasDeleted(t *testing.T) {
	f := newFixture(t)
	trackID := f.addTrack("History")
	svc := listening.NewService(f.pool)
	newStation := func() string {
		return f.scalar(`INSERT INTO stations (user_id, name) VALUES ($1::uuid, 'Mine') RETURNING id::text`, f.user)
	}
	plays := func() string {
		return f.scalar(`SELECT COUNT(*) || ' plays, ' || COUNT(station_id) || ' with a station' FROM listening_history`)
	}
	station := newStation()
	f.exec(`DELETE FROM stations`)
	require.NoError(t, svc.Record(f.ctx, f.user, trackID, station))
	require.Equal(t, "1 plays, 0 with a station", plays())
	require.NoError(t, svc.Record(f.ctx, f.user, trackID, "not a uuid"))
	require.Equal(t, "2 plays, 0 with a station", plays())

	// It goes while the play is on its way.
	station = newStation()
	tx, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer tx.Rollback(f.ctx)
	_, err = tx.Exec(f.ctx, `DELETE FROM stations`)
	require.NoError(t, err)
	done := make(chan error, 1)
	go func() { done <- svc.Record(f.ctx, f.user, trackID, station) }()
	f.waitForLock()
	require.NoError(t, tx.Commit(f.ctx))
	require.NoError(t, <-done)
	require.Equal(t, "3 plays, 0 with a station", plays())
}

// waitForLock returns once a query waits for another transaction.
func (f *fixture) waitForLock() {
	f.t.Helper()
	require.Eventually(f.t, func() bool {
		return f.scalar(`SELECT COUNT(*)::text FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()`) == "1"
	}, 10*time.Second, 10*time.Millisecond)
}

// Deleting a user takes their stations and history along. A play that comes
// in at that moment must not end in a deadlock with it.
func TestRecordWhileTheUserIsDeleted(t *testing.T) {
	f := newFixture(t)
	trackID := f.addTrack("History")
	station := f.scalar(`INSERT INTO stations (user_id, name) VALUES ($1::uuid, 'Mine') RETURNING id::text`, f.user)
	tx, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer tx.Rollback(f.ctx)
	// What DELETE FROM users locks first, before it goes on to the stations.
	_, err = tx.Exec(f.ctx, `SELECT FROM users WHERE id = $1::uuid FOR UPDATE`, f.user)
	require.NoError(t, err)
	done := make(chan error, 1)
	go func() { done <- listening.NewService(f.pool).Record(f.ctx, f.user, trackID, station) }()
	f.waitForLock()
	_, err = tx.Exec(f.ctx, `DELETE FROM users WHERE id = $1::uuid`, f.user)
	require.NoError(t, err, "the play waits and holds nothing")
	require.NoError(t, tx.Commit(f.ctx))
	require.NoError(t, <-done)
	require.Equal(t, "0", f.scalar(`SELECT COUNT(*)::text FROM listening_history`))
}

// A station that goes right after it was found is as unknown as one that was
// never there.
func TestHideTrackOnAStationThatWasDeleted(t *testing.T) {
	f := newFixture(t)
	trackID := f.addTrack("Hidden")
	svc := listening.NewService(f.pool)
	station := f.scalar(`INSERT INTO stations (user_id, name) VALUES ($1::uuid, 'Mine') RETURNING id::text`, f.user)
	require.NoError(t, svc.HideTrack(f.ctx, f.user, station, trackID))
	require.NoError(t, svc.HideTrack(f.ctx, f.user, station, trackID), "twice is fine")
	f.exec(`DELETE FROM stations`)
	require.ErrorIs(t, svc.HideTrack(f.ctx, f.user, station, trackID), listening.ErrNotFound)
}
