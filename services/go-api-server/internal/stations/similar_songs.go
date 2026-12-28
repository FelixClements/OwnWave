package stations

import (
	"context"
	"fmt"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/playlists"
)

const (
	// maxLastSongs is how many of the last songs a request may name.
	maxLastSongs = 10
	// maxExcluded leaves room for the longest personal playlist and what was
	// played after it.
	maxExcluded = 11_000
	// similarPage is how many songs one answer has.
	similarPage = 20
	// similarChoice is how many songs the page is taken from: enough to keep
	// artists apart, and to put those first that the user has never heard.
	similarChoice = 50
	// maxSimilarRounds: when the songs near the last ones are all left out,
	// the search goes on to what is near those, up to so many steps away.
	maxSimilarRounds = 4
	// maxWeighed bounds how many songs are looked at to choose from.
	maxWeighed = 500
)

// SimilarRequest asks for songs that fit the last ones that played.
type SimilarRequest struct {
	// TrackIDs are the last songs that played, the latest last.
	TrackIDs []string `json:"track_ids"`
	// ExcludeTrackIDs are songs that must not come back, such as those of the
	// list that ended.
	ExcludeTrackIDs []string `json:"exclude_track_ids"`
}

// Why there are no similar songs.
const (
	ReasonNotInLibrary   = "not_in_library"
	ReasonNotAnalysed    = "not_analysed"
	ReasonNothingSimilar = "nothing_similar"
)

// SimilarSongs is the answer. Reason is set when there are no songs.
type SimilarSongs struct {
	Songs  []QueueTrack `json:"songs"`
	Reason string       `json:"reason,omitempty"`
}

func validIDs(field string, ids []string) error {
	for i, id := range ids {
		u, err := uuid.Parse(id)
		if err != nil {
			return fmt.Errorf("%w: %s must be valid ids", ErrInvalid, field)
		}
		ids[i] = u.String()
	}
	return nil
}

// Similar returns songs that go on from the last ones that played, for a
// player whose list has ended. It stores nothing. The songs are those nearest
// to each of the last ones in turn, less any copy of the last ones, of what
// the request leaves out, of what the user banned, and of what they heard or
// skipped within the recent-play window. That last part, and that a client
// asks with other songs each time, makes the music move on when it is called
// again and again.
func (s *Service) Similar(ctx context.Context, userID string, req SimilarRequest) (SimilarSongs, error) {
	if n := len(req.TrackIDs); n == 0 || n > maxLastSongs {
		return SimilarSongs{}, fmt.Errorf("%w: track_ids must be the last 1 to %d songs that played", ErrInvalid, maxLastSongs)
	}
	if len(req.ExcludeTrackIDs) > maxExcluded {
		return SimilarSongs{}, fmt.Errorf("%w: exclude_track_ids is longer than %d ids", ErrInvalid, maxExcluded)
	}
	if err := validIDs("track_ids", req.TrackIDs); err != nil {
		return SimilarSongs{}, err
	}
	if err := validIDs("exclude_track_ids", req.ExcludeTrackIDs); err != nil {
		return SimilarSongs{}, err
	}

	last, err := s.lastSongs(ctx, req.TrackIDs)
	if err != nil {
		return SimilarSongs{}, err
	}
	if len(last) == 0 {
		return SimilarSongs{Songs: []QueueTrack{}, Reason: ReasonNotInLibrary}, nil
	}
	now := time.Now()
	out, err := s.leftOut(ctx, userID, append(slices.Clone(last), req.ExcludeTrackIDs...), now)
	if err != nil {
		return SimilarSongs{}, err
	}

	lists, infos := newNeighbourLists(s.pool), newSongInfos(s.pool)
	if err := infos.load(ctx, last); err != nil {
		return SimilarSongs{}, err
	}
	walks := make([]*walk, len(last))
	for i, id := range last {
		walks[i] = newWalk(id)
	}
	var chosen []string
	for round := 1; round <= maxSimilarRounds && len(chosen) < similarPage; round++ {
		if err := stepAll(ctx, lists, walks); err != nil {
			return SimilarSongs{}, err
		}
		if len(lists.of) == 0 {
			return SimilarSongs{Songs: []QueueTrack{}, Reason: ReasonNotAnalysed}, nil
		}
		if round < songStationRounds {
			continue
		}
		found := inTurn(walks, out)
		if err := infos.load(ctx, found); err != nil {
			return SimilarSongs{}, err
		}
		names, err := s.namesLeftOut(ctx, out, found)
		if err != nil {
			return SimilarSongs{}, err
		}
		chosen = infos.choose(found, similarChoice, names)
	}
	if len(chosen) == 0 {
		return SimilarSongs{Songs: []QueueTrack{}, Reason: ReasonNothingSimilar}, nil
	}

	items, err := s.readSongs(ctx, `FALSE`, `hs.song_id = ANY($2::uuid[])`, `t.id = ANY($2::uuid[])`, sqlArgs{userID, chosen})
	if err != nil {
		return SimilarSongs{}, err
	}
	if err := attachCredits(ctx, s.pool, items); err != nil {
		return SimilarSongs{}, err
	}
	place := map[string]int{}
	for i, id := range chosen {
		place[id] = i
	}
	before := make([][]string, 0, len(last))
	for _, id := range slices.Backward(last) {
		before = append(before, infos.of[id].artists)
	}
	songs := spreadEvenly(before, songsByTurn(items, place, s.recentHours, now), similarPage)
	return SimilarSongs{Songs: queuePage(songs[:min(len(songs), similarPage)])}, nil
}

// lastSongs returns the songs these files are copies of, the latest first and
// each once.
func (s *Service) lastSongs(ctx context.Context, trackIDs []string) ([]string, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT so.song_id::text FROM unnest($1::uuid[]) WITH ORDINALITY AS l(id, n)
		JOIN songs so ON so.track_id = l.id GROUP BY so.song_id ORDER BY MAX(l.n) DESC
	`, trackIDs)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

// leftOut returns the songs that must not come: those of the given files,
// and what the user banned or has heard lately, be it for a second. It reads
// listening_history, listens and track_feedback, which listening writes.
func (s *Service) leftOut(ctx context.Context, userID string, trackIDs []string, now time.Time) (map[string]bool, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT DISTINCT so.song_id::text FROM (
			SELECT unnest($2::uuid[]) AS track_id
			UNION ALL SELECT track_id FROM track_feedback WHERE user_id = $1::uuid AND feedback = 'ban'
			UNION ALL SELECT track_id FROM listening_history WHERE user_id = $1::uuid AND played_at > $3
			UNION ALL SELECT track_id FROM listens WHERE user_id = $1::uuid AND started_at > $3
		) x JOIN songs so ON so.track_id = x.track_id
	`, userID, trackIDs, now.Add(-time.Duration(s.recentHours)*time.Hour))
	if err != nil {
		return nil, err
	}
	out := map[string]bool{}
	var id string
	_, err = pgx.ForEachRow(rows, []any{&id}, func() error { out[id] = true; return nil })
	return out, err
}

// namesLeftOut returns the names of the songs left out that share an artist
// with one of those found, so that no other edit of them comes either.
func (s *Service) namesLeftOut(ctx context.Context, out map[string]bool, found []string) (playlists.SongNames, error) {
	ids := make([]string, 0, len(out))
	for id := range out {
		ids = append(ids, id)
	}
	rows, err := s.pool.Query(ctx, `
		SELECT t.title, a.name FROM tracks t JOIN artists a ON a.id = t.artist_id
		WHERE t.id = ANY($1::uuid[]) AND t.id IN (
			SELECT o.track_id FROM track_credits o JOIN track_credits f ON f.artist_id = o.artist_id
			WHERE f.track_id = ANY($2::uuid[]))
	`, ids, found)
	if err != nil {
		return nil, err
	}
	names := playlists.SongNames{}
	var title, artist string
	_, err = pgx.ForEachRow(rows, []any{&title, &artist}, func() error { names.Add(playlists.NameSong(title, artist)); return nil })
	return names, err
}

// inTurn takes the songs the walks have found, the best of each in turn, each
// song once and none that is left out.
func inTurn(walks []*walk, out map[string]bool) []string {
	found, seen := []string{}, map[string]bool{}
	next := make([]int, len(walks))
	for more := true; more; {
		more = false
		for i, w := range walks {
			for next[i] < len(w.found) && (seen[w.found[next[i]]] || out[w.found[next[i]]]) {
				next[i]++
			}
			if next[i] < len(w.found) && len(found) < maxWeighed {
				seen[w.found[next[i]]], more = true, true
				found = append(found, w.found[next[i]])
			}
		}
	}
	return found
}
