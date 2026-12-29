//go:build integration

package listening_test

import (
	"fmt"
	"math"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/listening"
)

// listen is a valid report of the track; change what a test is about.
func listen(trackID string) listening.Listen {
	seconds := 120.5
	return listening.Listen{
		ID:           uuid.NewString(),
		TrackID:      trackID,
		StartedAt:    time.Now().Add(-5 * time.Minute).Format(time.RFC3339Nano),
		SecondsHeard: &seconds,
		EndReason:    "finished",
		FromType:     "library",
	}
}

// record reports the listens and returns how many had a bad value.
func (f *fixture) record(user string, listens ...listening.Listen) int {
	f.t.Helper()
	invalid, err := listening.NewService(f.pool).RecordListens(f.ctx, user, listens)
	require.NoError(f.t, err)
	return invalid
}

func (f *fixture) listenCount(user string) string {
	f.t.Helper()
	return f.scalar(`SELECT COUNT(*)::text FROM listens WHERE user_id = $1::uuid`, user)
}

func TestRecordListens_StoresWhatWasReported(t *testing.T) {
	f := newFixture(t)
	l := listen(f.addTrack("Song"))
	l.StartedAt = time.Now().Add(-time.Hour).UTC().Truncate(time.Second).Format(time.RFC3339)
	l.EndReason, l.FromType, l.FromID = "next", "release", uuid.NewString()

	assert.Zero(t, f.record(f.user, l))
	assert.Equal(t, fmt.Sprintf("%s %s %s 120.5 next release %s", l.ID, l.TrackID, l.StartedAt, l.FromID), f.scalar(`
		SELECT concat_ws(' ', id, track_id, to_char(started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
			seconds_heard, end_reason, from_type, from_id)
		FROM listens WHERE user_id = $1::uuid`, f.user))
	assert.Equal(t, "0", f.scalar(`SELECT COUNT(*)::text FROM listening_history`), "history is /played's")
}

func TestRecordListens_SameReportTwiceCountsOnce(t *testing.T) {
	f := newFixture(t)
	l := listen(f.addTrack("Song"))
	again := l
	again.EndReason = "stopped"

	f.record(f.user, l)
	f.record(f.user, l, listen(l.TrackID))
	assert.Equal(t, "2", f.listenCount(f.user), "the known id is ignored, the new one stored")
	f.record(f.user, again)
	assert.Equal(t, "finished", f.scalar(`SELECT end_reason FROM listens WHERE id = $1::uuid`, l.ID), "the first report stays")

	twice := listen(l.TrackID)
	other := twice
	other.EndReason = "stopped"
	f.record(f.user, twice, other)
	assert.Equal(t, "3", f.listenCount(f.user), "one batch may hold an id twice")
	assert.Equal(t, "finished", f.scalar(`SELECT end_reason FROM listens WHERE id = $1::uuid`, twice.ID))
}

func TestRecordListens_SameIDFromTwoUsers(t *testing.T) {
	f := newFixture(t)
	other := f.newUser()
	mine := listen(f.addTrack("Mine"))
	theirs := listen(f.addTrack("Theirs"))
	theirs.ID = mine.ID

	assert.Zero(t, f.record(f.user, mine))
	assert.Zero(t, f.record(other, theirs))
	for user, want := range map[string]string{f.user: mine.TrackID, other: theirs.TrackID} {
		assert.Equal(t, want, f.scalar(`SELECT track_id::text FROM listens WHERE user_id = $1::uuid AND id = $2::uuid`, user, mine.ID))
	}
}

func TestRecordListens_DeletedSongIsLeftOut(t *testing.T) {
	f := newFixture(t)
	gone := listen(f.addTrack("Gone"))
	before, after := listen(f.addTrack("Before")), listen(f.addTrack("After"))
	f.record(f.user, listen(gone.TrackID))
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, gone.TrackID)
	assert.Equal(t, "0", f.listenCount(f.user), "a song's listens go with it")

	assert.Zero(t, f.record(f.user, before, gone, after))
	assert.Equal(t, "2", f.scalar(`SELECT COUNT(*)::text FROM listens WHERE id IN ($1::uuid, $2::uuid)`, before.ID, after.ID))
	assert.Equal(t, "2", f.listenCount(f.user))
}

// A scan may delete a song while a report of it comes in.
func TestRecordListens_SongDeletedMeanwhile(t *testing.T) {
	f := newFixture(t)
	gone, kept := listen(f.addTrack("Gone")), listen(f.addTrack("Kept"))
	scan, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer func() { _ = scan.Rollback(f.ctx) }()
	_, err = scan.Exec(f.ctx, `DELETE FROM tracks WHERE id = $1::uuid`, gone.TrackID)
	require.NoError(t, err)

	done := make(chan error, 1)
	go func() {
		_, err := listening.NewService(f.pool).RecordListens(f.ctx, f.user, []listening.Listen{gone, kept})
		done <- err
	}()
	require.Eventually(t, func() bool {
		return f.scalar(`SELECT COUNT(*)::text FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%INTO listens%'`) == "1"
	}, 10*time.Second, 20*time.Millisecond, "the report waits for the scan")
	require.NoError(t, scan.Commit(f.ctx))
	require.NoError(t, <-done)
	assert.Equal(t, kept.ID, f.scalar(`SELECT string_agg(id::text, ',') FROM listens`))
}

func TestRecordListens_StationTheUserMayNotSee(t *testing.T) {
	f := newFixture(t)
	track, other := f.addTrack("Song"), f.newUser()
	station := func(owner any) string {
		return f.scalar(`INSERT INTO stations (user_id, name) VALUES ($1::uuid, 'Station') RETURNING id::text`, owner)
	}
	own, shared, private, deleted := station(f.user), station(nil), station(other), uuid.NewString()

	for _, tc := range []struct{ name, fromType, id, want string }{
		{"own", "station", own, own},
		{"shared", "station", shared, shared},
		{"someone else's", "station", private, "none"},
		{"deleted", "station", deleted, "none"},
		{"no id", "station", "", "none"},
		{"not an id", "station", "station-1\x00", "none"},
		{"another type", "release", deleted, deleted},
		{"a type of a later version", "daily_mix", deleted, deleted},
	} {
		t.Run(tc.name, func(t *testing.T) {
			l := listen(track)
			l.FromType, l.FromID = tc.fromType, tc.id
			assert.Zero(t, f.record(f.user, l))
			assert.Equal(t, tc.fromType+" "+tc.want, f.scalar(`
				SELECT from_type || ' ' || COALESCE(from_id::text, 'none') FROM listens WHERE id = $1::uuid`, l.ID))
		})
	}

	f.exec(`DELETE FROM stations WHERE id = $1::uuid`, own)
	assert.Equal(t, "1", f.scalar(`SELECT COUNT(*)::text FROM listens WHERE from_id = $1::uuid`, own), "listens outlive their station")
}

func TestRecordListens_StartTimes(t *testing.T) {
	f := newFixture(t)
	track := f.addTrack("Song")
	at := func(d time.Duration) listening.Listen {
		l := listen(track)
		l.StartedAt = time.Now().Add(d).Format(time.RFC3339Nano)
		return l
	}
	const day = 24 * time.Hour
	recent, old, tooOld, future := at(-time.Minute), at(-90*day+time.Minute), at(-90*day-time.Minute), at(48*time.Hour)

	assert.Equal(t, 1, f.record(f.user, recent, old, tooOld, future))
	assert.Equal(t, "0", f.scalar(`SELECT COUNT(*)::text FROM listens WHERE id = $1::uuid`, tooOld.ID))
	age := func(l listening.Listen) time.Duration {
		var started time.Time
		require.NoError(t, f.pool.QueryRow(f.ctx, `SELECT started_at FROM listens WHERE id = $1::uuid`, l.ID).Scan(&started))
		return time.Since(started)
	}
	assert.InDelta(t, time.Minute, age(recent), float64(30*time.Second))
	assert.InDelta(t, 90*day-time.Minute, age(old), float64(30*time.Second))
	assert.InDelta(t, 0, age(future), float64(30*time.Second), "the future becomes now")
}

// One bad listen must not cost the client the rest of its batch.
func TestRecordListens_BadValueLeavesOutThatListen(t *testing.T) {
	f := newFixture(t)
	track := f.addTrack("Song")
	seconds := func(v float64) func(*listening.Listen) {
		return func(l *listening.Listen) { l.SecondsHeard = &v }
	}
	stored := 0
	for name, change := range map[string]func(*listening.Listen){
		"id":                 func(l *listening.Listen) { l.ID = "1" },
		"no id":              func(l *listening.Listen) { l.ID = "" },
		"track":              func(l *listening.Listen) { l.TrackID = "1" },
		"no start":           func(l *listening.Listen) { l.StartedAt = "" },
		"start":              func(l *listening.Listen) { l.StartedAt = "yesterday" },
		"no seconds":         func(l *listening.Listen) { l.SecondsHeard = nil },
		"negative seconds":   seconds(-1),
		"NaN seconds":        seconds(math.NaN()),
		"infinite seconds":   seconds(math.Inf(1)),
		"more than a day":    seconds(24*60*60 + 1),
		"end reason":         func(l *listening.Listen) { l.EndReason = "bored" },
		"no from type":       func(l *listening.Listen) { l.FromType = "" },
		"from type not text": func(l *listening.Listen) { l.FromType = "a\x00b" },
		"long from type":     func(l *listening.Listen) { l.FromType = "abcdefghijklmnopqrstuvwxyzabcdefg" },
	} {
		t.Run(name, func(t *testing.T) {
			bad, good := listen(track), listen(track)
			change(&bad)
			assert.Equal(t, 1, f.record(f.user, bad, good))
			assert.Equal(t, "1", f.scalar(`SELECT COUNT(*)::text FROM listens WHERE id = $1::uuid`, good.ID))
			stored++
			assert.Equal(t, fmt.Sprint(stored), f.listenCount(f.user), "only the good one is stored")
		})
	}

	none, day := listen(track), listen(track)
	seconds(0)(&none)
	seconds(24 * 60 * 60)(&day)
	assert.Zero(t, f.record(f.user, none, day), "the bounds themselves are fine")
}

func TestRecordListens_GoWithTheirUser(t *testing.T) {
	f := newFixture(t)
	f.record(f.user, listen(f.addTrack("Song")))
	f.exec(`DELETE FROM users WHERE id = $1::uuid`, f.user)
	assert.Equal(t, "0", f.scalar(`SELECT COUNT(*)::text FROM listens`))
}

// A skip ends with next or removed before 30 seconds or half the song,
// whichever is shorter.
func TestSkipped(t *testing.T) {
	f := newFixture(t)
	for _, tc := range []struct {
		name     string
		duration any
		seconds  float64
		reason   string
		want     bool
	}{
		{"long song, before 30 seconds", 240.0, 29.9, "next", true},
		{"long song, at 30 seconds", 240.0, 30, "next", false},
		{"long song, removed", 240.0, 5, "removed", true},
		{"long song, removed late", 240.0, 100, "removed", false},
		{"short song, before half", 40.0, 19.9, "next", true},
		{"short song, at half", 40.0, 20, "next", false},
		{"a minute, both rules meet", 60.0, 29.9, "next", true},
		{"never heard", 240.0, 0, "next", true},
		{"finished", 240.0, 5, "finished", false},
		{"previous", 240.0, 5, "previous", false},
		{"replaced", 240.0, 5, "replaced", false},
		{"stopped", 240.0, 5, "stopped", false},
		{"unknown length, before 30 seconds", nil, 29.9, "next", true},
		{"unknown length, at 30 seconds", nil, 30, "next", false},
		{"length 0 is unknown", 0.0, 10, "next", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			l := listen(f.addTrack(tc.name))
			f.exec(`UPDATE tracks SET duration_seconds = $2 WHERE id = $1::uuid`, l.TrackID, tc.duration)
			l.SecondsHeard, l.EndReason = &tc.seconds, tc.reason
			f.record(f.user, l)
			assert.Equal(t, fmt.Sprint(tc.want), f.scalar(`
				SELECT (`+listening.Skipped("l", "t")+`)::text
				FROM listens l JOIN tracks t ON t.id = l.track_id WHERE l.id = $1::uuid`, l.ID))
		})
	}
}

// Finished means heard to the end: not after a jump there, and also when the
// user went on during the last tenth. A listen that was finished is counted as
// a play too, whatever the song's length.
func TestFinished(t *testing.T) {
	f := newFixture(t)
	for _, tc := range []struct {
		name              string
		duration          any
		seconds           float64
		reason            string
		finished, counted bool
	}{
		{"to the end", 240.0, 240, "finished", true, true},
		{"faded into the next", 240.0, 228, "finished", true, true},
		{"after a jump over a part", 240.0, 130, "finished", true, true},
		{"after a jump to the end", 240.0, 40, "finished", false, true},
		{"on to the next at the end", 240.0, 217, "next", true, true},
		{"on to the next before", 240.0, 200, "next", false, true},
		{"stopped at the end", 240.0, 236, "stopped", true, true},
		{"skipped", 240.0, 29, "next", false, false},
		{"a short one", 20.0, 20, "finished", true, true},
		{"unknown length", nil, 100, "finished", true, true},
		{"unknown length, stopped", nil, 100, "stopped", false, true},
		{"length 0 is unknown", 0.0, 100, "finished", true, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			l := listen(f.addTrack(tc.name))
			f.exec(`UPDATE tracks SET duration_seconds = $2 WHERE id = $1::uuid`, l.TrackID, tc.duration)
			l.SecondsHeard, l.EndReason = &tc.seconds, tc.reason
			f.record(f.user, l)
			assert.Equal(t, fmt.Sprint(tc.finished, tc.counted), f.scalar(`
				SELECT `+listening.Finished("l", "t")+`::text || ' ' || `+listening.Counted("l", "t")+`::text
				FROM listens l JOIN tracks t ON t.id = l.track_id WHERE l.id = $1::uuid`, l.ID))
		})
	}
}
