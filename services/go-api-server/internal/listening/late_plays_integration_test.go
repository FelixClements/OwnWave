//go:build integration

package listening_test

import (
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/listening"
)

func (f *fixture) recordLate(user string, p listening.LatePlay) bool {
	f.t.Helper()
	ok, err := listening.NewService(f.pool).RecordLate(f.ctx, user, p)
	require.NoError(f.t, err)
	return ok
}

func (f *fixture) playCount() string {
	f.t.Helper()
	return f.scalar(`SELECT COUNT(*)::text FROM listening_history`)
}

func TestRecordLate_Times(t *testing.T) {
	f := newFixture(t)
	track := f.addTrack("Song")
	const day = 24 * time.Hour
	for _, tc := range []struct {
		name   string
		ago    time.Duration
		stored bool
		want   time.Duration
	}{
		{"a minute", time.Minute, true, time.Minute},
		{"almost 90 days", 90*day - time.Minute, true, 90*day - time.Minute},
		{"more than 90 days", 90*day + time.Minute, false, 0},
		{"a clock that is ahead", -48 * time.Hour, true, 0},
	} {
		id := uuid.NewString()
		at := time.Now().Add(-tc.ago)
		// Phones send the time of their own zone, too.
		text := at.In(time.FixedZone("", 5*60*60)).Format(time.RFC3339Nano)
		assert.Equal(t, tc.stored, f.recordLate(f.user, listening.LatePlay{TrackID: track, ID: id, PlayedAt: text}), tc.name)
		var ages []time.Time
		rows, err := f.pool.Query(f.ctx, `SELECT played_at FROM listening_history WHERE client_id = $1::uuid`, id)
		require.NoError(t, err)
		for rows.Next() {
			var v time.Time
			require.NoError(t, rows.Scan(&v))
			ages = append(ages, v)
		}
		require.NoError(t, rows.Err())
		if !tc.stored {
			assert.Empty(t, ages, tc.name)
			continue
		}
		require.Len(t, ages, 1, tc.name)
		assert.InDelta(t, tc.want, time.Since(ages[0]), float64(30*time.Second), tc.name)
	}
	assert.Equal(t, "0", f.scalar(`SELECT COUNT(*)::text FROM listening_history WHERE played_at > NOW()`))
}

func TestRecordLate_WithOnlyOneOfThem(t *testing.T) {
	f := newFixture(t)
	track, id := f.addTrack("Song"), uuid.NewString()
	for range 2 {
		f.recordLate(f.user, listening.LatePlay{TrackID: track, ID: id})
	}
	assert.Equal(t, "1", f.playCount(), "an id without a time is a play now, once")
	yesterday := time.Now().Add(-24 * time.Hour).Format(time.RFC3339)
	for range 2 {
		f.recordLate(f.user, listening.LatePlay{TrackID: track, PlayedAt: yesterday})
	}
	assert.Equal(t, "3", f.playCount(), "without an id each counts")
}

// The first report stays, whatever the second says.
func TestRecordLate_KnownID(t *testing.T) {
	f := newFixture(t)
	first, second := f.addTrack("First"), f.addTrack("Second")
	other := f.newUser()
	p := listening.LatePlay{TrackID: first, ID: uuid.NewString(), PlayedAt: time.Now().Add(-time.Hour).Format(time.RFC3339)}
	f.recordLate(f.user, p)
	p.TrackID, p.PlayedAt = second, ""
	assert.True(t, f.recordLate(f.user, p))
	assert.True(t, f.recordLate(other, p), "the same answer as for an id that is free")
	assert.Equal(t, first, f.scalar(`SELECT track_id::text FROM listening_history WHERE user_id = $1::uuid`, f.user))
	assert.Equal(t, second, f.scalar(`SELECT track_id::text FROM listening_history WHERE user_id = $1::uuid`, other))
}

func TestRecordLate_SameIDAtOnce(t *testing.T) {
	f := newFixture(t)
	track := f.addTrack("Song")
	svc := listening.NewService(f.pool)
	const rounds = 20
	for range rounds {
		p := listening.LatePlay{TrackID: track, ID: uuid.NewString(), PlayedAt: time.Now().Add(-time.Hour).Format(time.RFC3339)}
		var wg sync.WaitGroup
		for range 8 {
			wg.Go(func() {
				ok, err := svc.RecordLate(f.ctx, f.user, p)
				assert.True(t, ok)
				assert.NoError(t, err)
			})
		}
		wg.Wait()
	}
	assert.Equal(t, "20", f.playCount())
}

func TestRecordLate_StationTheUserMayNotSee(t *testing.T) {
	f := newFixture(t)
	track, other := f.addTrack("Song"), f.newUser()
	station := func(owner any) string {
		return f.scalar(`INSERT INTO stations (user_id, name) VALUES ($1::uuid, 'Station') RETURNING id::text`, owner)
	}
	own, shared, private := station(f.user), station(nil), station(other)
	for name, tc := range map[string]struct{ id, want string }{
		"own": {own, own}, "shared": {shared, shared}, "someone else's": {private, "none"},
		"deleted": {uuid.NewString(), "none"}, "no id": {"", "none"}, "not an id": {"x\x00", "none"},
	} {
		id := uuid.NewString()
		assert.True(t, f.recordLate(f.user, listening.LatePlay{TrackID: track, StationID: tc.id, ID: id}), name)
		assert.Equal(t, tc.want, f.scalar(`SELECT COALESCE(station_id::text, 'none') FROM listening_history WHERE client_id = $1::uuid`, id), name)
	}
}

// A scan may delete the song while the report comes in: that is no error,
// which the phone would send again and again.
func TestRecordLate_SongDeletedMeanwhile(t *testing.T) {
	f := newFixture(t)
	track := f.addTrack("Gone")
	scan, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer func() { _ = scan.Rollback(f.ctx) }()
	_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, track)
	require.NoError(t, err)
	done := make(chan error, 1)
	go func() {
		_, err := listening.NewService(f.pool).RecordLate(f.ctx, f.user, listening.LatePlay{TrackID: track, ID: uuid.NewString()})
		done <- err
	}()
	f.waitForLock()
	require.NoError(t, scan.Commit(f.ctx))
	require.NoError(t, <-done)
	assert.Equal(t, "0", f.playCount())
}
