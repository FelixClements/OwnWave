package stations

import (
	"context"
	"math"
	"slices"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/listening"
)

// A user's liking of a song: how much they like it, in points, worked out from
// their like, the times they heard it to its end and their skips. Only the
// stations OwnWave makes for one user go by it (docs/adr/0013).
const (
	likePoints   = 3.0
	finishPoints = 1.0
	skipPoints   = 1.0
	// maxFinished is what all the times a song was finished are worth at most.
	maxFinished = 3.0
	// likingHalves is how long it takes for a point to be worth half.
	likingHalves = 90 * 24 * time.Hour
	// likeStays is what an old like is still worth: it holds until the user
	// takes it back.
	likeStays = 1.0
	// likedEnough is the liking of a song that counts as one the user likes:
	// finished once in the last 90 days, and not skipped since.
	likedEnough = 0.5
)

// Whether a play of listening_history went on to the end of the song shows in
// when the next one was reported, as each is reported at the same point.
const (
	// endsEarly is how much sooner than the song's length that may be: songs
	// fade into each other for up to 12 seconds.
	endsEarly = 20 * time.Second
	// endsLate is how much later. A user who skips a few songs takes a while to
	// the next play. After a longer break nobody knows how the song ended.
	endsLate = goesOnFor
)

// play is one time a user played a song.
type play struct {
	at                time.Time
	finished, skipped bool
}

// points is a user's liking of a song they liked at liked, nil for never, and
// played these times.
func points(liked *time.Time, plays []play, now time.Time) float64 {
	worth := func(at time.Time) float64 {
		return math.Exp2(-float64(max(0, now.Sub(at))) / float64(likingHalves))
	}
	var finished, skipped float64
	for _, p := range plays {
		switch {
		case p.finished:
			finished += finishPoints * worth(p.at)
		case p.skipped:
			skipped += skipPoints * worth(p.at)
		}
	}
	sum := min(finished, maxFinished) - skipped
	if liked != nil {
		sum += max(likePoints*worth(*liked), likeStays)
	}
	return sum
}

// reportedPlay is a row of listening_history.
type reportedPlay struct {
	at      time.Time
	seconds *float64 // the song's length
	// next is how long after it the user's next play was reported, nil for none.
	next *time.Duration
}

func (r reportedPlay) finished() bool {
	if r.seconds == nil || *r.seconds <= 0 || r.next == nil {
		return false
	}
	length := time.Duration(*r.seconds * float64(time.Second))
	return *r.next >= length-endsEarly && *r.next <= length+endsLate
}

// listenedPlay is a row of listens.
type listenedPlay struct {
	play
	// counted is when the client reported the play to listening_history as
	// well, nil when it was too short for that.
	counted *time.Time
}

const (
	// reportedEarly and reportedLate are how far from the time a listen gives
	// its row of listening_history may be. The listen has the time of the
	// client's clock, and that of its end when that clock is ahead.
	reportedEarly = 15 * time.Minute
	reportedLate  = 24 * time.Hour
)

// playsOf puts the two records of the plays of one song together, so that
// each play counts once. A listen says how it ended, so it wins, and takes the
// nearest row of the history with it. Rows that are left are from before there
// were listens or from an app that does not report them.
func playsOf(listens []listenedPlay, reported []reportedPlay) []play {
	plays := make([]play, 0, len(listens)+len(reported))
	taken := make([]bool, len(reported))
	for _, l := range listens {
		plays = append(plays, l.play)
		if l.counted == nil {
			continue
		}
		nearest, distance := -1, time.Duration(0)
		for i, r := range reported {
			d := r.at.Sub(*l.counted)
			if taken[i] || d < -reportedEarly || d > reportedLate {
				continue
			}
			if nearest < 0 || d.Abs() < distance {
				nearest, distance = i, d.Abs()
			}
		}
		if nearest >= 0 {
			taken[nearest] = true
		}
	}
	for i, r := range reported {
		if !taken[i] {
			plays = append(plays, play{at: r.at, finished: r.finished()})
		}
	}
	return plays
}

// liking is what a user thinks of the songs they know. Every copy of a song
// counts for it.
type liking struct {
	points map[string]float64
	// known are the songs the user liked, banned or heard, be it for a second.
	known map[string]bool
	// likedAt is when the user pressed the heart, for the songs that have it and
	// are not banned. The latest counts, of copies too: the user knew the song
	// then.
	likedAt map[string]time.Time
	// heardAt is the user's last play of a song by either record, be it for a
	// second.
	heardAt map[string]time.Time
}

// heard adds a play to heardAt.
func (l liking) heard(song string, at time.Time) {
	if at.After(l.heardAt[song]) {
		l.heardAt[song] = at
	}
}

// liked returns the songs the user likes enough.
func (l liking) liked() []string {
	out := []string{}
	for id, p := range l.points {
		if p >= likedEnough {
			out = append(out, id)
		}
	}
	slices.Sort(out)
	return out
}

// likingOf works out the user's liking of all songs. It reads track_feedback,
// listening_history and listens, which listening writes. Banned songs have no
// points.
func likingOf(ctx context.Context, q querier, userID string, now time.Time) (liking, error) {
	out := liking{points: map[string]float64{}, known: map[string]bool{}, likedAt: map[string]time.Time{}, heardAt: map[string]time.Time{}}
	var song string

	liked, banned := map[string]*time.Time{}, map[string]bool{}
	rows, err := q.Query(ctx, `
		SELECT so.song_id::text, f.feedback, MAX(f.created_at)
		FROM track_feedback f JOIN songs so ON so.track_id = f.track_id
		WHERE f.user_id = $1::uuid AND f.feedback IN ('like', 'ban') GROUP BY 1, 2
	`, userID)
	if err != nil {
		return out, err
	}
	var feedback string
	var at time.Time
	if _, err := pgx.ForEachRow(rows, []any{&song, &feedback, &at}, func() error {
		out.known[song] = true
		if feedback == "ban" {
			banned[song] = true
		} else {
			since := at
			liked[song] = &since
		}
		return nil
	}); err != nil {
		return out, err
	}

	listens := map[string][]listenedPlay{}
	rows, err = q.Query(ctx, `
		SELECT so.song_id::text, l.started_at, `+listening.Finished("l", "t")+`, `+listening.Skipped("l", "t")+`,
		       CASE WHEN `+listening.Counted("l", "t")+` THEN l.started_at + make_interval(secs => `+listening.CountsAfter("t")+`) END
		FROM listens l JOIN tracks t ON t.id = l.track_id JOIN songs so ON so.track_id = l.track_id
		WHERE l.user_id = $1::uuid ORDER BY l.started_at, l.id
	`, userID)
	if err != nil {
		return out, err
	}
	var l listenedPlay
	if _, err := pgx.ForEachRow(rows, []any{&song, &l.at, &l.finished, &l.skipped, &l.counted}, func() error {
		out.known[song] = true
		out.heard(song, l.at)
		listens[song] = append(listens[song], l)
		return nil
	}); err != nil {
		return out, err
	}

	reported := map[string][]reportedPlay{}
	rows, err = q.Query(ctx, `
		SELECT so.song_id::text, h.played_at, t.duration_seconds,
		       LEAD(h.played_at) OVER (ORDER BY h.played_at, h.id) - h.played_at
		FROM listening_history h JOIN tracks t ON t.id = h.track_id JOIN songs so ON so.track_id = h.track_id
		WHERE h.user_id = $1::uuid ORDER BY h.played_at, h.id
	`, userID)
	if err != nil {
		return out, err
	}
	var r reportedPlay
	if _, err := pgx.ForEachRow(rows, []any{&song, &r.at, &r.seconds, &r.next}, func() error {
		out.known[song] = true
		out.heard(song, r.at)
		reported[song] = append(reported[song], r)
		return nil
	}); err != nil {
		return out, err
	}

	for song := range out.known {
		if banned[song] {
			continue
		}
		out.points[song] = points(liked[song], playsOf(listens[song], reported[song]), now)
		if at := liked[song]; at != nil {
			out.likedAt[song] = *at
		}
	}
	return out, nil
}
