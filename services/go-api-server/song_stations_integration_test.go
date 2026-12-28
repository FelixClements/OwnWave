//go:build integration

package main

import (
	"fmt"
	"math"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/testutil/testdb"
	"ownwave/api/internal/testutil/testffmpeg"
)

// songStation makes the user's station of the song.
func (s *session) songStation(songID string) map[string]any {
	s.f.t.Helper()
	return s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"song_id": songID})
}

// refused is the text of the answer to a request that must get this status.
func (s *session) refused(want int, method, path, body string) string {
	s.f.t.Helper()
	rec := s.send(method, path, body)
	require.Equal(s.f.t, want, rec.Code, "%s: %s", body, rec.Body.String())
	return strings.TrimSpace(rec.Body.String())
}

func (s *session) queue(stationID string) []map[string]any {
	s.f.t.Helper()
	out := []map[string]any{}
	for _, t := range s.do(http.StatusOK, http.MethodGet, "/api/stations/"+stationID+"/queue", nil)["queue"].([]any) {
		out = append(out, t.(map[string]any))
	}
	return out
}

func idsOf(songs []map[string]any) []string {
	out := []string{}
	for _, t := range songs {
		out = append(out, t["id"].(string))
	}
	return out
}

// station reads the station by itself and from the list, which must agree
// with each other and with the queue on how many songs there are.
func (s *session) station(id string) map[string]any {
	s.f.t.Helper()
	st := s.do(http.StatusOK, http.MethodGet, "/api/stations/"+id, nil)
	require.EqualValues(s.f.t, len(s.queue(id)), st["track_count"])
	for _, listed := range s.do(http.StatusOK, http.MethodGet, "/api/stations", nil)["stations"].([]any) {
		if listed := listed.(map[string]any); listed["id"] == id {
			require.Equal(s.f.t, st, listed)
			return st
		}
	}
	s.f.t.Fatal("the station is not listed")
	return nil
}

func (s *session) stationCount() int {
	s.f.t.Helper()
	return len(s.do(http.StatusOK, http.MethodGet, "/api/stations", nil)["stations"].([]any))
}

// playOn reports a play of the song on the station, so many minutes ago.
func (s *session) playOn(stationID, songID string, minutesAgo int) {
	s.f.t.Helper()
	s.f.exec(`INSERT INTO listening_history (user_id, track_id, station_id, played_at)
		VALUES ($1::uuid, $2::uuid, NULLIF($3, '')::uuid, NOW() - make_interval(mins => $4))`, s.user.ID, songID, stationID, minutesAgo)
}

func (s *session) ban(songID string) {
	s.f.t.Helper()
	s.do(http.StatusNoContent, http.MethodPost, "/api/tracks/"+songID+"/feedback", fields{"feedback": "ban"})
}

func (s *session) hide(stationID, songID string) {
	s.f.t.Helper()
	s.do(http.StatusNoContent, http.MethodPost, "/api/stations/"+stationID+"/hidden-tracks", fields{"track_id": songID})
}

// near stores a song's neighbour list with these similarities.
func (f *stationsFixture) near(song string, to map[string]float64) {
	f.t.Helper()
	f.neighbours(song)
	for id, similarity := range to {
		f.exec(`INSERT INTO song_neighbours (song_id, neighbour_id, similarity) VALUES ($1::uuid, $2::uuid, $3)`, song, id, similarity)
	}
}

// syncSongStations is the pipeline step alone: a whole run would remove the
// neighbour lists these tests write, which have no embeddings.
func (f *stationsFixture) syncSongStations() int {
	f.t.Helper()
	n, err := f.h.stations.SyncSongStations(f.ctx)
	require.NoError(f.t, err)
	return n
}

// sounds gives a song an embedding at this angle, so that the pipeline makes
// its neighbour list: songs less than 45 degrees apart are near each other.
func (f *stationsFixture) sounds(song string, degrees float64) {
	f.t.Helper()
	vector := make([]string, 1280)
	for i := range vector {
		vector[i] = "0"
	}
	vector[0], vector[1] = fmt.Sprint(math.Cos(degrees*math.Pi/180)), fmt.Sprint(math.Sin(degrees*math.Pi/180))
	f.exec(`INSERT INTO track_audio_genres (track_id, model_version, activations, embedding) VALUES ($1::uuid, 'test', '{}', $2::vector)
		ON CONFLICT (track_id) DO UPDATE SET embedding = EXCLUDED.embedding, analyzed_at = NOW()`, song, "["+strings.Join(vector, ",")+"]")
}

const (
	notAnalysed    = "This song has not been analysed yet. Try again after the library scan has finished."
	analysisFailed = "This song could not be analysed, so OwnWave cannot tell what sounds like it."
	nothingNear    = "No other song in the library sounds like this one."
)

func TestCreateSongStation(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	song := f.song("song", "Song", "Virtua; Akraa", "Album", 1)
	worse := f.song("song.mp3", "Song", "Virtua; Akraa", "Best Of", 1)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worse, song)
	near := f.songs("near", "", 2)
	f.neighbours(song, near...)
	f.syncArtists()

	// It looks like a custom station to clients that do not know it: every
	// field they require is there.
	st := alice.songStation(song)
	id := st["id"].(string)
	delete(st, "updated_at")
	require.Equal(t, fields{
		"id": id, "name": "Song", "shared": false, "kind": "custom", "all_playlists": false,
		"playlist_ids": []any{}, "genres": []any{}, "main_genres": []any{}, "enhance": true, "track_count": 3.0,
		"song": fields{"id": song, "title": "Song", "artist": "Virtua; Akraa", "in_library": true},
	}, st)
	alice.station(id)

	// Again, also from another copy and with another name: the same one.
	require.Equal(t, id, alice.songStation(song)["id"])
	again := alice.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"song_id": strings.ToUpper(worse), "name": "Other"})
	delete(again, "updated_at")
	require.Equal(t, st, again)
	require.Equal(t, 1, alice.stationCount())

	// Everyone has their own, an admin too, and nobody finds another's.
	bobs := bob.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"song_id": song, "name": " Bob's song "})
	require.Equal(t, "Bob's song", bobs["name"])
	admins := admin.songStation(song)
	require.Equal(t, false, admins["shared"])
	for _, s := range []*session{alice, bob, admin} {
		require.Equal(t, 1, s.stationCount())
		for _, other := range []any{id, bobs["id"], admins["id"]} {
			path := "/api/stations/" + other.(string)
			if s.do(http.StatusOK, http.MethodGet, "/api/stations", nil)["stations"].([]any)[0].(map[string]any)["id"] == other {
				continue
			}
			for _, what := range []string{"", "/queue", "/cover", "/hidden-tracks"} {
				s.do(http.StatusNotFound, http.MethodGet, path+what, nil)
			}
			s.do(http.StatusNotFound, http.MethodPut, path, fields{"name": "Mine"})
			s.do(http.StatusNotFound, http.MethodDelete, path, nil)
		}
		for _, path := range []string{"/api/browse?node=stations", "/api/search/stations?q=song"} {
			require.Equal(t, 1, strings.Count(s.send(http.MethodGet, path, "").Body.String(), `"station_id"`), path)
		}
	}
	require.NotContains(t, admin.send(http.MethodGet, "/api/admin/stations", "").Body.String(), id)
	require.NotContains(t, admin.send(http.MethodGet, "/api/admin/genre-stations", "").Body.String(), id)

	// Deleted, it is made anew.
	alice.do(http.StatusNoContent, http.MethodDelete, "/api/stations/"+id, nil)
	require.NotEqual(t, id, alice.songStation(song)["id"])

	// The default name fits a station name.
	long := f.song("long", strings.Repeat("é", 99)+" and more", "Virtua", "", 0)
	f.neighbours(long, near...)
	require.Equal(t, strings.Repeat("é", 99), alice.songStation(long)["name"])
}

// Each reason why a song cannot have a station has a text of its own, which
// clients show as it is.
func TestCreateSongStationRefused(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", true)
	list := f.playlist("list", 3, "techno")
	song, near := f.song("song", "Song", "Virtua", "", 0), f.song("near", "Near", "Other", "", 0)
	f.neighbours(song, near)
	fresh, failed, alone, edits := f.song("fresh", "Fresh", "A", "", 0), f.song("failed", "Failed", "B", "", 0), f.song("alone", "Alone", "C", "", 0), f.song("edit", "Edit", "D", "", 0)
	f.exec(`INSERT INTO track_analysis_failures (track_id, kind, error) VALUES ($1::uuid, 'genre', 'unreadable')`, failed)
	f.neighbours(alone)
	f.neighbours(edits, f.song("edit-long", "Edit (Extended Mix)", "D", "", 0))
	f.syncArtists()

	for name, c := range map[string]struct {
		body string
		want int
		text string
	}{
		"not in the library":  {`{"song_id":"` + noSuchID + `"}`, 400, "This song is not in the library."},
		"no id":               {`{"song_id":"nope"}`, 400, "song_id must be a valid id"},
		"not analysed":        {`{"song_id":"` + fresh + `"}`, 409, notAnalysed},
		"analysis failed":     {`{"song_id":"` + failed + `"}`, 409, analysisFailed},
		"nothing near":        {`{"song_id":"` + alone + `"}`, 409, nothingNear},
		"only itself is near": {`{"song_id":"` + edits + `"}`, 409, nothingNear},
		"with an artist":      {`{"song_id":"` + song + `","artist_id":"` + f.artistID("virtua") + `"}`, 400, "a station starts from an artist or a song, not both"},
		"with playlists":      {`{"song_id":"` + song + `","playlist_ids":["` + list + `"]}`, 400, "a song station has no playlists or genres"},
		"with all playlists":  {`{"song_id":"` + song + `","all_playlists":true}`, 400, "a song station has no playlists or genres"},
		"with genres":         {`{"song_id":"` + song + `","genres":["techno"]}`, 400, "a song station has no playlists or genres"},
		"with the switch":     {`{"song_id":"` + song + `","similar_songs":false}`, 400, "similar_songs is for artist stations"},
		"empty name":          {`{"song_id":"` + song + `","name":" "}`, 400, "name is required"},
	} {
		require.Equal(t, c.text, s.refused(c.want, http.MethodPost, "/api/stations", c.body), name)
	}
	require.Zero(t, s.stationCount())
}

func TestCreateSongStationAtOnce(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob := f.signIn("alice", false), f.signIn("bob", false)
	song, worse := f.song("song", "Song", "Virtua", "", 0), f.song("song.mp3", "Song", "Virtua", "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worse, song)
	f.neighbours(song, f.songs("near", "", 3)...)

	const requests = 12
	recs := make([]*httptest.ResponseRecorder, requests)
	var wg sync.WaitGroup
	for i := range recs {
		wg.Go(func() {
			who, from := []*session{alice, bob}[i%2], []string{song, worse}[i/2%2]
			recs[i] = who.send(http.MethodPost, "/api/stations", `{"song_id":"`+from+`"}`)
		})
	}
	// A pipeline run and plays go on meanwhile.
	wg.Go(func() { f.syncSongStations() })
	wg.Go(func() { _ = f.h.listening.Record(f.ctx, alice.user.ID, song, "") })
	wg.Wait()
	for i, rec := range recs {
		require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
		require.Equal(t, decode[fields](t, recs[i%2])["id"], decode[fields](t, rec)["id"])
	}
	require.Equal(t, 1, alice.stationCount())
	require.Equal(t, 1, bob.stationCount())
}

// The first 20 songs of the song's list, and then the songs near those.
func TestSongsOfASongStation(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	first := f.songs("first", "", 30) // a list that grew for a playlist
	f.neighbours(song, first...)
	copied, gone, edit := f.song("copied", "Copied", "X", "", 0), f.song("gone", "Gone", "Y", "", 0), f.song("edit", "Song (Extended Mix)", "Virtua", "", 0)

	// Found through one close song, through three less close ones, and far.
	close, often, once, far := f.song("close", "Close", "1", "", 0), f.song("often", "Often", "2", "", 0), f.song("once", "Once", "3", "", 0), f.song("far", "Far", "4", "", 0)
	f.near(first[0], map[string]float64{close: 0.99, once: 0.93, far: 0.75, song: 0.999, copied: 0.98, gone: 0.97, edit: 0.96, first[1]: 0.95})
	f.near(first[1], map[string]float64{often: 0.92})
	f.near(first[2], map[string]float64{often: 0.92, far: 0.75})
	f.near(first[3], map[string]float64{often: 0.92, far: 0.75})
	f.near(first[4], map[string]float64{far: 0.75})
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, copied, far)
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, gone)
	f.syncArtists()

	st := s.songStation(song)
	id := st["id"].(string)
	want := slices.Concat([]string{song}, first[:20], []string{close, often, once, far})
	require.Equal(t, want, idsOf(s.queue(id)), "the song, the songs nearest to it, and what is near those")
	require.EqualValues(t, 25, st["track_count"])

	// The set is the same every time, and a pipeline run finds it too.
	for range 3 {
		require.Zero(t, f.syncSongStations())
		require.Equal(t, want, idsOf(s.queue(id)))
	}
	// Not even in another order in the tables.
	f.exec(`CREATE TEMP TABLE n AS SELECT * FROM song_neighbours`)
	f.exec(`DELETE FROM song_neighbours`)
	f.exec(`INSERT INTO song_neighbours SELECT * FROM n ORDER BY random()`)
	require.Zero(t, f.syncSongStations())

	// It follows the library.
	newer := f.song("newer", "Newer", "5", "", 0)
	f.exec(`INSERT INTO song_neighbours (song_id, neighbour_id, similarity) VALUES ($1::uuid, $2::uuid, 1)`, song, newer)
	require.Equal(t, 1, f.syncSongStations())
	require.Equal(t, []string{song, newer, first[0]}, idsOf(s.queue(id))[:3])
}

// No more than 50 songs, no artist on more than every fourth, also for one
// who is only a guest.
func TestSongStationIsFiftySongs(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	often := make([]string, 0, 20)
	for i := range 20 { // each with another guest
		often = append(often, f.song(fmt.Sprintf("often-%d", i), fmt.Sprintf("Often %d", i), fmt.Sprintf("Often; Guest %d", i), "", 0))
	}
	f.neighbours(song, often...)
	for i, from := range often {
		f.neighbours(from, f.songs(fmt.Sprintf("near-%d", i), "", 20)...)
	}
	f.syncArtists()
	id := s.songStation(song)["id"].(string)
	queue := s.queue(id)
	require.Len(t, queue, 51)
	require.EqualValues(t, 51, s.station(id)["track_count"])
	require.Equal(t, song, queue[0]["id"])
	n := 0
	for _, t := range queue {
		if strings.HasPrefix(t["title"].(string), "Often") {
			n++
		}
	}
	require.Equal(t, 13, n)
	requireGap(t, queue, 3)
}

// requireGap checks that so many other songs play before an artist repeats.
func requireGap(t *testing.T, songs []map[string]any, gap int) {
	t.Helper()
	last := map[string]int{}
	for i, song := range songs {
		for _, a := range song["artists"].([]any) {
			key := a.(map[string]any)["id"].(string)
			if at, ok := last[key]; ok {
				require.Greater(t, i-at, gap, "%s is at %d and %d", a, at, i)
			}
			last[key] = i
		}
	}
}

// A joint credit counts for each of its artists. Where there are too few
// others, an artist's songs are as far apart as they can be.
func TestSongStationKeepsArtistsApart(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "A", "", 0)
	var near []string
	for i, credit := range []string{"A; B", "B", "A", "B feat. C", "C", "D", "E", "F", "G", "H", "I", "J"} {
		near = append(near, f.song(fmt.Sprint("n", i), fmt.Sprint("Near ", i), credit, "", 0))
	}
	f.neighbours(song, near...)
	few := f.song("few", "Few", "Solo", "", 0)
	solo := f.songs("solo", "Solo", 3)
	f.neighbours(few, append(solo, near[5:7]...)...)
	f.syncArtists()

	queue := s.queue(s.songStation(song)["id"].(string))
	require.Len(t, queue, 13)
	require.Equal(t, song, queue[0]["id"])
	requireGap(t, queue, 3)

	// Four of six songs are by one artist: no order keeps them apart.
	queue = s.queue(s.songStation(few)["id"].(string))
	require.Len(t, queue, 6)
	require.Equal(t, few, queue[0]["id"])
	three := f.song("three", "Three", "Trio", "", 0)
	f.neighbours(three, append(f.songs("trio", "Trio", 2), near[5:7]...)...)
	f.syncArtists()
	queue = s.queue(s.songStation(three)["id"].(string))
	require.Len(t, queue, 5)
	requireGap(t, queue, 1)
}

func TestSongStationWithFewNeighbours(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song, near := f.song("song", "Song", "Virtua", "", 0), f.song("near", "Near", "Other", "", 0)
	f.neighbours(song, near)
	f.neighbours(near, song)
	id := s.songStation(song)["id"].(string)
	require.EqualValues(t, 2, s.station(id)["track_count"])
	require.Equal(t, []string{song, near}, idsOf(s.queue(id)))
	p := start(s, id)
	for i := range 6 {
		require.Equal(t, []string{song, near}[i%2], p.play(false))
	}
}

// Bans and hides take a song out without another taking its place. When it
// is the song itself, the station starts with the songs like it.
func TestSongStationBansAndHides(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob := f.signIn("alice", false), f.signIn("bob", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	near := f.songs("near", "", 20)
	more := f.songs("more", "", 40)
	f.neighbours(song, near...)
	f.neighbours(near[5], more[:20]...)
	f.neighbours(near[6], more[20:]...)
	copyOfNear := f.song("near-0.mp3", "near-0", "Artist of near-0", "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, copyOfNear, near[0])
	f.syncArtists()
	mine, bobs := alice.songStation(song)["id"].(string), bob.songStation(song)["id"].(string)
	all := idsOf(bob.queue(bobs))
	require.Len(t, all, 51)

	alice.ban(copyOfNear)
	alice.hide(mine, near[1])
	without := func(ids ...string) []string {
		return slices.DeleteFunc(slices.Clone(all), func(id string) bool { return slices.Contains(ids, id) })
	}
	require.Equal(t, without(near[0], near[1]), idsOf(alice.queue(mine)))
	require.EqualValues(t, 49, alice.station(mine)["track_count"])
	alice.hide(mine, song)
	require.Equal(t, without(near[0], near[1], song), idsOf(alice.queue(mine)))
	st := alice.station(mine)
	require.Equal(t, "Song", st["name"])
	require.Equal(t, fields{"id": song, "title": "Song", "artist": "Virtua", "in_library": true}, st["song"])
	alice.do(http.StatusNoContent, http.MethodDelete, "/api/stations/"+mine+"/hidden-tracks/"+song, nil)
	require.Equal(t, song, alice.queue(mine)[0]["id"])
	alice.ban(song)
	require.Equal(t, near[2], alice.queue(mine)[0]["id"])
	require.Equal(t, mine, alice.songStation(song)["id"], "it can still be asked for")

	// A ban never changes which songs there are, and nobody else's station.
	require.Zero(t, f.syncSongStations())
	require.Equal(t, all, idsOf(bob.queue(bobs)))
	require.EqualValues(t, 51, bob.station(bobs)["track_count"])
}

// player plays a station as the web player does (engine.ts), and the Android
// app much the same: near the end it asks for the queue again and leaves out
// the songs still to come and the last 50. When none are left, the station is
// small, and each song comes back after all others.
type player struct {
	s       *session
	station string
	// line is what played, the current song last, and then what is to come.
	line []string
	at   int
}

const (
	lookahead  = 2
	recentSkip = 50
)

func start(s *session, station string) *player {
	p := &player{s: s, station: station, at: -1}
	p.refill()
	return p
}

func (p *player) refill() {
	page := idsOf(p.s.queue(p.station))
	skip := p.line[max(0, p.at-recentSkip):]
	fresh := slices.DeleteFunc(slices.Clone(page), func(id string) bool { return slices.Contains(skip, id) })
	if len(fresh) > 0 {
		p.line = append(p.line, fresh...)
		return
	}
	others := min(recentSkip, len(page)-1)
	for len(page) > 0 {
		i := max(0, slices.IndexFunc(page, func(id string) bool { return !slices.Contains(p.line[len(p.line)-others:], id) }))
		p.line = append(p.line, page[i])
		page = slices.Delete(page, i, i+1)
	}
}

// play plays the next song for three minutes and tells the server, unless
// the user skips it.
func (p *player) play(skip bool) string {
	p.at++
	if len(p.line)-1-p.at <= lookahead {
		p.refill()
	}
	p.s.f.exec(`UPDATE listening_history SET played_at = played_at - INTERVAL '3 minutes'`)
	if !skip {
		p.s.playOn(p.station, p.line[p.at], 0)
	}
	return p.line[p.at]
}

// The song opens the station when it is started, and takes its turn after
// that: it is not at the top of every page.
func TestSongStationOpensWithItsSong(t *testing.T) {
	for name, size := range map[string]int{"large": 50, "small": 8} {
		t.Run(name, func(t *testing.T) {
			f := newStationsFixture(t)
			s := f.signIn("listener", false)
			song := f.song("song", "Song", "Virtua", "", 0)
			near := f.songs("near", "", size)
			f.neighbours(song, near[:min(size, 20)]...)
			if size > 20 {
				f.neighbours(near[0], near[20:40]...)
				f.neighbours(near[1], near[40:]...)
			}
			f.syncArtists()
			id := s.songStation(song)["id"].(string)
			n := size + 1

			// Looking at the station starts nothing, and it still opens.
			first := idsOf(s.queue(id))
			require.Len(t, first, n)
			require.Equal(t, song, first[0])
			require.Equal(t, first, idsOf(s.queue(id)))

			p := start(s, id)
			for i := range 4*n - n/4 {
				played := p.play(false)
				if i < n {
					require.Equal(t, first[i], played)
				}
				require.Equal(t, i%n == 0, played == song, "%d: the song comes back once every time around", i)
				// When the player asks for more, the song is not on top.
				if turn := i % n; turn >= n/2 && turn < n-1 && i%4 == 0 {
					require.NotEqual(t, song, s.queue(id)[0]["id"], i)
				}
			}

			// Stopped for a while, or after something else: it starts again.
			f.exec(`UPDATE listening_history SET played_at = played_at - INTERVAL '14 minutes'`)
			require.Equal(t, song, s.queue(id)[0]["id"])
			f.exec(`UPDATE listening_history SET played_at = played_at + INTERVAL '14 minutes'`)
			require.NotEqual(t, song, s.queue(id)[0]["id"])
			s.playOn("", near[0], 0)
			require.Equal(t, song, s.queue(id)[0]["id"])
		})
	}
}

// Started again after a few songs, it opens with its song again, and goes on
// with those that have not been heard yet.
func TestSongStationStartedAgain(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	near := f.songs("near", "", 20)
	f.neighbours(song, near...)
	f.syncArtists()
	id := s.songStation(song)["id"].(string)
	p := start(s, id)
	for range 5 {
		p.play(false)
	}
	require.Equal(t, slices.Concat([]string{song}, near[4:], near[:4]), idsOf(s.queue(id)))

	// Skipped at once, the song is not reported, and still does not come back
	// at the top of each page.
	f.exec(`DELETE FROM listening_history`)
	p = start(s, id)
	require.Equal(t, song, p.play(true))
	for range 15 {
		p.play(false)
	}
	require.NotEqual(t, song, s.queue(id)[0]["id"])
}

// Apps from before song stations show it as a custom station, with a switch
// for Enhance and an editor for playlists and genres.
func TestEditSongStation(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	f.neighbours(song, f.songs("near", "", 3)...)
	list := f.playlist("list", 3, "techno")
	f.syncArtists()
	path := "/api/stations/" + s.songStation(song)["id"].(string)
	edit := func(body fields) map[string]any {
		t.Helper()
		st := s.do(http.StatusOK, http.MethodPut, path, body)
		require.EqualValues(t, 4, st["track_count"])
		require.Equal(t, true, st["enhance"])
		require.Equal(t, song, st["song"].(map[string]any)["id"])
		return st
	}
	require.Equal(t, "Mine", edit(fields{"name": " Mine "})["name"])
	require.Equal(t, "Mine", edit(fields{"enhance": false})["name"])
	edit(fields{"enhance": true})
	require.Equal(t, "Yours", edit(fields{"name": "Yours", "all_playlists": false, "playlist_ids": []string{}, "genres": []string{}, "enhance": false})["name"])
	f.syncSongStations()
	require.Equal(t, "Yours", s.station(strings.TrimPrefix(path, "/api/stations/"))["name"], "a name the user gave stays")

	for name, body := range map[string]string{
		"playlists":     `{"playlist_ids":["` + list + `"]}`,
		"all playlists": `{"all_playlists":true}`,
		"genres":        `{"genres":["techno"]}`,
		"empty name":    `{"name":""}`,
		"song":          `{"song_id":"` + song + `"}`,
		"artist":        `{"artist_id":"` + f.artistID("virtua") + `"}`,
		"switch":        `{"similar_songs":false}`,
	} {
		require.NotEmpty(t, s.refused(http.StatusBadRequest, http.MethodPut, path, body), name)
	}
	// Nor does another sort of station take a song.
	other := s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": "Playlist", "playlist_ids": []string{list}})
	require.NotContains(t, other, "song")
	s.refused(http.StatusBadRequest, http.MethodPut, "/api/stations/"+other["id"].(string), `{"song_id":"`+song+`"}`)
}

func TestSongStationListings(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Techno Song", "Virtua", "", 0)
	near := f.songs("near", "Akraa", 3)
	f.neighbours(song, near...)
	for _, id := range append(near, song) {
		f.genre(id, "techno")
	}
	f.playlist("list", 30, "techno")
	f.syncArtists()
	suggested := s.send(http.MethodGet, "/api/stations/suggestions", "").Body.String()
	id := s.songStation(song)["id"].(string)
	require.Equal(t, suggested, s.send(http.MethodGet, "/api/stations/suggestions", "").Body.String())

	// It has songs of one genre, and still is on no genre page.
	browse := func(node string) []string {
		return listed(s.do(http.StatusOK, http.MethodGet, "/api/browse?node="+node, nil), "items", "id")
	}
	require.Equal(t, []string{"station:" + id}, browse("stations"))
	for _, node := range []string{"genres", "genre:techno", "playlists", "recent"} {
		require.Empty(t, browse(node), node)
	}
	require.NoError(t, f.h.listening.Record(f.ctx, s.user.ID, song, id))
	require.Equal(t, []string{"station:" + id}, browse("recent"))

	// Asked for by voice, a station named after a song comes after all others,
	// unless the user says its whole name.
	search := func(q string) []string {
		return listed(s.do(http.StatusOK, http.MethodGet, "/api/search/stations?q="+url.QueryEscape(q), nil), "results", "station_id")
	}
	require.Equal(t, []string{id}, search("techno"))
	artist := s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"artist_id": f.artistID("akraa"), "name": "Akraa"})["id"].(string)
	require.Equal(t, []string{artist}, search("akraa"), "not for a song by the artist on it")
	list := s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": "Mix", "playlist_ids": []string{f.one(`SELECT id::text FROM playlists`)}})["id"].(string)
	require.Equal(t, []string{list, id}, search("techno"))
	require.Equal(t, id, search("play techno song")[0])

	// The cover is the song's, from any copy, never that of a similar song.
	worse := f.song("song.mp3", "Techno Song", "Virtua", "", 0)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worse, song)
	_, music := useFakeCovers(f)
	for i := range near {
		retag(t, filepath.Join(music, fmt.Sprintf("near-%d", i)), "cover")
	}
	require.Equal(t, http.StatusNoContent, s.send(http.MethodGet, "/api/stations/"+id+"/cover", "").Code)
	retag(t, filepath.Join(music, "song.mp3"), "cover")
	require.Equal(t, testffmpeg.JPEG, s.send(http.MethodGet, "/api/stations/"+id+"/cover", "").Body.String())
}

// A station is for a song, whichever file is its best copy.
func TestSongStationFollowsTheCopies(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	one, two := f.song("one", "Song", "Virtua", "", 0), f.song("two", "Song (Live)", "Virtua", "", 0)
	nearOne, nearTwo := f.songs("near-one", "", 3), f.songs("near-two", "", 4)
	f.neighbours(one, nearOne...)
	f.neighbours(two, nearTwo...)
	first, second := s.songStation(one)["id"].(string), s.songStation(two)["id"].(string)
	require.NotEqual(t, first, second)

	// The two turn out to be one song. Both stations stay, and play it.
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, one, two)
	f.exec(`DELETE FROM song_neighbour_lists WHERE song_id = $1::uuid`, one)
	require.Equal(t, two, s.station(first)["song"].(map[string]any)["id"], "at once")
	require.Equal(t, two, s.queue(first)[0]["id"])
	f.syncSongStations()
	want := slices.Concat([]string{two}, nearTwo)
	require.Equal(t, want, idsOf(s.queue(first)))
	require.Equal(t, want, idsOf(s.queue(second)))
	require.Equal(t, first, s.songStation(one)["id"], "the older one")
	require.Equal(t, first, s.songStation(two)["id"])
	require.Equal(t, 2, s.stationCount())

	// Split again, each goes with the file it was made from.
	f.exec(`DELETE FROM track_copies`)
	f.neighbours(one, nearOne...)
	f.syncSongStations()
	require.Equal(t, slices.Concat([]string{one}, nearOne), idsOf(s.queue(first)))
	require.Equal(t, want, idsOf(s.queue(second)))
	require.Equal(t, first, s.songStation(one)["id"])
	require.Equal(t, second, s.songStation(two)["id"])
}

// A song that leaves the library leaves a station that still plays what it
// played after it, and takes its place again when it returns.
func TestSongStationWithoutItsSong(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob := f.signIn("alice", false), f.signIn("bob", false)
	song := f.song("song", "Song (Radio Edit)", "Virtua", "", 0)
	near := f.songs("near", "", 4)
	f.neighbours(song, near...)
	f.syncArtists()
	id := alice.songStation(song)["id"].(string)

	f.exec(`DELETE FROM tracks WHERE id = ANY($1::uuid[])`, []string{song, near[1]})
	left := []string{near[0], near[2], near[3]}
	for range 2 { // before and after a run
		require.Equal(t, left, idsOf(alice.queue(id)))
		st := alice.station(id)
		require.Equal(t, "Song (Radio Edit)", st["name"])
		require.Equal(t, fields{"id": song, "title": "Song (Radio Edit)", "artist": "Virtua", "in_library": false}, st["song"])
		f.syncSongStations()
	}
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodGet, "/api/stations/"+id+"/cover", "").Code)
	require.Equal(t, id, alice.songStation(song)["id"], "a client that still shows the song finds it")
	require.Equal(t, "This song is not in the library.", bob.refused(400, http.MethodPost, "/api/stations", `{"song_id":"`+song+`"}`))
	alice.do(http.StatusOK, http.MethodPut, "/api/stations/"+id, fields{"name": "Mine"})

	// Another song with that title is not the song, nor is another version.
	f.song("other", "Song", "Someone", "", 0)
	f.song("remix", "Song (Akraa Remix)", "Virtua", "", 0)
	longer := f.song("longer", "Song", "Virtua", "", 0)
	f.exec(`UPDATE tracks SET duration_seconds = 300 WHERE id = $1::uuid`, longer)
	f.syncSongStations()
	require.Equal(t, false, alice.station(id)["song"].(map[string]any)["in_library"])

	// It returns as another file.
	back := f.song("back", "Song", "Virtua; Guest", "", 0)
	f.exec(`UPDATE tracks SET duration_seconds = 201.5 WHERE id = $1::uuid`, back)
	f.neighbours(back, near[2], near[3])
	require.Equal(t, id, alice.songStation(back)["id"], "before the pipeline ran")
	require.Equal(t, 1, alice.stationCount())
	f.exec(`UPDATE stations SET song_track_id = $1::uuid`, song)
	f.syncSongStations()
	require.Equal(t, []string{back, near[2], near[3]}, idsOf(alice.queue(id)))
	st := alice.station(id)
	require.Equal(t, "Mine", st["name"])
	require.Equal(t, fields{"id": back, "title": "Song", "artist": "Virtua; Guest", "in_library": true}, st["song"])
	require.Equal(t, id, alice.songStation(back)["id"])
}

// During a new analysis a song has no list for a while, or an empty one. Its
// station plays on with what it had.
func TestSongStationKeepsItsSongsWithoutAList(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	near := f.songs("near", "", 4)
	f.neighbours(song, near...)
	id := s.songStation(song)["id"].(string)
	want := append([]string{song}, near...)

	f.exec(`DELETE FROM song_neighbour_lists`)
	require.Zero(t, f.syncSongStations())
	require.Equal(t, want, idsOf(s.queue(id)))
	require.Equal(t, id, s.songStation(song)["id"])
	f.neighbours(song)
	require.Zero(t, f.syncSongStations())
	require.Equal(t, want, idsOf(s.queue(id)))
	f.exec(`DELETE FROM song_neighbour_lists`)
	f.neighbours(song, near[1])
	require.Equal(t, 1, f.syncSongStations())
	require.Equal(t, []string{song, near[1]}, idsOf(s.queue(id)))
}

// The pipeline brings the stations in line after the lists.
func TestPipelineSyncsSongStations(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	near := f.songs("near", "", 3)
	f.sounds(song, 0)
	f.sounds(near[0], 20)
	f.runPipeline()
	id := s.songStation(song)["id"].(string)
	require.Equal(t, []string{song, near[0]}, idsOf(s.queue(id)))
	f.sounds(near[1], 10)
	f.sounds(near[2], 60) // near the second, not near the song
	f.runPipeline()
	require.Equal(t, []string{song, near[1], near[0], near[2]}, idsOf(s.queue(id)))
}

func TestSongStationMigration(t *testing.T) {
	pool, migrateTo := testdb.NewPoolAt(t, 44)
	exec := func(sql string, args ...any) error {
		_, err := pool.Exec(t.Context(), sql, args...)
		return err
	}
	require.NoError(t, exec(`INSERT INTO users (username, password_hash) VALUES ('u', 'x')`))
	require.NoError(t, exec(`INSERT INTO stations (name, user_id) SELECT 'Other', id FROM users`))
	for range 2 {
		migrateTo(45)
		insert := `INSERT INTO stations (name, user_id, song_track_id, song_title, all_playlists) SELECT 'Song', id, uuid_generate_v4(), 'Song', $1 FROM users`
		require.NoError(t, exec(insert, false))
		require.Error(t, exec(insert, true), "a song station has no playlists")
		require.Error(t, exec(`INSERT INTO stations (name, song_track_id, song_title) VALUES ('Song', uuid_generate_v4(), 'Song')`), "it is personal")
		migrateTo(44)
		var names string
		require.NoError(t, pool.QueryRow(t.Context(), `SELECT string_agg(name, ',') FROM stations`).Scan(&names))
		require.Equal(t, "Other", names)
	}
}
