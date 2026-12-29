package listening

import (
	"context"
	"regexp"
	"time"

	"github.com/google/uuid"
)

const (
	// maxListenAge is how old a reported listen may be: phones that were
	// offline send theirs late.
	maxListenAge = 90 * 24 * time.Hour
	// maxSecondsHeard is far above any song. A song on repeat is a new
	// listen each time, so more is a mistake of the client.
	maxSecondsHeard = 24 * 60 * 60
	// fromStation is the FromType whose FromID is a station.
	fromStation = "station"
)

// endReasons are the ways a listen ends. The listens table checks them too.
var endReasons = map[string]bool{
	"finished": true, "next": true, "previous": true, "removed": true, "replaced": true, "stopped": true,
}

// fromTypePattern is all that is asked of a FromType. A type this version
// does not know is stored as it is, so later features can add theirs.
var fromTypePattern = regexp.MustCompile(`^[a-z0-9_]{1,32}$`)

// Listen is one time a song was played, as a client reports it. The fields
// are as loose as JSON allows, so that one bad value costs only its own
// listen (see RecordListens) and a missing number is not taken for 0.
type Listen struct {
	// ID is made by the client; a report sent twice counts once.
	ID        string `json:"id"`
	TrackID   string `json:"track_id"`
	StartedAt string `json:"started_at"`
	// SecondsHeard is time spent playing, without pauses and jumps.
	SecondsHeard *float64 `json:"seconds_heard"`
	EndReason    string   `json:"end_reason"`
	// FromType and FromID say what the song was played from.
	FromType string `json:"from_type"`
	FromID   string `json:"from_id"`
}

// RecordListens stores the listens a client reports. An id the user already
// reported is ignored, and a listen of a song that no longer exists is left
// out. So is one with a value that cannot be right, and invalid counts
// those: clients drop a report that is refused, so a single bad listen must
// not take the others with it.
//
// A start time in the future becomes now. A station the user may not see is
// stored without its id, by the same rule as in Record. Other ids are not
// checked: whoever reads them checks what the user may see.
func (s *Service) RecordListens(ctx context.Context, userID string, listens []Listen) (invalid int, err error) {
	var (
		now                                      = time.Now()
		ids, trackIDs, endReasonTexts, fromTypes []string
		startedAt                                []time.Time
		seconds                                  []float64
		fromIDs                                  []*string
	)
	for _, l := range listens {
		id, idErr := uuid.Parse(l.ID)
		trackID, trackErr := uuid.Parse(l.TrackID)
		started, startErr := time.Parse(time.RFC3339, l.StartedAt)
		if idErr != nil || trackErr != nil || startErr != nil || now.Sub(started) > maxListenAge ||
			l.SecondsHeard == nil || !(*l.SecondsHeard >= 0 && *l.SecondsHeard <= maxSecondsHeard) || // NaN is neither
			!endReasons[l.EndReason] || !fromTypePattern.MatchString(l.FromType) {
			invalid++
			continue
		}
		if started.After(now) {
			started = now
		}
		var fromID *string
		if v, err := uuid.Parse(l.FromID); err == nil {
			text := v.String()
			fromID = &text
		}
		ids = append(ids, id.String())
		trackIDs = append(trackIDs, trackID.String())
		startedAt = append(startedAt, started)
		seconds = append(seconds, *l.SecondsHeard)
		endReasonTexts = append(endReasonTexts, l.EndReason)
		fromTypes = append(fromTypes, l.FromType)
		fromIDs = append(fromIDs, fromID)
	}
	if len(ids) == 0 {
		return invalid, nil
	}
	// The lock on the tracks makes this wait for a scan that is deleting one
	// and then leave it out. Without it the foreign key would refuse the
	// whole batch.
	_, err = s.pool.Exec(ctx, `
		INSERT INTO listens (user_id, id, track_id, started_at, seconds_heard, end_reason, from_type, from_id)
		SELECT $1::uuid, v.id, v.track_id, v.started_at, v.seconds_heard, v.end_reason, v.from_type,
		       CASE WHEN v.from_type <> $9 OR EXISTS (
		           SELECT 1 FROM stations s WHERE s.id = v.from_id AND (s.user_id = $1::uuid OR s.user_id IS NULL)
		       ) THEN v.from_id END
		FROM unnest($2::uuid[], $3::uuid[], $4::timestamptz[], $5::float8[], $6::text[], $7::text[], $8::uuid[])
		     WITH ORDINALITY AS v(id, track_id, started_at, seconds_heard, end_reason, from_type, from_id, position)
		JOIN tracks t ON t.id = v.track_id
		ORDER BY v.position
		FOR KEY SHARE OF t
		ON CONFLICT (user_id, id) DO NOTHING
	`, userID, ids, trackIDs, startedAt, seconds, endReasonTexts, fromTypes, fromIDs, fromStation)
	return invalid, err
}

// CountsAfter is SQL for the seconds after which a play of the song counts: 30,
// or half the song if that is shorter. Without a known length it is 30.
//
// This is the only place with the rule, and the predicates below are the only
// ones that say how a listen ended. They are SQL, as the taste predicates of
// the stations package are, because their readers use them in queries.
func CountsAfter(track string) string {
	// LEAST ignores a NULL.
	return `LEAST(30, CASE WHEN ` + track + `.duration_seconds > 0 THEN ` + track + `.duration_seconds / 2 END)`
}

// Counted is an SQL predicate on a row of listens and its row of tracks (at
// the given aliases): the song was heard for so long that the client also
// reported a play, which is a row of listening_history.
func Counted(listen, track string) string {
	return `(` + listen + `.seconds_heard >= ` + CountsAfter(track) + `)`
}

// Skipped is a predicate like Counted: the listen was a skip. It ended with
// next or removed before the point where a play counts.
func Skipped(listen, track string) string {
	return `(` + listen + `.end_reason IN ('next', 'removed') AND NOT ` + Counted(listen, track) + `)`
}

// Finished is a predicate like Counted: the song was heard to its end. A user
// who jumps to the end has not heard it, and one who goes on during the last
// tenth has.
func Finished(listen, track string) string {
	seconds, heard := track+`.duration_seconds`, listen+`.seconds_heard`
	return `COALESCE(` + listen + `.end_reason = 'finished' AND (` + seconds + ` > 0) IS NOT TRUE
		OR ` + seconds + ` > 0 AND ` + heard + ` >= ` + seconds + ` * CASE WHEN ` + listen + `.end_reason = 'finished' THEN 0.5 ELSE 0.9 END, FALSE)`
}
