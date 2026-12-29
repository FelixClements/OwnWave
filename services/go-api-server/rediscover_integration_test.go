//go:build integration

package main

import (
	"crypto/sha256"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/testutil/testdb"
)

// rediscover is the user's Rediscover station, or "" when they are shown none.
func (s *session) rediscover() string {
	s.f.t.Helper()
	id := ""
	for _, st := range s.list() {
		if mark, ok := st["made_for_you"].(fields); ok && mark["type"] == "rediscover" {
			require.Empty(s.f.t, id, "a user has one")
			id = st["id"].(string)
		}
	}
	return id
}

// likes records likes from this moment.
func (s *session) likes(at time.Time, songs ...string) {
	s.f.t.Helper()
	s.f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback, created_at)
		SELECT $1::uuid, unnest($2::uuid[]), 'like', $3`, s.user.ID, songs, at)
}

// reports records a play in the older record only, as the first apps do.
func (s *session) reports(song string, at time.Time) {
	s.f.t.Helper()
	s.f.exec(`INSERT INTO listening_history (user_id, track_id, played_at) VALUES ($1::uuid, $2::uuid, $3)`, s.user.ID, song, at)
}

// copyOf adds another file of a song.
func (f *stationsFixture) copyOf(song, path string) string {
	f.t.Helper()
	id := f.song(path, path, "Copy "+path, "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, id, song)
	return id
}

// noon is noon of the day of daily stations that it is, so that a few hours
// more or less are the same day at whatever time the tests run.
func noon() time.Time { return time.Now().UTC().Add(-4 * time.Hour).Truncate(day).Add(12 * time.Hour) }

// again lets the runs of a day be made once more.
func (f *stationsFixture) again() { f.exec(`DELETE FROM daily_station_runs`) }

func (f *stationsFixture) titles(ids []string) []string {
	f.t.Helper()
	out := []string{}
	for _, id := range ids {
		out = append(out, f.one(`SELECT title FROM tracks WHERE id = $1::uuid`, id))
	}
	return out
}

// What is on Rediscover: the songs the user pressed the heart for, and did not
// hear for 60 days, whatever they heard them on and through whichever copy.
func TestWhatIsOnRediscover(t *testing.T) {
	f := newStationsFixture(t)
	s, other := f.signIn("listener", false), f.signIn("other", false)
	now := time.Now()
	ago := func(days int) time.Time { return now.Add(-time.Duration(days) * day) }
	station := f.signIn("admin", true).do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": "Shared", "all_playlists": true})["id"].(string)
	want := f.songs("liked, never heard", "", 15)
	s.likes(ago(200), want...)
	add := func(name string) string { return f.songs(name, "", 1)[0] }
	on := func(name string) string { want = append(want, add(name)); return want[len(want)-1] }

	s.likes(ago(59), add("liked lately, never heard"))
	for name, id := range map[string]string{"by both records": on("heard long ago"), "liked lately": on("heard long ago, liked lately")} {
		s.finishes(id, "", ago(70))
		s.likes(ago(map[string]int{"by both records": 100, "liked lately": 1}[name]), id)
	}
	old := on("reported long ago")
	s.reports(old, ago(61))
	s.likes(ago(100), old)

	// Any play counts: on any station or list, by either record, and be it for
	// a second.
	for name, play := range map[string]func(string){
		"on a station":                      func(id string) { s.finishes(id, station, ago(10)) },
		"on no station":                     func(id string) { s.finishes(id, "", ago(10)) },
		"by the old record":                 func(id string) { s.reports(id, ago(10)) },
		"skipped":                           func(id string) { s.hears(id, station, ago(10), 1, "next") },
		"stopped":                           func(id string) { s.hears(id, "", ago(10), 2, "stopped") },
		"late":                              func(id string) { s.played(id, late(10*day, "")) },
		"long ago and lately":               func(id string) { s.finishes(id, "", ago(80)); s.reports(id, ago(10)) },
		"lately and long ago":               func(id string) { s.reports(id, ago(80)); s.finishes(id, "", ago(10)) },
		"through a copy":                    func(id string) { s.finishes(f.copyOf(id, "copy-heard.mp3"), "", ago(10)) },
		"through a copy, by the old record": func(id string) { s.reports(f.copyOf(id, "copy-reported.mp3"), ago(10)) },
	} {
		id := add("heard lately " + name)
		s.likes(ago(200), id)
		play(id)
	}

	// Another user's plays, likes and bans say nothing.
	others := on("heard by another user")
	s.likes(ago(200), others)
	other.finishes(others, "", ago(1))
	other.ban(others)
	other.likes(ago(200), add("liked by another user"))

	// A like on any copy is one of the song, and the latest one counts.
	s.likes(ago(200), f.copyOf(on("liked through a copy"), "copy-liked.mp3"))
	twice := on("liked on both copies")
	s.likes(ago(90), twice, f.copyOf(twice, "copy-liked-too.mp3"))
	latest := add("liked on both copies, one lately")
	s.likes(ago(200), latest)
	s.likes(ago(5), f.copyOf(latest, "copy-liked-lately.mp3"))

	// A like that was taken back is none, and one that is given again is new.
	unlike := func(id string) {
		s.do(http.StatusNoContent, http.MethodDelete, "/api/tracks/"+id+"/feedback", fields{"feedback": "like"})
	}
	like := func(id string) {
		s.do(http.StatusNoContent, http.MethodPost, "/api/tracks/"+id+"/feedback", fields{"feedback": "like"})
	}
	gone := add("unliked through a copy")
	s.likes(ago(200), gone)
	unlike(f.copyOf(gone, "copy-unliked.mp3"))
	back, heardBack := add("liked again"), on("liked again, heard long ago")
	s.likes(ago(200), back, heardBack)
	s.finishes(heardBack, "", ago(150))
	for _, id := range []string{back, heardBack} {
		unlike(id)
		like(id)
	}

	// A ban wins, through any copy. A song whose file is gone is not there.
	banned, bannedCopy, deleted := add("banned"), add("banned through a copy"), add("deleted")
	s.likes(ago(200), banned, bannedCopy, deleted)
	s.ban(banned)
	s.ban(f.copyOf(bannedCopy, "copy-banned.mp3"))
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, deleted)

	// Only the heart says liked: not what the liking makes of plays and skips.
	often, skipped := add("heard often"), on("liked and skipped")
	s.likes(ago(200), skipped)
	for i := range 5 {
		s.finishes(often, "", ago(61+i))
		s.hears(skipped, "", ago(61+i), 3, "next")
	}

	// Nothing here was analysed, and no song has a genre.
	require.Equal(t, "0", f.one(`SELECT COUNT(*)::text FROM audio_features`))
	f.syncArtists()
	f.makeDaily(now)
	require.ElementsMatch(t, f.titles(want), f.titles(f.stored(s.rediscover())))
	require.Empty(t, other.rediscover())
}

// Sixty days are full at the start of a day, in the time zone of the server.
// So every run of a day gives the same songs.
func TestRediscoverAfterExactly60Days(t *testing.T) {
	f := newStationsFixture(t)
	paris, err := time.LoadLocation("Europe/Paris")
	require.NoError(t, err)
	f.h = NewHandler(f.pool, Config{TimeZone: paris})
	s := f.signIn("listener", false)
	// Summer time began in between, so these are 60 days less an hour.
	morning, limit := time.Date(2026, 5, 10, 4, 0, 0, 0, paris), time.Date(2026, 3, 11, 4, 0, 0, 0, paris)
	songs := f.songs("song", "", 15)
	s.likes(limit.AddDate(0, 0, -100), songs...)
	var just, short []string
	for name, record := range map[string]func(id string, at time.Time){
		"liked":    func(id string, at time.Time) { s.likes(at, id) },
		"listened": func(id string, at time.Time) { s.likes(limit.AddDate(0, 0, -9), id); s.hears(id, "", at, 5, "next") },
		"reported": func(id string, at time.Time) { s.likes(limit.AddDate(0, 0, -9), id); s.reports(id, at) },
	} {
		ids := f.songs(name, "", 2)
		record(ids[0], limit)
		record(ids[1], limit.Add(time.Microsecond))
		just, short = append(just, ids[0]), append(short, ids[1])
	}
	f.syncArtists()
	want := f.titles(append(slices.Clone(songs), just...))
	for _, at := range []time.Duration{0, time.Minute, 9 * time.Hour, 24*time.Hour - time.Second} {
		f.again()
		require.Equal(t, 1, f.makeDaily(morning.Add(at)))
		require.ElementsMatch(t, want, f.titles(f.stored(s.rediscover())), at)
	}
	require.Equal(t, 1, f.makeDaily(morning.AddDate(0, 0, 1)))
	require.ElementsMatch(t, append(want, f.titles(short)...), f.titles(f.stored(s.rediscover())))
}

// The song from longest ago comes first, by its last play or else its like,
// and there are at most 100. Songs from the same moment go by their id.
func TestOrderOfRediscover(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	now := time.Now()
	ago := func(days int) time.Time { return now.Add(-time.Duration(days) * day) }
	songs := f.songs("song", "", 110)
	for i, id := range songs[:60] {
		// The first is from longest ago. Of half of them only the like is known.
		if i%2 == 0 {
			s.likes(ago(300-i), id)
		} else {
			s.likes(ago(500-i), id)
			s.finishes(id, "", ago(400))
			s.finishes(id, "", ago(300-i))
		}
	}
	s.likes(ago(200), songs[60:]...) // all at once
	f.syncArtists()
	f.makeDaily(now)
	id := s.rediscover()
	want := append(slices.Clone(songs[:60]), sortedIDs(songs[60:]...)[:40]...)
	require.Equal(t, want, f.stored(id))
	require.Equal(t, want, idsOf(s.queue(id)))
	require.EqualValues(t, 100, s.station(id)["track_count"])
	f.again()
	f.makeDaily(now)
	require.Equal(t, want, f.stored(id), "the same again")
}

// The queue keeps artists apart, as on every station, and leaves no song out
// for that: the user chose them all.
func TestArtistsOnRediscover(t *testing.T) {
	f := newStationsFixture(t)
	s, fan := f.signIn("listener", false), f.signIn("fan", false)
	long := time.Now().Add(-200 * day)
	album, others := f.songs("album", "Virtua", 6), f.songs("other", "", 18)
	s.likes(long, album...)
	s.likes(long.Add(day), others...)
	all := f.songs("discography", "Akraa", 20)
	fan.likes(long, all...)
	f.syncArtists()
	f.makeDaily(time.Now())

	id := s.rediscover()
	require.Equal(t, append(sortedIDs(album...), sortedIDs(others...)...), f.stored(id))
	songs := s.queue(id)
	require.Len(t, songs, 24)
	requireGap(t, songs, 3)
	require.Equal(t, sortedIDs(album...)[0], songs[0]["id"])
	require.Equal(t, sortedIDs(all...), idsOf(fan.queue(fan.rediscover())), "songs of one artist only")
}

// Of two edits of a song the user likes, one is on it, that from longest ago.
// The other one has its turn once that was heard.
func TestEditsOnRediscover(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	now := time.Now()
	songs := f.songs("song", "Virtua", 15)
	edit, remix := f.song("edit", "song-3 (Extended Mix)", "Virtua", "", 0), f.song("remix", "song-3 (Akraa Remix)", "Virtua", "", 0)
	s.likes(now.Add(-100*day), songs...)
	s.likes(now.Add(-90*day), edit, remix)
	f.syncArtists()
	f.makeDaily(now)
	id := s.rediscover()
	require.ElementsMatch(t, append(slices.Clone(songs), remix), f.stored(id))
	s.finishes(songs[3], id, now)
	f.makeDaily(now.Add(day))
	require.NotContains(t, f.stored(id), songs[3])
	require.Contains(t, f.stored(id), edit)

	// However many there are: 21 files of each of ten songs, and then others.
	many := f.signIn("many", false)
	for i := range 210 {
		many.likes(now.Add(-time.Duration(400-i)*day), f.song(fmt.Sprint("file-", i), fmt.Sprint("Work ", i%10), "Akraa", "", 0))
	}
	many.likes(now.Add(-100*day), songs...)
	f.syncArtists()
	f.makeDaily(now.Add(2 * day))
	require.Len(t, f.stored(many.rediscover()), 25)
}

// With fewer than 15 songs there is none. It comes back as the same station,
// with what the user hid on it, and those songs do not count for the 15.
func TestRediscoverComesAndGoes(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	now := noon()
	songs := f.songs("song", "", 16)
	s.likes(now.Add(-100*day), songs[:14]...)
	f.syncArtists()
	f.makeDaily(now)
	require.Empty(t, s.list(), "14 are too few")
	s.likes(now.Add(-100*day), songs[14])
	require.Zero(t, f.makeDaily(now.Add(time.Hour)), "not before the next day")
	f.makeDaily(now.Add(day))
	id := s.rediscover()
	require.Equal(t, sortedIDs(songs[:15]...), f.stored(id))

	// Heard to the end of the day, it still has 15. The next day it is gone.
	last := f.stored(id)
	s.finishes(songs[0], id, now.Add(day+time.Hour))
	require.Zero(t, f.makeDaily(now.Add(day+2*time.Hour)))
	require.Equal(t, id, s.rediscover())
	f.makeDaily(now.Add(2 * day))
	require.Empty(t, s.list())
	for _, path := range []string{"/api/browse?node=stations", "/api/browse?node=recent", "/api/search/stations?q=rediscover"} {
		require.NotContains(t, s.send(http.MethodGet, path, "").Body.String(), id, path)
	}
	require.Equal(t, sortedIDs(last...), sortedIDs(idsOf(s.queue(id))...), "a player that has its id goes on")
	s.do(http.StatusOK, http.MethodGet, "/api/stations/"+id, nil)

	s.likes(now.Add(-100*day), songs[15])
	f.makeDaily(now.Add(3 * day))
	require.Equal(t, id, s.rediscover())
	s.hide(id, songs[15])
	require.Len(t, s.queue(id), 14, "off at once")
	f.makeDaily(now.Add(4 * day))
	require.Empty(t, s.rediscover())
	f.makeDaily(now.Add(63 * day))
	require.Equal(t, id, s.rediscover(), "60 days after it was heard, a song is back")
	require.Equal(t, sortedIDs(songs[:15]...), sortedIDs(f.stored(id)...))
}

// A song that was heard goes behind the others, and leaves the next day. So
// does one that was heard elsewhere. A ban or a hide takes a song out at once.
func TestRediscoverDuringTheDay(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener")
	now := time.Now()
	s.likes(now.Add(-100*day), f.songs("song", "", 24)...)
	f.syncArtists()
	f.makeDaily(now.Add(-6 * time.Hour))
	id := s.rediscover()
	songs := idsOf(s.queue(id))
	require.Len(t, songs, 24)

	s.finishes(songs[0], id, now.Add(-5*time.Hour))
	s.hears(songs[1], id, now.Add(-4*time.Hour), 3, "next")
	s.hears(songs[5], "", now.Add(-3*time.Hour), 3, "next")          // which is in one record only
	s.reports(f.copyOf(songs[7], "copy.mp3"), now.Add(-2*time.Hour)) // and this in the other
	want := slices.Concat(songs[2:5], songs[6:7], songs[8:], []string{songs[0], songs[1], songs[5], songs[7]})
	require.Equal(t, want, idsOf(s.queue(id)))
	require.EqualValues(t, 24, s.station(id)["track_count"])

	// A phone that was offline the day before: the songs of today stay as
	// they are.
	s.played(songs[10], late(30*time.Hour, id))
	require.Zero(t, f.makeDaily(now.Add(-6*time.Hour)))
	require.Equal(t, songs, f.stored(id))
	require.Equal(t, want, idsOf(s.queue(id)))

	s.ban(songs[12])
	s.hide(id, songs[13])
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, songs[14])
	off := func(list []string, ids ...string) []string {
		return slices.DeleteFunc(slices.Clone(list), func(id string) bool { return slices.Contains(ids, id) })
	}
	require.Equal(t, off(want, songs[12], songs[13], songs[14]), idsOf(s.queue(id)))

	f.makeDaily(now.Add(day))
	left := off(songs, songs[0], songs[1], songs[5], songs[7], songs[10], songs[12], songs[13], songs[14])
	require.Equal(t, left, f.stored(id))
	require.Equal(t, left, idsOf(s.queue(id)))
}

// To clients it is a custom station with a mark. Nobody else sees it, nobody
// can change it, and it comes after the mixes.
func TestRediscoverIsADailyStation(t *testing.T) {
	f := newStationsFixture(t)
	s, admin := f.listener("listener"), f.signIn("admin", true)
	liked := f.songsOf("techno", "liked", 40)
	s.likes(time.Now().Add(-100*day), liked...)
	f.syncArtists()
	list := f.playlist("list", 3, "techno")
	s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": "Zzz", "playlist_ids": []string{list}})
	f.makeDaily(time.Now())
	id := s.rediscover()
	names := []string{}
	for _, st := range s.list() {
		names = append(names, st["name"].(string))
	}
	require.Equal(t, []string{"Zzz", "Techno daily mix", "Rediscover"}, names)

	st := s.station(id)
	delete(st, "updated_at")
	require.Equal(t, fields{
		"id": id, "name": "Rediscover", "shared": false, "kind": "custom", "all_playlists": false,
		"playlist_ids": []any{}, "genres": []any{}, "main_genres": []any{}, "enhance": true, "track_count": 40.0,
		"made_for_you": fields{"type": "rediscover", "date": time.Now().UTC().Add(-4 * time.Hour).Format(time.DateOnly)},
	}, st)

	path := "/api/stations/" + id
	f.exec(`UPDATE users SET is_admin = TRUE`)
	const text = "OwnWave makes this station for you every day, so it cannot be changed or deleted."
	require.Equal(t, text, s.refused(http.StatusConflict, http.MethodPut, path, `{"name":"Mine"}`))
	require.Equal(t, text, s.refused(http.StatusConflict, http.MethodDelete, path, ""))
	for _, what := range []string{"", "/queue", "/cover", "/hidden-tracks"} {
		admin.do(http.StatusNotFound, http.MethodGet, path+what, nil)
	}
	for _, path := range []string{"/api/stations", "/api/browse?node=stations", "/api/browse?node=recent", "/api/search/stations?q=rediscover", "/api/admin/stations"} {
		require.NotContains(t, admin.send(http.MethodGet, path, "").Body.String(), id, path)
	}

	s.playOn(id, liked[0], 1)
	for path, there := range map[string]bool{
		"/api/browse?node=stations": true, "/api/browse?node=recent": true, "/api/browse?node=genres": false,
		"/api/browse?node=genre:techno": false, "/api/browse?node=playlist:" + list: false,
	} {
		require.Equal(t, there, strings.Contains(s.send(http.MethodGet, path, "").Body.String(), id), path)
	}
}

// A search finds it by its name, which has "disco" in it: neither is found for
// the other.
func TestSearchForRediscover(t *testing.T) {
	f := newStationsFixture(t)
	s, none := f.signIn("listener", false), f.signIn("none", false)
	f.exec(`INSERT INTO stations (name, auto_genre, auto_active, genres) VALUES ('Disco', 'disco', TRUE, '{disco}')`)
	s.likes(time.Now().Add(-100*day), f.songs("song", "", 20)...)
	f.syncArtists()
	f.makeDaily(time.Now())
	hits := func(s *session, q string) []string {
		names := []string{}
		for _, hit := range s.do(http.StatusOK, http.MethodGet, "/api/search/stations?q="+strings.ReplaceAll(q, " ", "+"), nil)["results"].([]any) {
			names = append(names, hit.(map[string]any)["title"].(string))
		}
		return names
	}
	for _, q := range []string{"rediscover", "Rediscover", "play my rediscover station", "redis", "rediscove", "Play Rediscover on OwnWave"} {
		require.Equal(t, []string{"Rediscover"}, hits(s, q), q)
		require.Empty(t, hits(none, q), q)
	}
	for _, q := range []string{"disco", "Disco", "play some disco", "discover", "cover"} {
		require.NotContains(t, hits(s, q), "Rediscover", q)
	}
	require.Equal(t, []string{"Disco"}, hits(s, "disco"))
	require.Empty(t, hits(s, "my daily mix"))

	// A station of their own with the name comes first, and so does one that
	// begins like it.
	list := f.playlist("list", 1, "")
	for _, name := range []string{"Rediscover", "Red Hot"} {
		s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": name, "playlist_ids": []string{list}})
	}
	own := s.do(http.StatusOK, http.MethodGet, "/api/search/stations?q=rediscover", nil)["results"].([]any)
	require.Len(t, own, 2)
	require.NotEqual(t, s.rediscover(), own[0].(map[string]any)["station_id"])
	require.Equal(t, []string{"Red Hot", "Rediscover"}, hits(s, "red")[:2])
}

// Somebody who stopped listening has Rediscover all the same, as that is when
// it has the most, and is there when they are back. Their mixes come after
// their first play, on the same day, and leave Rediscover as it is.
func TestRediscoverOfAUserWhoStopped(t *testing.T) {
	f := newStationsFixture(t)
	s := f.listener("listener") // yesterday
	now := noon()
	liked := f.songsOf("techno", "liked", 40)
	s.likes(now.Add(-100*day), liked...)
	for _, id := range liked[:30] {
		s.finishes(id, "", now.Add(-day))
	}
	f.syncArtists()
	f.makeDaily(now)
	require.Empty(t, s.rediscover())
	mix := s.mixes()["techno"]
	require.NotEmpty(t, mix)

	// After 30 days there are no more mixes. Ten songs are too few until those
	// of the last day have rested.
	for _, tc := range []struct{ days, songs int }{{40, 0}, {59, 0}, {60, 40}, {61, 40}, {200, 40}} {
		at := now.Add(time.Duration(tc.days) * day)
		require.Equal(t, 1, f.makeDaily(at), tc.days)
		require.Zero(t, f.makeDaily(at.Add(time.Hour)), "once a day")
		require.Empty(t, s.mixes(), tc.days)
		if id := s.rediscover(); tc.songs == 0 {
			require.Empty(t, id, tc.days)
		} else {
			require.Len(t, f.stored(id), tc.songs, tc.days)
		}
	}
	id := s.rediscover()
	songs := f.stored(id)
	require.Len(t, songs, 40)

	back := now.Add(200 * day)
	s.finishes(songs[0], id, back.Add(time.Hour))
	require.Equal(t, 1, f.makeDaily(back.Add(2*time.Hour)))
	require.Zero(t, f.makeDaily(back.Add(3*time.Hour)))
	require.Equal(t, map[string]string{"techno": mix}, s.mixes())
	require.Equal(t, id, s.rediscover())
	require.Equal(t, songs, f.stored(id), "what was made for today stays")
	list := s.list()
	require.Equal(t, "Rediscover", list[len(list)-1]["name"])
	require.Equal(t, 1, f.makeDaily(back.Add(day)))
	require.Equal(t, songs[1:], f.stored(id))

	// Somebody who never played anything here, and likes songs from its pages.
	only := f.signIn("only-likes", false)
	only.likes(now.Add(-61*day), liked[:15]...)
	f.makeDaily(back.Add(2 * day))
	require.NotEmpty(t, only.rediscover())
	require.Empty(t, only.mixes())
}

// Runs at once, also of a user who is just back, make each station once.
func TestRediscoverAtOnce(t *testing.T) {
	f := newStationsFixture(t)
	now := time.Now()
	songs := f.songsOf("techno", "liked", 40)
	var users []*session
	for i := range 4 {
		s := f.signIn(fmt.Sprint("listener", i), false)
		s.likes(now.Add(-100*day), songs...)
		users = append(users, s)
	}
	f.syncArtists()
	atOnce := func(also ...func()) (total int) {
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
		for _, do := range also {
			wg.Go(do)
		}
		wg.Wait()
		for _, n := range made {
			total += n
		}
		return total
	}
	require.Equal(t, 4, atOnce(
		func() { users[0].send(http.MethodPost, "/api/tracks/"+songs[0]+"/feedback", `{"feedback":"ban"}`) },
		func() { users[1].send(http.MethodDelete, "/api/tracks/"+songs[1]+"/feedback", `{"feedback":"like"}`) },
		func() { users[2].send(http.MethodGet, "/api/stations", "") },
	))
	for _, s := range users {
		require.NotEmpty(t, s.rediscover())
		require.Empty(t, s.mixes())
		s.finishes(songs[9], "", now)
	}
	before := f.one(`SELECT string_agg(daily_songs::text, ' ' ORDER BY id) FROM stations WHERE daily = 'rediscover'`)
	require.Equal(t, 4, atOnce(func() { users[3].played(songs[8], nil) }))
	for _, s := range users {
		require.NotEmpty(t, s.rediscover())
		require.Len(t, s.mixes(), 1)
	}
	require.Equal(t, before, f.one(`SELECT string_agg(daily_songs::text, ' ' ORDER BY id) FROM stations WHERE daily = 'rediscover'`))
	require.Equal(t, "8", f.one(`SELECT COUNT(*)::text FROM stations WHERE daily IS NOT NULL`))
}

// Heard a little every day, it gets shorter until it goes, and comes back when
// the first songs have rested for 60 days.
func TestRediscoverOverWeeks(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	start := time.Now().Add(-100 * day)
	s.likes(start.Add(-100*day), f.songs("song", "", 130)...)
	f.syncArtists()
	sizes := map[int]int{}
	for i := range 80 {
		at := start.Add(time.Duration(i) * day)
		f.makeDaily(at)
		id := s.rediscover()
		if id == "" {
			continue
		}
		songs := f.stored(id)
		sizes[i] = len(songs)
		for j, song := range songs[:10] {
			s.finishes(song, id, at.Add(time.Duration(j*4)*time.Minute))
		}
	}
	for i := range 80 {
		want := 0
		switch {
		case i <= 11: // ten fewer each day, of which 100 are on it
			want = min(130-10*i, 100)
		case i >= 61 && i <= 72: // ten that were left, and each day ten come back
			want = 20
		}
		require.Equal(t, want, sizes[i], i)
	}
}

func TestRediscoverMigration(t *testing.T) {
	pool, migrateTo := testdb.NewPoolAt(t, 47)
	exec := func(sql string, args ...any) {
		t.Helper()
		_, err := pool.Exec(t.Context(), sql, args...)
		require.NoError(t, err)
	}
	exec(`INSERT INTO users (username, password_hash) VALUES ('u', 'x'), ('stopped', 'x')`)
	exec(`INSERT INTO stations (name, user_id, daily, daily_genre, daily_on, daily_songs) SELECT 'Mix', id, 'mix', 'techno', '2026-01-01', $1 FROM users WHERE username = 'u'`, []string{uuid.NewString()})
	exec(`INSERT INTO daily_station_runs SELECT id, '2026-01-01' FROM users WHERE username = 'u'`)
	for range 2 {
		migrateTo(48)
		require.Equal(t, "true", oneText(t, pool, `SELECT listened::text FROM daily_station_runs`), "the mixes of today are made")
		exec(`INSERT INTO daily_station_runs (user_id, day, listened) SELECT id, '2026-01-01', FALSE FROM users WHERE username = 'stopped'`)
		exec(`INSERT INTO stations (name, user_id, daily, daily_on) SELECT 'Rediscover', id, 'rediscover', '2026-01-01' FROM users`)
		migrateTo(47)
		require.Equal(t, "Mix", oneText(t, pool, `SELECT string_agg(name, ',') FROM stations`))
		require.Equal(t, "1", oneText(t, pool, `SELECT COUNT(*)::text FROM daily_station_runs`), "those who stopped still get mixes when they are back")
	}
}

// mixesOfThreeDays makes the daily mixes of three days for one user, from
// songs, likes, plays, skips, bans, hides and neighbour lists that are the same
// each time, ids included, and returns what is on them.
func mixesOfThreeDays(f *stationsFixture) string {
	t := f.t
	first := time.Date(2026, 5, 10, 4, 0, 0, 0, time.UTC)
	const id = `('00000000-0000-4000-8000-' || lpad((%s)::text, 12, '0'))::uuid`
	user, song := fmt.Sprintf(id, "1"), func(n string) string { return fmt.Sprintf(id, "1000 + "+n) }
	f.exec(`INSERT INTO users (id, username, password_hash) VALUES (` + user + `, 'listener', 'x')`)
	f.exec(`INSERT INTO artists (name) SELECT 'Artist ' || n FROM generate_series(0, 39) n`)
	// Every third song is house, and an artist has six songs.
	f.exec(`INSERT INTO tracks (id, path, title, artist_id, duration_seconds)
		SELECT ` + song("n") + `, '/m/' || n, 'Song ' || n, (SELECT id FROM artists WHERE name = 'Artist ' || n % 40), 200 FROM generate_series(0, 239) n`)
	f.exec(`INSERT INTO track_station_genres (track_id, genre, score, is_primary)
		SELECT ` + song("n") + `, CASE WHEN n % 3 = 0 THEN 'house' ELSE 'techno' END, 1, TRUE FROM generate_series(0, 239) n`)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) SELECT ` + song("n") + `, ` + song("n - 120") + ` FROM generate_series(230, 234) n`)
	// Likes from 1 to 140 days before, plays and skips from yesterday on.
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback, created_at)
		SELECT `+user+`, `+song("n")+`, 'like', $1::timestamptz - make_interval(days => 1 + n) FROM generate_series(0, 139) n`, first)
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback, created_at)
		SELECT `+user+`, `+song("n * 9")+`, 'ban', $1 FROM generate_series(0, 10) n`, first)
	f.exec(`INSERT INTO listens (id, user_id, track_id, started_at, seconds_heard, end_reason, from_type)
		SELECT `+fmt.Sprintf(id, "n")+`, `+user+`, `+song("n * 2")+`, $1::timestamptz - make_interval(hours => 7 * n + 1),
		       CASE WHEN n % 5 = 0 THEN 4 ELSE 200 END, CASE WHEN n % 5 = 0 THEN 'next' ELSE 'finished' END, 'library'
		FROM generate_series(0, 89) n`, first)
	f.exec(`INSERT INTO listening_history (user_id, track_id, played_at)
		SELECT `+user+`, `+song("n")+`, $1::timestamptz - make_interval(secs => 200 * n + 86400 * 70) FROM generate_series(100, 180) n`, first)
	f.exec(`INSERT INTO song_neighbour_lists (song_id, analyzed_at, version, depth) SELECT `+song("n")+`, $1, 1, 1280 FROM generate_series(0, 229) n`, first)
	f.exec(`INSERT INTO song_neighbours (song_id, neighbour_id, similarity)
		SELECT ` + song("n") + `, ` + song("(n * 7 + k * 31 + 13) % 230") + `, 0.99 - 0.01 * k FROM generate_series(0, 229) n, generate_series(0, 5) k
		WHERE n <> (n * 7 + k * 31 + 13) % 230`)
	f.syncArtists()

	var out strings.Builder
	for day := range 3 {
		require.Equal(t, 1, f.makeDaily(first.AddDate(0, 0, day)))
		if day == 1 {
			f.exec(`INSERT INTO station_hidden_tracks (user_id, station_id, track_id)
				SELECT user_id, id, unnest(daily_songs[3:5]) FROM stations WHERE daily = 'mix'`)
		}
		for _, genre := range []string{"house", "techno"} {
			fmt.Fprintln(&out, f.one(`SELECT concat_ws(' ', name, daily_on, daily_place, daily_active, updated_at AT TIME ZONE 'UTC') FROM stations WHERE daily = 'mix' AND daily_genre = $1`, genre))
			for _, id := range f.stored(f.one(`SELECT id::text FROM stations WHERE daily = 'mix' AND daily_genre = $1`, genre)) {
				fmt.Fprintln(&out, id)
			}
		}
	}
	return out.String()
}

// Rediscover changes nothing about the daily mixes. The number was made with
// the code there was before it.
func TestDailyMixesAsBeforeRediscover(t *testing.T) {
	f := newStationsFixture(t)
	made := mixesOfThreeDays(f)
	require.Equal(t, "Rediscover", f.one(`SELECT name FROM stations WHERE daily <> 'mix' AND daily_active`))
	require.Equal(t, 301, strings.Count(made, "\n"))
	require.Equal(t, "c4b798aa98bff7cb497787ef40aea1981e5504f63bbfb044779321dc789ee6ff", fmt.Sprintf("%x", sha256.Sum256([]byte(made))))
}
