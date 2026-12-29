//go:build integration

package main

import (
	"fmt"
	"net/http"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/testutil/testdb"
	"ownwave/api/internal/testutil/testffmpeg"
)

const day = 24 * time.Hour

// makeDaily is the pipeline step alone at this time, for the reason
// syncSongStations gives. It returns for how many users it made stations.
func (f *stationsFixture) makeDaily(at time.Time) int {
	f.t.Helper()
	n, err := f.h.stations.MakeDailyStations(f.ctx, at)
	require.NoError(f.t, err)
	return n
}

// songsOf adds n songs of a genre by one artist each.
func (f *stationsFixture) songsOf(genre, prefix string, n int) []string {
	f.t.Helper()
	ids := f.songs(prefix, "", n)
	for _, id := range ids {
		f.genre(id, genre)
	}
	return ids
}

// like records likes from this many days ago.
func (s *session) like(daysAgo int, songs ...string) {
	s.f.t.Helper()
	s.f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback, created_at)
		SELECT $1::uuid, unnest($2::uuid[]), 'like', NOW() - make_interval(days => $3)`, s.user.ID, songs, daysAgo)
}

// hears records a play of the song as a client reports it: a listen and, once
// the song has played for 30 seconds, a row of the history.
func (s *session) hears(song, station string, start time.Time, seconds float64, end string) {
	s.f.t.Helper()
	from := "library"
	if station != "" {
		from = "station"
	}
	s.f.exec(`INSERT INTO listens (id, user_id, track_id, started_at, seconds_heard, end_reason, from_type, from_id)
		VALUES ($1::uuid, $2::uuid, $3::uuid, $4, $5, $6, $7, NULLIF($8, '')::uuid)`,
		uuid.NewString(), s.user.ID, song, start, seconds, end, from, station)
	if seconds >= 30 {
		s.f.exec(`INSERT INTO listening_history (user_id, track_id, station_id, played_at)
			VALUES ($1::uuid, $2::uuid, NULLIF($3, '')::uuid, $4)`, s.user.ID, song, station, start.Add(30*time.Second))
	}
}

func (s *session) finishes(song, station string, start time.Time) {
	s.f.t.Helper()
	s.hears(song, station, start, 200, "finished")
}

// listener is a user who listened yesterday, to a song of no genre.
func (f *stationsFixture) listener(name string) *session {
	f.t.Helper()
	s := f.signIn(name, false)
	s.finishes(f.song("heard by "+name, "Heard by "+name, "Artist of "+name, "", 0), "", time.Now().Add(-day))
	return s
}

func (s *session) list() []map[string]any {
	s.f.t.Helper()
	out := []map[string]any{}
	for _, st := range s.do(http.StatusOK, http.MethodGet, "/api/stations", nil)["stations"].([]any) {
		out = append(out, st.(map[string]any))
	}
	return out
}

// mixes are the daily mixes the user is shown, by genre.
func (s *session) mixes() map[string]string {
	s.f.t.Helper()
	out := map[string]string{}
	for _, st := range s.list() {
		if mark, ok := st["made_for_you"].(fields); ok && mark["type"] == "daily_mix" {
			out[st["genres"].([]any)[0].(string)] = st["id"].(string)
		}
	}
	return out
}

// stored are the songs of a daily station as they were made.
func (f *stationsFixture) stored(station string) []string {
	f.t.Helper()
	var songs []string
	require.NoError(f.t, f.pool.QueryRow(f.ctx, `SELECT daily_songs::text[] FROM stations WHERE id = $1::uuid`, station).Scan(&songs))
	return songs
}

func shared(a, b []string) (n int) {
	for _, id := range a {
		if slices.Contains(b, id) {
			n++
		}
	}
	return n
}

// Somebody who never listened has no mix, and nothing about that is an error.
func TestNoDailyMixForANewUser(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("new", false)
	near := f.songsOf("techno", "techno", 30)
	require.Zero(t, f.makeDaily(time.Now()))
	require.Empty(t, s.list())
	for _, path := range []string{"/api/browse?node=root", "/api/browse?node=stations", "/api/browse?node=recent", "/api/browse?node=genres", "/api/search/stations?q=daily+mix"} {
		require.NotContains(t, s.send(http.MethodGet, path, "").Body.String(), "daily mix\"", path)
		s.do(http.StatusOK, http.MethodGet, path, nil)
	}

	// Nor has somebody who only began: one play, one like, only skips.
	s.finishes(near[0], "", time.Now().Add(-time.Hour))
	s.like(0, near[1])
	for _, id := range near[2:] {
		s.hears(id, "", time.Now().Add(-time.Hour), 3, "next")
	}
	require.Equal(t, 1, f.makeDaily(time.Now()))
	require.Empty(t, s.list())
	require.Zero(t, f.makeDaily(time.Now()), "having too little to make one is no reason to try all day")
}

// One genre with enough songs gives one mix, which clients that do not know
// daily mixes take for a custom station.
func TestDailyMixOfOneGenre(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	liked, fresh := f.songsOf("techno", "liked", 60), f.songsOf("techno", "new", 40)
	s.like(1, liked...)
	for i, id := range liked {
		f.neighbours(id, fresh[i%40], fresh[(i+1)%40], fresh[(i+2)%40])
	}
	// Fourteen songs of another genre are not enough.
	s.like(1, f.songsOf("house", "house", 14)...)
	f.syncArtists()
	require.Equal(t, 1, f.makeDaily(time.Now()))

	list := s.list()
	require.Len(t, list, 1)
	id := list[0]["id"].(string)
	st := s.station(id)
	delete(st, "updated_at")
	today := time.Now().UTC().Add(-4 * time.Hour).Format(time.DateOnly)
	require.Equal(t, fields{
		"id": id, "name": "Techno daily mix", "shared": false, "kind": "custom", "all_playlists": false,
		"playlist_ids": []any{}, "genres": []any{"techno"}, "main_genres": []any{}, "enhance": true, "track_count": 50.0,
		"made_for_you": fields{"type": "daily_mix", "date": today},
	}, st)

	songs := s.queue(id)
	ids := idsOf(songs)
	require.Equal(t, f.stored(id), ids)
	require.Equal(t, 30, shared(ids, liked))
	require.Equal(t, 20, shared(ids, fresh))
	requireGap(t, songs, 3)
	// The new ones are spread over the mix, and it starts with one they like.
	require.Contains(t, liked, ids[0])
	for i := 0; i+5 <= len(ids); i += 5 {
		require.Equal(t, 2, shared(ids[i:i+5], fresh), i)
	}
}

func TestAtMostSixDailyMixes(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	genres := []string{"ambient", "blues", "house", "jazz", "pop", "rock", "techno", "trance"}
	for i, genre := range genres {
		s.like(1, f.songsOf(genre, genre, 15+i)...)
	}
	f.syncArtists()
	f.makeDaily(time.Now())

	// Those they like most, that one first.
	list := s.list()
	require.Len(t, list, 6)
	for i, st := range list {
		require.Equal(t, []any{genres[7-i]}, st["genres"], i)
		require.EqualValues(t, (2*(22-i)+2)/3, st["track_count"], "without new songs it has two in three of the liked ones")
	}
}

// A song is on a mix for what the user thinks of it, by both records of what
// they played and through every copy.
func TestWhatADailyMixTakesForLiked(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	now := time.Now()
	// All liked ones are on a mix that has room for them: 30 of 45.
	base := f.songsOf("techno", "base", 14)
	s.like(1, base...)
	add := func(name string) string { return f.songsOf("techno", name, 1)[0] }

	finished, skipped, often, late := add("finished"), add("skipped"), add("often"), add("late")
	s.finishes(finished, "", now.Add(-2*day))
	// A skip outweighs a play, also one on the same day.
	s.finishes(skipped, "", now.Add(-2*day))
	s.hears(skipped, "", now.Add(-day), 5, "next")
	s.finishes(often, "", now.Add(-3*day))
	s.finishes(often, "", now.Add(-2*day))
	s.hears(often, "", now.Add(-day), 5, "next")
	s.finishes(late, "", now.Add(-95*day)) // worth less than half
	for _, end := range []string{"previous", "replaced", "stopped"} {
		// None of these says that the song is not liked, nor that it is.
		id := add("ended " + end)
		s.hears(id, "", now.Add(-2*day), 5, end)
		s.finishes(id, "", now.Add(-day))
		base = append(base, id)
		s.hears(add("only "+end), "", now.Add(-day), 60, end)
	}

	// One play is in both records. Were it two, the skip would not outweigh it.
	once := add("once")
	s.finishes(once, "", now.Add(-4*day))
	s.finishes(base[0], "", now.Add(-4*day+200*time.Second))
	s.hears(once, "", now.Add(-day), 5, "next")

	// The other copy was finished, and its file is gone meanwhile.
	copied, worse := add("copied"), f.song("copied.mp3", "copied-0", "Artist of copied-0", "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worse, copied)
	s.finishes(worse, "", now.Add(-day))
	banned, worseBanned := add("banned"), f.song("banned.mp3", "banned-0", "Artist of banned-0", "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worseBanned, banned)
	s.like(1, banned)
	s.ban(worseBanned)

	// From before there were listens: the next play tells how a song ended.
	old, left := add("old"), add("old-left")
	at := now.Add(-10 * day)
	for _, play := range []struct {
		song  string
		after time.Duration
	}{{old, 200 * time.Second}, {left, 60 * time.Second}, {base[0], 0}} {
		f.exec(`INSERT INTO listening_history (user_id, track_id, played_at) VALUES ($1::uuid, $2::uuid, $3)`, s.user.ID, play.song, at)
		at = at.Add(play.after)
	}
	unsure := f.song("unsure", "Unsure", "Unsure", "", 0)
	s.like(1, unsure)
	f.syncArtists()

	// Over a few days every song has its turn.
	seen := map[string]bool{}
	for i := range 6 {
		f.makeDaily(now.Add(time.Duration(i) * day))
		for _, id := range f.stored(s.mixes()["techno"]) {
			seen[id] = true
		}
	}
	got := []string{}
	for id := range seen {
		got = append(got, f.one(`SELECT title FROM tracks WHERE id = $1::uuid`, id))
	}
	want := []string{}
	for _, id := range append(slices.Clone(base), finished, often, copied, old) {
		want = append(want, f.one(`SELECT title FROM tracks WHERE id = $1::uuid`, id))
	}
	require.Equal(t, sortedIDs(want...), sortedIDs(got...))
}

// New songs are like the liked ones, of the same genre, and not known: not
// heard through any copy or from anywhere, however short, and no other edit.
func TestNewSongsOfADailyMix(t *testing.T) {
	f := newStationsFixture(t)
	now := time.Now()
	liked := f.songsOf("techno", "liked", 30)
	f.refresh() // makes the genre's station
	s := f.listener("listener")
	s.like(1, liked...)
	good := f.songsOf("techno", "good", 6)
	further := f.songsOf("techno", "further", 1)
	add := func(name string) string { return f.songsOf("techno", name, 1)[0] }

	heard, begun, oldHeard, banned, hidden, copied := add("heard"), add("begun"), add("old-heard"), add("banned"), add("hidden"), add("copied")
	s.hears(heard, "", now.Add(-200*day), 200, "replaced")
	s.hears(begun, "", now.Add(-day), 1, "stopped")
	f.exec(`INSERT INTO listening_history (user_id, track_id, played_at) VALUES ($1::uuid, $2::uuid, NOW() - INTERVAL '400 days')`, s.user.ID, oldHeard)
	s.ban(banned)
	worse := f.song("copied.mp3", "copied-0", "Artist of copied-0", "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worse, copied)
	s.hears(worse, "", now.Add(-day), 60, "next")
	house := f.songsOf("house", "house", 1)[0]
	unsure := f.song("unsure", "Unsure", "Unsure", "", 0)
	edit := f.song("edit", "liked-3 (Extended Mix)", "Artist of liked-3", "", 0)
	editHeard := f.song("edit-heard", "heard-0 (Extended Mix)", "Artist of heard-0", "", 0)
	twice := []string{f.song("twice", "Twice", "Twice", "", 0), f.song("twice-long", "Twice (Extended Mix)", "Twice", "", 0)}
	for _, id := range append(twice, edit, editHeard) {
		f.genre(id, "techno")
	}
	// What the user hid on the genre's station does not belong on its mix.
	f.exec(`INSERT INTO station_hidden_tracks (user_id, station_id, track_id)
		SELECT $1::uuid, id, $2::uuid FROM stations WHERE auto_genre = 'techno'`, s.user.ID, hidden)
	require.Equal(t, "1", f.one(`SELECT COUNT(*)::text FROM station_hidden_tracks`))

	all := slices.Concat([]string{heard, begun, oldHeard, banned, hidden, copied, house, unsure, edit, editHeard}, twice, good)
	for _, id := range liked {
		f.neighbours(id, all...)
	}
	f.neighbours(good[0], further...)
	f.syncArtists()
	f.makeDaily(now)

	songs := f.stored(s.mixes()["techno"])
	got := slices.DeleteFunc(slices.Clone(songs), func(id string) bool { return slices.Contains(liked, id) })
	require.Equal(t, sortedIDs(append(append(slices.Clone(good), further...), twice[0])...), sortedIDs(got...))
	// There are few of them, so more that the user likes take their place, but
	// a third of those stays for the next day.
	require.Equal(t, 20, len(songs)-len(got))
}

// Joint credits count for each of their artists, no artist has more than five
// songs, and a mix that would be too short is not made.
func TestArtistsOfADailyMix(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	add := func(genre, prefix, credit string, n int) (ids []string) {
		for _, id := range f.songs(prefix, credit, n) {
			f.genre(id, genre)
			ids = append(ids, id)
		}
		return ids
	}
	s.like(1, add("techno", "solo", "Virtua", 20)...)
	s.like(1, add("techno", "joint", "Virtua; Akraa", 10)...)
	s.like(1, add("techno", "akraa", "Akraa", 10)...)
	s.like(1, add("techno", "others", "", 20)...)
	// Twenty songs by three artists: at most every fourth can be by each.
	for _, by := range []string{"A", "B", "C"} {
		s.like(1, add("house", by, by, 7)...)
	}
	f.syncArtists()
	f.makeDaily(time.Now())

	mixes := s.mixes()
	require.Len(t, mixes, 1, "three artists do not make a mix")
	songs := s.queue(mixes["techno"])
	requireGap(t, songs, 3)
	by := map[string]int{}
	for _, song := range songs {
		for _, a := range song["artists"].([]any) {
			by[a.(map[string]any)["name"].(string)]++
		}
	}
	require.LessOrEqual(t, by["Virtua"], 5)
	require.LessOrEqual(t, by["Akraa"], 5)
	require.Greater(t, len(songs), 20)
}

// The same day gives the same mixes, whoever asks and however often. The next
// day gives others.
func TestDailyMixesChangeOnceADay(t *testing.T) {
	f := newStationsFixture(t)
	s, idle := f.listener("listener"), f.signIn("idle", false)
	liked, fresh := f.songsOf("techno", "liked", 90), f.songsOf("techno", "new", 60)
	s.like(1, liked...)
	for i, id := range liked {
		f.neighbours(id, fresh[i%60], fresh[(i+7)%60], fresh[(i+20)%60])
	}
	other := f.songsOf("house", "house", 20)
	s.like(1, other...)
	f.syncArtists()

	morning := time.Date(2030, 5, 10, 4, 0, 0, 0, time.UTC)
	f.exec(`UPDATE listens SET started_at = $1`, morning.Add(-time.Hour))
	f.exec(`UPDATE track_feedback SET created_at = $1`, morning.Add(-day)) // not songs to rediscover
	require.Equal(t, 1, f.makeDaily(morning), "nobody makes mixes for a user who does not listen")
	require.Empty(t, idle.list())
	first := s.mixes()
	require.Len(t, first, 2)
	songs, updated := f.stored(first["techno"]), f.one(`SELECT string_agg(updated_at::text, ' ' ORDER BY id) FROM stations`)

	// Not even when there is more to go by meanwhile.
	s.ban(songs[1])
	s.like(0, f.songsOf("house", "more-house", 20)...)
	for _, later := range []time.Duration{0, time.Minute, 10 * time.Hour, 24*time.Hour - time.Second} {
		require.Zero(t, f.makeDaily(morning.Add(later)))
	}
	require.Equal(t, songs, f.stored(first["techno"]))
	require.Equal(t, updated, f.one(`SELECT string_agg(updated_at::text, ' ' ORDER BY id) FROM stations`))
	require.Equal(t, "2", f.one(`SELECT COUNT(*)::text FROM stations WHERE daily IS NOT NULL`))
	f.exec(`DELETE FROM track_feedback WHERE feedback = 'ban'`)

	// Made again from the same, they are the same.
	f.exec(`DELETE FROM stations WHERE daily IS NOT NULL`)
	f.exec(`DELETE FROM daily_station_runs`)
	require.Equal(t, 1, f.makeDaily(morning.Add(9*time.Hour)))
	first = s.mixes()
	require.Equal(t, songs, f.stored(first["techno"]))

	// The next day they keep their ids, and none of the songs comes back
	// before the others had a turn.
	require.Equal(t, 1, f.makeDaily(morning.Add(day)))
	require.Equal(t, first, s.mixes())
	next := f.stored(first["techno"])
	require.Len(t, next, 50)
	require.Zero(t, shared(songs, next))
	require.Equal(t, "2030-05-11", s.station(first["techno"])["made_for_you"].(fields)["date"])

	// A clock that goes back changes nothing.
	require.Zero(t, f.makeDaily(morning))
	require.Equal(t, next, f.stored(first["techno"]))
}

// Many runs at once, as of two servers during an update, with everything else
// that goes on meanwhile.
func TestDailyMixesAtOnce(t *testing.T) {
	f := newStationsFixture(t)
	var users []*session
	songs := f.songsOf("techno", "liked", 30)
	for i := range 4 {
		s := f.listener(fmt.Sprint("listener", i))
		s.like(1, songs...)
		users = append(users, s)
	}
	f.syncArtists()
	now := time.Now()
	made := make([]int, 8)
	var wg sync.WaitGroup
	for i := range made {
		wg.Go(func() {
			n, err := f.h.stations.MakeDailyStations(f.ctx, now)
			if err != nil {
				t.Error(err)
			}
			made[i] = n
		})
	}
	wg.Go(func() { f.syncSongStations() })
	wg.Go(func() { _, _ = f.h.pipeline.Run(f.ctx, "test", false) })
	for i, s := range users {
		wg.Go(func() { _ = f.h.listening.Record(f.ctx, s.user.ID, songs[i], "") })
		wg.Go(func() { s.send(http.MethodPost, "/api/tracks/"+songs[i]+"/feedback", `{"feedback":"ban"}`) })
		wg.Go(func() { s.send(http.MethodGet, "/api/stations", "") })
	}
	wg.Go(func() { f.song("scanned", "Scanned", "Scanned", "", 0) })
	wg.Wait()
	total := 0
	for _, n := range made {
		total += n
	}
	require.Equal(t, 4, total, "each user's were made once")
	require.Equal(t, "4", f.one(`SELECT COUNT(*)::text FROM stations WHERE daily IS NOT NULL`))
	for _, s := range users {
		require.Len(t, s.mixes(), 1)
	}
}

// While a run is at work on a user, plays, feedback, scans and lists do not
// wait for it. The run waits for another run only.
func TestDailyMixesHoldNothingUp(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	songs := f.songsOf("techno", "liked", 30)
	s.like(1, songs...)
	f.syncArtists()
	now := time.Now()
	require.Equal(t, 1, f.makeDaily(now.Add(-day)))
	id := s.mixes()["techno"]

	// Another server is in the middle of it.
	tx, err := f.pool.Begin(f.ctx)
	require.NoError(t, err)
	defer tx.Rollback(f.ctx)
	_, err = tx.Exec(f.ctx, `INSERT INTO daily_station_runs SELECT id, $2::date FROM users WHERE id = $1::uuid FOR KEY SHARE
		ON CONFLICT (user_id) DO UPDATE SET day = EXCLUDED.day`, s.user.ID, now.AddDate(0, 0, 1).Format(time.DateOnly))
	require.NoError(t, err)
	_, err = tx.Exec(f.ctx, `UPDATE stations SET daily_songs = daily_songs[2:] WHERE daily IS NOT NULL`)
	require.NoError(t, err)

	done := make(chan int)
	go func() { n, _ := f.h.stations.MakeDailyStations(f.ctx, now); done <- n }()
	f.exec(`SET lock_timeout = '2s'`)
	s.do(http.StatusNoContent, http.MethodPost, "/api/tracks/"+songs[0]+"/feedback", fields{"feedback": "ban"})
	s.do(http.StatusNoContent, http.MethodPost, "/api/tracks/"+songs[1]+"/played", fields{"station_id": id})
	s.hide(id, songs[2])
	require.Len(t, s.mixes(), 1)
	f.exec(`UPDATE tracks SET title = 'Scanned' WHERE id = $1::uuid`, songs[3])
	f.song("scanned", "Scanned", "Scanned", "", 0)
	select {
	case <-done:
		t.Fatal("the second run did not wait")
	case <-time.After(200 * time.Millisecond):
	}
	require.NoError(t, tx.Commit(f.ctx))
	require.Zero(t, <-done, "the other one made them")
}

// One user's failure is told, does not stop the others and is tried again.
func TestDailyMixesOfOneUserFail(t *testing.T) {
	f := newStationsFixture(t)
	songs := f.songsOf("techno", "liked", 30)
	var users []*session
	for _, name := range []string{"first", "broken", "last"} {
		s := f.listener(name)
		s.like(1, songs...)
		users = append(users, s)
	}
	f.syncArtists()
	f.exec(`ALTER TABLE stations ADD CONSTRAINT broken CHECK (user_id IS DISTINCT FROM '` + users[1].user.ID + `')`)
	n, err := f.h.stations.MakeDailyStations(f.ctx, time.Now())
	require.Equal(t, 2, n)
	require.ErrorContains(t, err, users[1].user.ID)
	require.Len(t, users[0].mixes(), 1)
	require.Empty(t, users[1].mixes())
	require.Len(t, users[2].mixes(), 1)

	f.exec(`ALTER TABLE stations DROP CONSTRAINT broken`)
	require.Equal(t, 1, f.makeDaily(time.Now()))
	require.Len(t, users[1].mixes(), 1)
}

// The mixes go by who made them, and nobody finds another's, not even an admin.
func TestDailyMixesArePrivate(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob, admin := f.listener("alice"), f.listener("bob"), f.signIn("admin", true)
	alices, bobs := f.songsOf("techno", "alice", 30), f.songsOf("techno", "bob", 30)
	alice.like(1, alices...)
	bob.like(1, bobs...)
	f.syncArtists()
	require.Equal(t, 2, f.makeDaily(time.Now()))
	a, b := alice.mixes()["techno"], bob.mixes()["techno"]
	require.NotEqual(t, a, b)
	require.Equal(t, 20, shared(f.stored(a), alices))
	require.Equal(t, 20, shared(f.stored(b), bobs))

	for _, s := range []*session{bob, admin} {
		path := "/api/stations/" + a
		for _, what := range []string{"", "/queue", "/cover", "/hidden-tracks"} {
			s.do(http.StatusNotFound, http.MethodGet, path+what, nil)
		}
		s.do(http.StatusNotFound, http.MethodPut, path, fields{"name": "Mine"})
		s.do(http.StatusNotFound, http.MethodDelete, path, nil)
		for _, path := range []string{"/api/stations", "/api/browse?node=root", "/api/browse?node=stations", "/api/browse?node=recent", "/api/browse?node=genres",
			"/api/browse?node=genre:techno", "/api/search/stations?q=techno+daily+mix", "/api/search/stations?q=alice", "/api/search?q=techno"} {
			rec := s.send(http.MethodGet, path, "")
			require.Equal(t, http.StatusOK, rec.Code, path)
			require.NotContains(t, rec.Body.String(), a, path)
		}
	}
	for _, path := range []string{"/api/admin/stations", "/api/admin/genre-stations"} {
		rec := admin.send(http.MethodGet, path, "")
		require.Equal(t, http.StatusOK, rec.Code, path)
		require.NotContains(t, rec.Body.String(), a, path)
		require.NotContains(t, rec.Body.String(), "daily mix", path)
	}
}

// Nobody can change or delete one, and what the installed apps show says why.
func TestDailyMixCannotBeChanged(t *testing.T) {
	const text = "OwnWave makes this station for you every day, so it cannot be changed or deleted."
	f := newStationsFixture(t)
	s := f.listener("listener")
	f.exec(`UPDATE users SET is_admin = TRUE`) // not even an admin
	s.like(1, f.songsOf("techno", "liked", 30)...)
	f.syncArtists()
	f.makeDaily(time.Now())
	id := s.mixes()["techno"]
	before := s.station(id)
	path := "/api/stations/" + id
	for _, body := range []string{`{"name":"Mine","enhance":true}`, `{"name":"Techno daily mix","enhance":false}`, `{"name":"Mine","all_playlists":true,"shared":true}`} {
		require.Equal(t, text, s.refused(http.StatusConflict, http.MethodPut, path, body))
	}
	require.Equal(t, text, s.refused(http.StatusConflict, http.MethodDelete, path, ""))
	require.Equal(t, before, s.station(id))
}

// A song the user bans or hides is off the mix at once, whichever copy they
// did it on, and one whose file is gone too. The rest plays on as before.
func TestDailyMixDuringTheDay(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	songs := f.songsOf("techno", "liked", 45)
	s.like(1, songs...)
	f.syncArtists()
	now := time.Now()
	f.makeDaily(now)
	id := s.mixes()["techno"]
	mix := idsOf(s.queue(id))
	require.Len(t, mix, 30)

	worse := f.song("copy.mp3", "Copy", "Copy", "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worse, mix[3])
	s.ban(worse)
	s.hide(id, mix[7])
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, mix[11])
	// Two songs turn out to be one.
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, mix[20], mix[15])
	left := slices.DeleteFunc(slices.Clone(mix), func(id string) bool { return slices.Contains([]string{mix[3], mix[7], mix[11], mix[20]}, id) })
	require.Equal(t, left, idsOf(s.queue(id)))
	require.EqualValues(t, 26, s.station(id)["track_count"])

	// It is off the later mixes too.
	for i := range 4 {
		f.makeDaily(now.Add(time.Duration(i+1) * day))
		require.NotContains(t, f.stored(id), mix[3])
		require.NotContains(t, f.stored(id), mix[7])
	}

	// With everything banned there is nothing to play, which is no error.
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) SELECT $1::uuid, id, 'ban' FROM tracks ON CONFLICT DO NOTHING`, s.user.ID)
	require.Empty(t, s.queue(id))
	require.EqualValues(t, 0, s.station(id)["track_count"])
}

// Started again that day, a mix goes on where it was. After its last song it
// goes round, and it changes to the next day's songs while it plays.
func TestDailyMixPlays(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	songs := f.songsOf("techno", "liked", 45)
	s.like(1, songs...)
	f.syncArtists()
	now := time.Now()
	f.makeDaily(now.Add(-6 * time.Hour))
	id := s.mixes()["techno"]
	mix := idsOf(s.queue(id))
	require.Len(t, mix, 30)

	// Played elsewhere, a song stays where it is; so it does when the mix of
	// the day before had it.
	s.finishes(mix[4], "", now.Add(-5*time.Hour))
	s.finishes(mix[5], id, now.Add(-7*time.Hour))
	require.Equal(t, mix, idsOf(s.queue(id)))

	at := now.Add(-4 * time.Hour)
	for i, song := range mix[:10] {
		if i%4 == 3 {
			s.hears(song, id, at, 4, "next") // skipped songs do not come back at once either
		} else {
			s.finishes(song, id, at)
		}
		at = at.Add(4 * time.Minute)
	}
	require.Equal(t, slices.Concat(mix[10:], mix[:10]), idsOf(s.queue(id)))
	for _, song := range mix[10:] {
		s.finishes(song, id, at)
		at = at.Add(4 * time.Minute)
	}
	require.Equal(t, mix, idsOf(s.queue(id)), "round again")

	// The mix is renewed while it plays. The player asks for more under the
	// same id and gets the new songs, from the first.
	f.makeDaily(now.Add(day))
	next := idsOf(s.queue(id))
	require.Equal(t, f.stored(id), next)
	require.NotEqual(t, mix, next)
}

// A whole day at the player, which plays every song once before one comes back.
func TestDailyMixInAPlayer(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	s.like(1, f.songsOf("techno", "liked", 45)...)
	f.syncArtists()
	f.makeDaily(time.Now().Add(-time.Hour))
	id := s.mixes()["techno"]
	f.exec(`UPDATE stations SET updated_at = NOW() - INTERVAL '20 hours' WHERE id = $1::uuid`, id)
	p := start(s, id)
	played := []string{}
	for range 95 {
		played = append(played, p.play(false))
	}
	for i := range played[:65] {
		require.NotContains(t, played[i+1:i+25], played[i], i)
	}
	require.Equal(t, f.stored(id), played[:30])
}

// A genre that no longer has enough loses its mix, keeps it when it is only a
// little short, and gets the same one back. A client that still has the id
// plays the last songs.
func TestDailyMixComesAndGoes(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	songs := f.songsOf("techno", "liked", 15)
	s.like(1, songs...)
	f.syncArtists()
	now := time.Now()
	f.makeDaily(now)
	id := s.mixes()["techno"]
	require.NotEmpty(t, id)
	s.playOn(id, songs[0], 5)

	unlike := func(ids ...string) {
		f.exec(`DELETE FROM track_feedback WHERE track_id = ANY($1::uuid[])`, ids)
	}
	unlike(songs[:3]...)
	f.makeDaily(now.Add(day))
	require.Equal(t, id, s.mixes()["techno"], "12 are enough to keep it")
	last := f.stored(id)

	unlike(songs[3])
	f.makeDaily(now.Add(2 * day))
	require.Empty(t, s.list())
	for _, path := range []string{"/api/browse?node=stations", "/api/browse?node=recent", "/api/search/stations?q=techno+daily+mix"} {
		require.NotContains(t, s.send(http.MethodGet, path, "").Body.String(), id, path)
	}
	require.Equal(t, sortedIDs(last...), sortedIDs(idsOf(s.queue(id))...))
	require.Equal(t, "Techno daily mix", s.do(http.StatusOK, http.MethodGet, "/api/stations/"+id, nil)["name"])

	s.like(0, songs[0], songs[1])
	f.makeDaily(now.Add(3 * day))
	require.Empty(t, s.list(), "a new one needs 15")
	s.like(0, songs[2], songs[3])
	f.makeDaily(now.Add(4 * day))
	require.Equal(t, id, s.mixes()["techno"])
}

// Users who have not listened for 30 days have no mixes, until they are back.
func TestDailyMixesOfAUserWhoStopped(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener") // yesterday
	songs := f.songsOf("techno", "liked", 40)
	s.like(1, songs...)
	f.syncArtists()
	now := time.Now()
	f.makeDaily(now.Add(27 * day))
	id := s.mixes()["techno"]
	require.NotEmpty(t, id)
	require.Equal(t, 1, f.makeDaily(now.Add(31*day)))
	require.Empty(t, s.list())
	require.NotEmpty(t, s.queue(id))
	require.Zero(t, f.makeDaily(now.Add(32*day)), "there is nothing left to do for them")

	// Back again, by either record of a play. That day they get mixes too.
	s.hears(songs[0], "", now.Add(33*day), 3, "next")
	require.Equal(t, 1, f.makeDaily(now.Add(33*day+time.Hour)))
	require.Equal(t, id, s.mixes()["techno"])
}

// A mix plays what the user likes. That must not make those songs more liked
// each day, so that the rest never has a turn.
func TestDailyMixesDoNotNarrow(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	now := time.Now().Add(-40 * day)
	songs := f.songsOf("techno", "liked", 90)
	for _, id := range songs {
		s.finishes(id, "", now.Add(-day))
	}
	f.syncArtists()
	turns := map[string]int{}
	for i := range 24 {
		at := now.Add(time.Duration(i) * day)
		f.makeDaily(at)
		id := s.mixes()["techno"]
		mix := f.stored(id)
		for j, song := range mix {
			turns[song]++
			s.finishes(song, id, at.Add(time.Duration(j*4)*time.Minute))
		}
	}
	require.Len(t, turns, 90, "every song had a turn")
	for song, n := range turns {
		require.InDelta(t, 50*24/90., n, 4, song)
	}
}

// No song is on two mixes of a day, nor two edits of one.
func TestNoSongOnTwoDailyMixes(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	for _, genre := range []string{"techno", "house"} {
		liked := f.songsOf(genre, genre, 15)
		s.like(1, liked...)
		edits := []string{f.song(genre+"-edit", "Same Song ("+genre+" Remix)", "Same", "", 0), f.song(genre+"-same", "Other Song", "Same", "", 0)}
		for _, id := range edits {
			f.genre(id, genre)
		}
		s.like(1, edits[1])
		for _, id := range liked {
			f.neighbours(id, edits[0])
		}
	}
	f.syncArtists()
	for i := range 5 {
		f.makeDaily(time.Now().Add(time.Duration(i) * day))
		mixes := s.mixes()
		require.Len(t, mixes, 2)
		titles := map[string]int{}
		for _, id := range mixes {
			for _, song := range f.stored(id) {
				title, _, _ := strings.Cut(f.one(`SELECT title FROM tracks WHERE id = $1::uuid`, song), " (")
				titles[title]++
			}
		}
		for title, n := range titles {
			if title != "Same Song" { // remixes are songs of their own
				require.Equal(t, 1, n, title)
			}
		}
	}
}

// The mixes come after the user's own stations, are not among the genre's, and
// a word they share with a station finds the station first.
func TestWhereDailyMixesAreListed(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	list := f.playlist("list", 3, "techno")
	songs := f.songsOf("techno", "liked", 30)
	s.like(1, songs...)
	f.syncArtists()
	f.refresh()
	own := s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": "Zzz techno", "playlist_ids": []string{list}})["id"].(string)
	f.makeDaily(time.Now())
	id := s.mixes()["techno"]

	names := []string{}
	for _, st := range s.list() {
		names = append(names, st["name"].(string))
	}
	require.Equal(t, []string{"Techno", "Zzz techno", "Techno daily mix"}, names)
	hits := func(q string) (names []string) {
		for _, hit := range s.do(http.StatusOK, http.MethodGet, "/api/search/stations?q="+q, nil)["results"].([]any) {
			names = append(names, hit.(map[string]any)["title"].(string))
		}
		return names
	}
	require.Equal(t, []string{"Techno", "Zzz techno", "Techno daily mix"}, hits("techno"))
	for _, q := range []string{"daily+mix", "my+daily+mix", "techno+daily+mix", "Techno+Daily"} {
		require.Equal(t, "Techno daily mix", hits(q)[0], q)
	}
	require.NotContains(t, s.send(http.MethodGet, "/api/browse?node=genre:techno", "").Body.String(), id)
	require.Contains(t, s.send(http.MethodGet, "/api/browse?node=stations", "").Body.String(), id)

	// Playing one, it is among the recent ones, like any station.
	s.playOn(id, songs[0], 1)
	s.playOn(own, songs[0], 5)
	recent := s.send(http.MethodGet, "/api/browse?node=recent", "").Body.String()
	require.Less(t, strings.Index(recent, id), strings.Index(recent, own))
	require.Contains(t, recent, id)
}

// The cover is that of the first song that has one, so it changes with the
// songs. Clients may keep it until then.
func TestDailyMixCover(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	s.like(1, f.songsOf("techno", "liked", 45)...)
	f.exec(`UPDATE tracks SET path = replace(path, ' ', '-')`)
	f.syncArtists()
	_, music := useFakeCovers(f)
	f.makeDaily(time.Now())
	id := s.mixes()["techno"]
	path := "/api/stations/" + id + "/cover"
	require.Equal(t, http.StatusNoContent, s.send(http.MethodGet, path, "").Code)
	third := f.one(`SELECT path FROM tracks WHERE id = $1::uuid`, f.stored(id)[2])
	retag(t, filepath.Join(music, filepath.Base(third)), "cover")
	rec := s.send(http.MethodGet, path, "")
	require.Equal(t, testffmpeg.JPEG, rec.Body.String())
	require.Regexp(t, `^private, max-age=\d+$`, rec.Header().Get("Cache-Control"))

	// Not the mix of today: it can change any moment.
	f.exec(`UPDATE stations SET daily_on = daily_on - 1 WHERE daily IS NOT NULL`)
	require.Equal(t, "private, max-age=60", s.send(http.MethodGet, path, "").Header().Get("Cache-Control"))
}

// Background runs make the mixes, also when a step before that failed. The
// runs that a request starts do not, as they must be quick.
func TestPipelineMakesDailyMixes(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	songs := f.songsOf("techno", "liked", 20)
	for i, id := range songs {
		f.sounds(id, float64(i))
	}
	s.like(1, songs...)
	_, err := f.h.pipeline.Run(f.ctx, "test", false)
	require.NoError(t, err)
	require.Empty(t, s.mixes())
	f.runPipeline()
	require.Len(t, s.mixes(), 1)

	f.exec(`DELETE FROM stations WHERE daily IS NOT NULL`)
	f.exec(`DELETE FROM daily_station_runs`)
	f.exec(`ALTER TABLE track_copies RENAME TO track_copies_gone`)
	f.exec(`CREATE VIEW track_copies AS SELECT * FROM track_copies_gone WHERE track_id = copy_of`)
	f.exec(`CREATE RULE broken AS ON INSERT TO track_copies DO INSTEAD SELECT 1/0`)
	f.exec(`UPDATE tracks SET title = 'Same', artist_id = (SELECT id FROM artists LIMIT 1) WHERE id = ANY($1::uuid[])`, songs[:2])
	_, err = f.h.pipeline.Run(f.ctx, "test", true)
	require.Error(t, err)
	require.Len(t, s.mixes(), 1)
}

func TestDailyMixMigration(t *testing.T) {
	pool, migrateTo := testdb.NewPoolAt(t, 46)
	exec := func(sql string, args ...any) error {
		_, err := pool.Exec(t.Context(), sql, args...)
		return err
	}
	require.NoError(t, exec(`INSERT INTO users (username, password_hash) VALUES ('u', 'x')`))
	require.NoError(t, exec(`INSERT INTO stations (name, user_id) SELECT 'Other', id FROM users`))
	for range 2 {
		migrateTo(47)
		insert := `INSERT INTO stations (name, user_id, daily, daily_genre, daily_on, all_playlists) SELECT 'Mix', id, 'mix', 'techno', '2026-01-01', $1 FROM users`
		require.Error(t, exec(insert, true), "a daily station has no playlists")
		require.NoError(t, exec(insert, false))
		require.Error(t, exec(insert, false), "one of each for a user")
		require.Error(t, exec(`INSERT INTO stations (name, daily, daily_on) VALUES ('Mix', 'mix', '2026-01-01')`), "it is personal")
		require.NoError(t, exec(`INSERT INTO daily_station_runs SELECT id, '2026-01-01' FROM users`))
		migrateTo(46)
		require.Equal(t, "Other", oneText(t, pool, `SELECT string_agg(name, ',') FROM stations`))
	}
	migrateTo(47)
	require.NoError(t, exec(`INSERT INTO daily_station_runs SELECT id, '2026-01-01' FROM users`))
	require.NoError(t, exec(`DELETE FROM users`), "a user can be deleted")
}

func oneText(t *testing.T, pool *pgxpool.Pool, sql string) (v string) {
	t.Helper()
	err := pool.QueryRow(t.Context(), sql).Scan(&v)
	require.NoError(t, err)
	return v
}
