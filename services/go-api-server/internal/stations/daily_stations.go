package stations

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// Daily stations (docs/adr/0013): personal stations that OwnWave makes once a
// day from what a user listens to, and that nobody edits. There are two sorts,
// the daily mixes and Rediscover. To clients they are custom stations, marked by
// Station.MadeForYou: a kind of their own would break the installed Android
// apps.
const (
	dailyMix        = "mix"
	dailyRediscover = "rediscover"

	// rediscoverPlace is behind all the mixes a user can have.
	rediscoverPlace = maxMixes + 1

	// dayStartsAt is the hour a new day starts for daily stations, so that they
	// do not change on somebody who listens until late.
	dayStartsAt = 4
	// dailyFor is how long after the last play a user's mixes are made.
	dailyFor = 30 * 24 * time.Hour
)

// MadeForYou marks a station that OwnWave makes for one user every day.
type MadeForYou struct {
	// Type is what it is. Clients take one they do not know as a daily station
	// all the same.
	Type string `json:"type"`
	// Date is the day its songs are for.
	Date string `json:"date"`
}

// madeForYouTypes are the types clients see for the sorts stored in daily.
var madeForYouTypes = map[string]string{dailyMix: "daily_mix", dailyRediscover: "rediscover"}

// errMadeForYou refuses a change of a daily station, by its owner or an admin.
var errMadeForYou = fmt.Errorf("%w: OwnWave makes this station for you every day, so it cannot be changed or deleted.", ErrConflict)

// WithTimeZone sets the time zone in which a new day starts for daily
// stations. The default is UTC.
func WithTimeZone(zone *time.Location) Option {
	return func(s *Service) {
		if zone != nil {
			s.zone = zone
		}
	}
}

// dayOf returns the start of the day of daily stations that now is in.
func (s *Service) dayOf(now time.Time) time.Time {
	now = now.In(s.zone)
	start := time.Date(now.Year(), now.Month(), now.Day(), dayStartsAt, 0, 0, 0, s.zone)
	if now.Before(start) {
		start = start.AddDate(0, 0, -1)
	}
	return start
}

// CoverMaxAge is how long a client may keep the station's cover. That of a
// daily station changes with its songs.
func (s *Service) CoverMaxAge(st Station, now time.Time) time.Duration {
	const always = 24 * time.Hour
	if st.MadeForYou == nil {
		return always
	}
	today := s.dayOf(now)
	if st.MadeForYou.Date < today.Format(time.DateOnly) { // today's is yet to be made
		return time.Minute
	}
	return today.AddDate(0, 0, 1).Sub(now)
}

// dailyStation is one that a run makes.
type dailyStation struct {
	sort, genre, name string
	place             int // among the user's daily stations
	songs             []string
}

// MakeDailyStations makes the daily stations of every user who has none for
// today yet, and returns for how many users it did. It is cheap when there is
// nothing to do, so it can run at any time and as often as wanted.
//
// Users who have stopped listening get no mixes, but still Rediscover: it has
// the most then, and is there when they are back. If they are back later that
// day, another run makes their mixes and leaves Rediscover as it is.
//
// Each user has a transaction of their own that starts by taking the day. A
// second run at the same time, also of another server, waits for that and then
// finds nothing to do. One that fails takes nothing, and the next run tries
// again. Scans, plays and feedback do not wait for it.
func (s *Service) MakeDailyStations(ctx context.Context, now time.Time) (int, error) {
	began, today := time.Now(), s.dayOf(now)
	type listener struct {
		id     string
		active bool
	}
	rows, err := s.pool.Query(ctx, `
		SELECT u.id::text, x.listened FROM users u CROSS JOIN LATERAL (
			SELECT EXISTS (SELECT 1 FROM listening_history h WHERE h.user_id = u.id AND h.played_at > $2)
			    OR EXISTS (SELECT 1 FROM listens l WHERE l.user_id = u.id AND l.started_at > $2) AS listened
		) x
		WHERE NOT EXISTS (
			SELECT 1 FROM daily_station_runs r
			WHERE r.user_id = u.id AND (r.day > $1::date OR r.day = $1::date AND (r.listened OR NOT x.listened))
		) AND (x.listened OR EXISTS (SELECT 1 FROM stations s WHERE s.user_id = u.id AND s.daily_active)
		    OR (SELECT COUNT(*) FROM track_feedback f WHERE f.user_id = u.id AND f.feedback = 'like' AND f.created_at <= $3) >= $4)
		ORDER BY u.created_at, u.id
	`, today.Format(time.DateOnly), today.Add(-dailyFor), restedBy(today), rediscoverNeeds)
	if err != nil {
		return 0, err
	}
	users, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (listener, error) {
		var u listener
		return u, row.Scan(&u.id, &u.active)
	})
	if err != nil {
		return 0, err
	}
	n, stationCount := 0, 0
	var failed []error
	for _, u := range users {
		var made []dailyStation
		var sorts []string
		err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) (err error) {
			if sorts, err = takeDay(ctx, tx, u.id, today, u.active); err != nil || len(sorts) == 0 {
				return err
			}
			l, err := likingOf(ctx, tx, u.id, today)
			if err != nil {
				return err
			}
			if u.active {
				if made, err = dailyMixes(ctx, tx, u.id, today, l); err != nil {
					return err
				}
			}
			if slices.Contains(sorts, dailyRediscover) {
				again, err := rediscover(ctx, tx, u.id, today, l)
				if err != nil {
					return err
				}
				made = append(made, again...)
			}
			return storeDailyStations(ctx, tx, u.id, today, now, sorts, made)
		})
		if ctx.Err() != nil {
			return n, ctx.Err()
		}
		if err != nil {
			failed = append(failed, fmt.Errorf("daily stations of user %s: %w", u.id, err))
			continue
		}
		if len(sorts) > 0 {
			n, stationCount = n+1, stationCount+len(made)
		}
	}
	if n > 0 {
		slog.Info("daily stations made", "day", today.Format(time.DateOnly), "users", n, "stations", stationCount, "duration", time.Since(began).Round(time.Millisecond).String())
	}
	return n, errors.Join(failed...)
}

// takeDay records that the user's stations are made for this day, and returns
// the sorts that were still to be made. listened is whether they get mixes.
func takeDay(ctx context.Context, tx pgx.Tx, userID string, day time.Time, listened bool) ([]string, error) {
	// A user who was deleted since the list was read is no error.
	tag, err := tx.Exec(ctx, `
		INSERT INTO daily_station_runs AS r (user_id, day, listened)
		SELECT id, $2::date, $3 FROM users WHERE id = $1::uuid FOR KEY SHARE
		ON CONFLICT (user_id) DO UPDATE SET day = EXCLUDED.day, listened = EXCLUDED.listened WHERE r.day < EXCLUDED.day
	`, userID, day.Format(time.DateOnly), listened)
	if err != nil {
		return nil, err
	}
	if tag.RowsAffected() > 0 {
		return []string{dailyMix, dailyRediscover}, nil
	}
	if listened { // and had not when the day was taken
		tag, err = tx.Exec(ctx, `
			UPDATE daily_station_runs SET listened = TRUE WHERE user_id = $1::uuid AND day = $2::date AND NOT listened
		`, userID, day.Format(time.DateOnly))
		if err == nil && tag.RowsAffected() > 0 {
			return []string{dailyMix}, nil
		}
	}
	return nil, err
}

// storeDailyStations stores a user's stations of these sorts for the day. One
// that is there already keeps its id, and so its history and hides. Those of
// the sorts that are not made today are no longer listed.
func storeDailyStations(ctx context.Context, tx pgx.Tx, userID string, day, now time.Time, sorts []string, made []dailyStation) error {
	var madeSorts, genres, names, songs []string
	var places []int
	for _, d := range made {
		madeSorts, genres, names, places = append(madeSorts, d.sort), append(genres, d.genre), append(names, d.name), append(places, d.place)
		songs = append(songs, "{"+strings.Join(d.songs, ",")+"}")
	}
	if _, err := tx.Exec(ctx, `
		UPDATE stations s SET daily_active = FALSE
		WHERE s.user_id = $1::uuid AND s.daily_active AND s.daily = ANY($4::text[])
		  AND NOT EXISTS (SELECT 1 FROM unnest($2::text[], $3::text[]) AS v(daily, genre) WHERE v.daily = s.daily AND v.genre = s.daily_genre)
	`, userID, madeSorts, genres, sorts); err != nil {
		return err
	}
	_, err := tx.Exec(ctx, `
		INSERT INTO stations (user_id, name, enhance, daily, daily_genre, daily_on, daily_place, daily_active, daily_songs, updated_at)
		SELECT $1::uuid, v.name, TRUE, v.daily, v.genre, $2::date, v.place, TRUE, v.songs::uuid[], $3
		FROM unnest($4::text[], $5::text[], $6::text[], $7::text[], $8::int[]) AS v(daily, genre, name, songs, place)
		ON CONFLICT (user_id, daily, daily_genre) WHERE daily IS NOT NULL DO UPDATE SET
			name = EXCLUDED.name, daily_on = EXCLUDED.daily_on, daily_place = EXCLUDED.daily_place, daily_active = TRUE,
			daily_songs = EXCLUDED.daily_songs, updated_at = EXCLUDED.updated_at
	`, userID, day.Format(time.DateOnly), now, madeSorts, genres, names, songs, places)
	return err
}

// dailyQueue is Queue for a daily station: its songs in the order they were
// made for the day. Those the user heard or skipped on it since then come
// after the others, the one from longest ago first. So the station goes on
// where it was when it is started again, and goes round after its last song.
// On Rediscover, which is of songs they have not heard, it does not matter what
// they heard them on.
func (s *Service) dailyQueue(ctx context.Context, userID string, st Station) ([]QueueTrack, error) {
	place, songs, err := s.storedSongs(ctx, st.ID)
	if err != nil {
		return nil, err
	}
	items, err := s.readSongs(ctx, `FALSE`, `FALSE`,
		notHidden("$1", "$2")+` AND t.id = ANY($3::uuid[])`, sqlArgs{userID, st.ID, songs})
	if err != nil {
		return nil, err
	}
	if err := attachCredits(ctx, s.pool, items); err != nil {
		return nil, err
	}
	rows, err := s.pool.Query(ctx, `
		SELECT so.song_id::text, MAX(x.at) FROM (
			SELECT track_id, played_at AS at FROM listening_history
			WHERE user_id = $1::uuid AND (station_id = $2::uuid OR $4) AND played_at >= $3
			UNION ALL
			SELECT track_id, started_at FROM listens
			WHERE user_id = $1::uuid AND (from_id = $2::uuid OR $4) AND started_at >= $3
		) x JOIN songs so ON so.track_id = x.track_id GROUP BY 1
	`, userID, st.ID, st.UpdatedAt, st.MadeForYou.Type == madeForYouTypes[dailyRediscover])
	if err != nil {
		return nil, err
	}
	heard := map[string]time.Time{}
	var id string
	var at time.Time
	if _, err := pgx.ForEachRow(rows, []any{&id, &at}, func() error { heard[id] = at; return nil }); err != nil {
		return nil, err
	}
	for i := range items {
		if at, ok := heard[items[i].track.ID]; ok {
			items[i].lastPlayed = &at
		}
	}
	return orderDailyQueue(items, place, s.recentHours, time.Now()), nil
}
