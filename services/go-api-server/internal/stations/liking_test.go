package stations

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

var likingNow = time.Date(2026, 6, 15, 4, 0, 0, 0, time.UTC)

func daysAgo(days float64) time.Time {
	return likingNow.Add(-time.Duration(days * 24 * float64(time.Hour)))
}

func finishedAt(days float64) play { return play{at: daysAgo(days), finished: true} }
func skippedAt(days float64) play  { return play{at: daysAgo(days), skipped: true} }

func TestPoints(t *testing.T) {
	likedAt := func(days float64) *time.Time { at := daysAgo(days); return &at }
	for _, tc := range []struct {
		name  string
		liked *time.Time
		plays []play
		want  float64
	}{
		{"nothing", nil, nil, 0},
		{"a like", likedAt(0), nil, 3},
		{"a like of 90 days ago", likedAt(90), nil, 1.5},
		{"an old like is still a like", likedAt(2000), nil, 1},
		{"finished", nil, []play{finishedAt(0)}, 1},
		{"finished 90 days ago", nil, []play{finishedAt(90)}, 0.5},
		{"finished 180 days ago", nil, []play{finishedAt(180)}, 0.25},
		{"finished often", nil, []play{finishedAt(0), finishedAt(0), finishedAt(0), finishedAt(0), finishedAt(0)}, 3},
		{"liked and finished often", likedAt(0), []play{finishedAt(0), finishedAt(0), finishedAt(0), finishedAt(0)}, 6},
		{"skipped", nil, []play{skippedAt(0)}, -1},
		{"a skip outweighs an older play", nil, []play{finishedAt(90), skippedAt(0)}, -0.5},
		{"a play outweighs an older skip", nil, []play{skippedAt(90), finishedAt(0)}, 0.5},
		{"more plays than count do not hide skips", nil, []play{finishedAt(0), finishedAt(0), finishedAt(0), finishedAt(0), skippedAt(0), skippedAt(0)}, 1},
		{"neither to the end nor skipped", nil, []play{{at: daysAgo(0)}}, 0},
		{"a clock that is ahead", nil, []play{finishedAt(-2)}, 1},
	} {
		require.InDelta(t, tc.want, points(tc.liked, tc.plays, likingNow), 1e-9, tc.name)
	}
}

// How a play of the history ended shows in when the next one was reported.
func TestReportedPlayFinished(t *testing.T) {
	const length = 200.0
	for _, tc := range []struct {
		name   string
		length any
		next   any
		want   bool
	}{
		{"the next song followed", length, 200.0, true},
		{"it faded into the next song", length, 188.0, true},
		{"it was left near its end", length, 179.0, false},
		{"it was left soon", length, 40.0, false},
		{"some skipped songs in between", length, 500.0, true},
		{"a long break after it", length, 200.0 + 601, false},
		{"nothing after it", length, nil, false},
		{"unknown length", nil, 200.0, false},
		{"length 0", 0.0, 5.0, false},
	} {
		r := reportedPlay{at: likingNow}
		if v, ok := tc.length.(float64); ok {
			r.seconds = &v
		}
		if v, ok := tc.next.(float64); ok {
			d := time.Duration(v * float64(time.Second))
			r.next = &d
		}
		require.Equal(t, tc.want, r.finished(), tc.name)
	}
}

// One play is in the listens and in the history, and counts once.
func TestPlaysOf(t *testing.T) {
	start := daysAgo(5)
	after := func(d time.Duration) time.Time { return start.Add(d) }
	listen := func(at time.Time, finished, counted bool) listenedPlay {
		l := listenedPlay{play: play{at: at, finished: finished, skipped: !counted}}
		if counted {
			when := at.Add(30 * time.Second)
			l.counted = &when
		}
		return l
	}
	length, next := 200.0, 200*time.Second
	reported := func(at time.Time) reportedPlay { return reportedPlay{at: at, seconds: &length, next: &next} }

	for _, tc := range []struct {
		name                   string
		listens                []listenedPlay
		reported               []reportedPlay
		plays, finished, skips int
	}{
		{"both records of one play", []listenedPlay{listen(start, true, true)}, []reportedPlay{reported(after(30 * time.Second))}, 1, 1, 0},
		{"the listen knows it was left, the history does not", []listenedPlay{listen(start, false, true)}, []reportedPlay{reported(after(30 * time.Second))}, 1, 0, 0},
		{"only the history", nil, []reportedPlay{reported(start), reported(after(time.Hour))}, 2, 2, 0},
		{"on repeat the history has one row", []listenedPlay{listen(start, true, true), listen(after(200*time.Second), true, true)}, []reportedPlay{reported(after(30 * time.Second))}, 2, 2, 0},
		{"an app without listens played it an hour later", []listenedPlay{listen(start, true, true)}, []reportedPlay{reported(after(30 * time.Second)), reported(after(time.Hour))}, 2, 2, 0},
		{"the same, and the later play is listed first", []listenedPlay{listen(after(time.Hour), true, true)}, []reportedPlay{reported(start), reported(after(time.Hour + 30*time.Second))}, 2, 2, 0},
		{"a skip has no row in the history", []listenedPlay{listen(after(-time.Minute), false, false)}, []reportedPlay{reported(after(time.Hour))}, 2, 1, 1},
		{"a clock that is ahead gives the listen the time of its end", []listenedPlay{listen(after(8*time.Minute), true, true)}, []reportedPlay{reported(after(30 * time.Second))}, 1, 1, 0},
		{"the history was told late", []listenedPlay{listen(start, true, true)}, []reportedPlay{reported(after(5 * time.Hour))}, 1, 1, 0},
		{"days apart they are two plays", []listenedPlay{listen(start, true, true)}, []reportedPlay{reported(after(48 * time.Hour))}, 2, 2, 0},
	} {
		plays := playsOf(tc.listens, tc.reported)
		finished, skipped := 0, 0
		for _, p := range plays {
			if p.finished {
				finished++
			}
			if p.skipped {
				skipped++
			}
		}
		require.Equal(t, [3]int{tc.plays, tc.finished, tc.skips}, [3]int{len(plays), finished, skipped}, tc.name)
	}
}
