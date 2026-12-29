package stations

import (
	"cmp"
	"context"
	"slices"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/playlists"
)

// Rediscover has the songs a user pressed the heart for and has not heard for
// a while, the one from longest ago first.
const (
	rediscoverName = "Rediscover"
	// rediscoverSongs is how many it has at most, and rediscoverNeeds at least.
	rediscoverSongs = 100
	rediscoverNeeds = 15
	// restsFor is for how many days a song was not heard.
	restsFor = 60
)

// restedBy is when a song must have been heard last, at the latest, to have
// rested on this day. It goes by the start of the day, so it is the same for
// every run of a day.
func restedBy(day time.Time) time.Time { return day.AddDate(0, 0, -restsFor) }

// rediscover chooses the songs of the user's Rediscover station for the day. It
// returns none when there are too few.
//
// A song rests from its last play, whatever it was played on and however
// short, or from the like when there is no play. Only the like counts, not the
// liking: that says what a user may want to hear now. Of two edits of a song
// the one that rests longer is on it.
func rediscover(ctx context.Context, q querier, userID string, day time.Time, l liking) ([]dailyStation, error) {
	hidden, err := hiddenOnRediscover(ctx, q, userID)
	if err != nil {
		return nil, err
	}
	since, rested := map[string]time.Time{}, []string{}
	for song, at := range l.likedAt {
		if heard, ok := l.heardAt[song]; ok {
			at = heard
		}
		if !at.After(restedBy(day)) && !hidden[song] {
			since[song], rested = at, append(rested, song)
		}
	}
	if len(rested) < rediscoverNeeds {
		return nil, nil
	}
	slices.SortFunc(rested, func(a, b string) int { return cmp.Or(since[a].Compare(since[b]), cmp.Compare(a, b)) })

	infos, names, songs := newSongInfos(q), playlists.SongNames{}, []string{}
	for some := range slices.Chunk(rested, 2*rediscoverSongs) {
		if err := infos.load(ctx, some); err != nil {
			return nil, err
		}
		// An artist can have all of them: the user chose each song.
		songs = append(songs, infos.chooseWith(rediscoverSongs, some, rediscoverSongs-len(songs), names)...)
		if len(songs) == rediscoverSongs {
			break
		}
	}
	if len(songs) < rediscoverNeeds {
		return nil, nil
	}
	return []dailyStation{{sort: dailyRediscover, name: rediscoverName, place: rediscoverPlace, songs: songs}}, nil
}

// hiddenOnRediscover are the songs the user hid on the station.
func hiddenOnRediscover(ctx context.Context, q querier, userID string) (map[string]bool, error) {
	rows, err := q.Query(ctx, `
		SELECT so.song_id::text
		FROM station_hidden_tracks h JOIN stations s ON s.id = h.station_id JOIN songs so ON so.track_id = h.track_id
		WHERE h.user_id = $1::uuid AND s.user_id = $1::uuid AND s.daily = $2
	`, userID, dailyRediscover)
	if err != nil {
		return nil, err
	}
	ids, err := pgx.CollectRows(rows, pgx.RowTo[string])
	return setOf(ids), err
}
