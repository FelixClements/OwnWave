package stations

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// Daily stations (docs/adr/0013): personal stations that OwnWave makes once a
// day from what a user listens to, and that nobody edits. There is one sort so
// far, the daily mix. To clients they are custom stations, marked by
// Station.MadeForYou: a kind of their own would break the installed Android
// apps.
const (
	dailyMix = "mix"

	// dayStartsAt is the hour a new day starts for daily stations, so that they
	// do not change on somebody who listens until late.
	dayStartsAt = 4
	// dailyFor is how long after the last play a user's daily stations are made.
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
var madeForYouTypes = map[string]string{dailyMix: "daily_mix"}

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
	songs             []string
}

// MakeDailyStations makes the daily stations of every user who has none for
// today yet, and returns for how many users it did. It is cheap when there is
// nothing to do, so it can run at any time and as often as wanted.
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
		WHERE NOT EXISTS (SELECT 1 FROM daily_station_runs r WHERE r.user_id = u.id AND r.day >= $1::date)
		  AND (x.listened OR EXISTS (SELECT 1 FROM stations s WHERE s.user_id = u.id AND s.daily_active))
		ORDER BY u.created_at, u.id
	`, today.Format(time.DateOnly), today.Add(-dailyFor))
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
		done := false
		err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) (err error) {
			if done, err = takeDay(ctx, tx, u.id, today); err != nil || !done {
				return err
			}
			if u.active {
				if made, err = dailyMixes(ctx, tx, u.id, today); err != nil {
					return err
				}
			}
			return storeDailyStations(ctx, tx, u.id, today, now, made)
		})
		if ctx.Err() != nil {
			return n, ctx.Err()
		}
		if err != nil {
			failed = append(failed, fmt.Errorf("daily stations of user %s: %w", u.id, err))
			continue
		}
		if done {
			n, stationCount = n+1, stationCount+len(made)
		}
	}
	if n > 0 {
		slog.Info("daily stations made", "day", today.Format(time.DateOnly), "users", n, "stations", stationCount, "duration", time.Since(began).Round(time.Millisecond).String())
	}
	return n, errors.Join(failed...)
}

// takeDay records that the user's stations are made for this day, and reports
// whether that was still to be done.
func takeDay(ctx context.Context, tx pgx.Tx, userID string, day time.Time) (bool, error) {
	// A user who was deleted since the list was read is no error.
	tag, err := tx.Exec(ctx, `
		INSERT INTO daily_station_runs AS r (user_id, day)
		SELECT id, $2::date FROM users WHERE id = $1::uuid FOR KEY SHARE
		ON CONFLICT (user_id) DO UPDATE SET day = EXCLUDED.day WHERE r.day < EXCLUDED.day
	`, userID, day.Format(time.DateOnly))
	return tag.RowsAffected() > 0, err
}

// storeDailyStations stores a user's stations for the day. One that is there
// already keeps its id, and so its history and hides. Those that are not made
// today are no longer listed.
func storeDailyStations(ctx context.Context, tx pgx.Tx, userID string, day, now time.Time, made []dailyStation) error {
	var sorts, genres, names, songs []string
	for _, d := range made {
		sorts, genres, names = append(sorts, d.sort), append(genres, d.genre), append(names, d.name)
		songs = append(songs, "{"+strings.Join(d.songs, ",")+"}")
	}
	if _, err := tx.Exec(ctx, `
		UPDATE stations s SET daily_active = FALSE
		WHERE s.user_id = $1::uuid AND s.daily_active
		  AND NOT EXISTS (SELECT 1 FROM unnest($2::text[], $3::text[]) AS v(daily, genre) WHERE v.daily = s.daily AND v.genre = s.daily_genre)
	`, userID, sorts, genres); err != nil {
		return err
	}
	_, err := tx.Exec(ctx, `
		INSERT INTO stations (user_id, name, enhance, daily, daily_genre, daily_on, daily_place, daily_active, daily_songs, updated_at)
		SELECT $1::uuid, v.name, TRUE, v.daily, v.genre, $2::date, v.place, TRUE, v.songs::uuid[], $3
		FROM unnest($4::text[], $5::text[], $6::text[], $7::text[]) WITH ORDINALITY AS v(daily, genre, name, songs, place)
		ON CONFLICT (user_id, daily, daily_genre) WHERE daily IS NOT NULL DO UPDATE SET
			name = EXCLUDED.name, daily_on = EXCLUDED.daily_on, daily_place = EXCLUDED.daily_place, daily_active = TRUE,
			daily_songs = EXCLUDED.daily_songs, updated_at = EXCLUDED.updated_at
	`, userID, day.Format(time.DateOnly), now, sorts, genres, names, songs)
	return err
}

// dailyQueue is Queue for a daily station: its songs in the order they were
// made for the day. Those the user heard or skipped on it since then come
// after the others, the one from longest ago first. So the station goes on
// where it was when it is started again, and goes round after its last song.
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
			WHERE user_id = $1::uuid AND station_id = $2::uuid AND played_at >= $3
			UNION ALL
			SELECT track_id, started_at FROM listens
			WHERE user_id = $1::uuid AND from_id = $2::uuid AND started_at >= $3
		) x JOIN songs so ON so.track_id = x.track_id GROUP BY 1
	`, userID, st.ID, st.UpdatedAt)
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
