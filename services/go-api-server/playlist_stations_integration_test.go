//go:build integration

package main

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/testutil/testdb"
	"ownwave/api/internal/testutil/testffmpeg"
)

func idIn(path string) string { return path[strings.LastIndex(path, "/")+1:] }

// playlistStation makes the user's station of the playlist at this path.
func (s *session) playlistStation(path string) string {
	s.f.t.Helper()
	return s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"personal_playlist_id": idIn(path)})["id"].(string)
}

// split returns the songs of a station that are on its playlist and the
// similar ones, each sorted, after checking that every answer counts the same.
func (s *session) split(stationID string) (own, similar []string) {
	s.f.t.Helper()
	own, similar = []string{}, []string{}
	for _, t := range s.queue(stationID) {
		if t["similar"] == true {
			similar = append(similar, t["id"].(string))
		} else {
			own = append(own, t["id"].(string))
		}
	}
	slices.Sort(own)
	slices.Sort(similar)
	st := s.station(stationID)
	require.EqualValues(s.f.t, len(own), st["playlist_track_count"])
	require.EqualValues(s.f.t, len(similar), st["similar_track_count"])
	return own, similar
}

func (s *session) put(stationID string, body fields) map[string]any {
	s.f.t.Helper()
	return s.do(http.StatusOK, http.MethodPut, "/api/stations/"+stationID, body)
}

const emptyPlaylist = "This playlist is empty. Add songs to it, then start its station."

func TestCreatePlaylistStation(t *testing.T) {
	f := newStationsFixture(t)
	alice, admin := f.signIn("alice", false), f.signIn("admin", true)
	songs := f.songs("song", "", 2)
	near := f.songs("near", "", 3)
	f.neighbours(songs[0], near...)
	f.syncArtists()
	list := alice.newList("Road trip", songs...)

	// It looks like a custom station to clients that do not know it: every
	// field they require is there.
	mine := alice.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"personal_playlist_id": strings.ToUpper(idIn(list))})
	id := mine["id"].(string)
	require.NotEmpty(t, mine["updated_at"])
	delete(mine, "updated_at")
	require.Equal(t, map[string]any{
		"id": id, "name": "Road trip", "shared": false, "kind": "custom", "all_playlists": false,
		"playlist_ids": []any{}, "genres": []any{}, "main_genres": []any{}, "enhance": true, "track_count": 5.0,
		"personal_playlist": map[string]any{"id": idIn(list), "name": "Road trip"},
		"similar_songs":     true, "playlist_track_count": 2.0, "similar_track_count": 3.0,
	}, mine)

	// Again: the same station, unchanged, whatever else the request says.
	again := alice.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"personal_playlist_id": idIn(list), "name": "Other", "similar_songs": false})
	delete(again, "updated_at")
	require.Equal(t, mine, again)
	require.Equal(t, 1, alice.stationCount())

	// Each playlist has its own, also one with the same name. An admin's is
	// personal too.
	other := alice.newList("Road trip", songs[0])
	require.NotEqual(t, id, alice.playlistStation(other))
	admins := admin.do(http.StatusCreated, http.MethodPost, "/api/stations",
		fields{"personal_playlist_id": idIn(admin.newList("Mine", songs[0])), "name": " My own name ", "similar_songs": false})
	require.Equal(t, false, admins["shared"])
	require.Equal(t, "My own name", admins["name"])
	require.Equal(t, false, admins["similar_songs"])
	require.Equal(t, 1.0, admins["track_count"])
	require.Equal(t, 2, alice.stationCount())

	fresh := idIn(alice.newList("Fresh", songs...))
	spotify := f.playlist("list", 3, "techno")
	for name, more := range map[string]string{
		"with playlists":     `"playlist_ids":["` + spotify + `"]`,
		"with all playlists": `"all_playlists":true`,
		"with genres":        `"genres":["techno"]`,
		"with an artist":     `"artist_id":"` + f.artistID("artist of song-0") + `"`,
		"with a song":        `"song_id":"` + songs[0] + `"`,
		"empty name":         `"name":" "`,
	} {
		t.Log(name)
		alice.refused(http.StatusBadRequest, http.MethodPost, "/api/stations", `{"personal_playlist_id":"`+fresh+`",`+more+`}`)
	}
	alice.refused(http.StatusBadRequest, http.MethodPost, "/api/stations", `{"personal_playlist_id":""}`)
	require.Equal(t, 2, alice.stationCount())
}

func TestCreatePlaylistStationRefused(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	list := alice.newList("Secret", f.songs("song", "", 1)...)
	alice.playlistStation(list)
	body := func(id string) string { return `{"personal_playlist_id":"` + id + `"}` }

	require.Equal(t, emptyPlaylist, bob.refused(http.StatusConflict, http.MethodPost, "/api/stations", body(idIn(bob.newList("Empty")))))
	// The playlist of somebody else is one that does not exist.
	unknown := bob.refused(http.StatusNotFound, http.MethodPost, "/api/stations", body(uuid.NewString()))
	require.Equal(t, "playlist not found", unknown)
	for _, s := range []*session{bob, admin} {
		require.Equal(t, unknown, s.refused(http.StatusNotFound, http.MethodPost, "/api/stations", body(idIn(list))))
	}
	// Nor is a Spotify playlist one of the user's own.
	require.Equal(t, unknown, alice.refused(http.StatusNotFound, http.MethodPost, "/api/stations", body(f.playlist("list", 3, "techno"))))
	require.Equal(t, 0, bob.stationCount())
}

func TestCreatePlaylistStationAtOnce(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	list := alice.newList("List", f.songs("song", "", 3)...)
	recs := make([]*httptest.ResponseRecorder, 8)
	var wg sync.WaitGroup
	for i := range recs {
		wg.Go(func() {
			recs[i] = alice.send(http.MethodPost, "/api/stations", `{"personal_playlist_id":"`+idIn(list)+`"}`)
		})
	}
	wg.Wait()
	first := decode[map[string]any](t, recs[0])["id"]
	for _, rec := range recs {
		require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
		require.Equal(t, first, decode[map[string]any](t, rec)["id"])
	}
	require.Equal(t, 1, alice.stationCount())
}

func TestSongsOfAPlaylistStation(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	song := f.song("song", "Song", "Virtua", "Album", 1)
	copyOf := f.song("song.mp3", "Song", "Virtua", "Best Of", 1)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, copyOf, song)
	edit := f.song("edit", "Song (Extended Mix)", "Virtua", "Single", 1)
	notAnalysed := f.song("raw", "Raw", "Akraa", "Album", 2)
	near := f.songs("near", "", 60)
	f.neighbours(song, append([]string{edit}, near[:25]...)...) // only the first 20 count
	f.neighbours(edit, append([]string{song}, near[10:35]...)...)
	f.syncArtists()

	// A song is there once, however often it is on the playlist and through
	// whichever copy. Two edits are two songs: the user put both there. One that
	// was never analysed plays, and brings no similar songs.
	list := alice.newList("List", song, notAnalysed, edit)
	alice.add(list, []string{song, copyOf}, fields{"allow_duplicates": true})
	st := alice.playlistStation(list)
	own, similar := alice.split(st)
	require.Equal(t, sortedIDs(song, edit, notAnalysed), own)
	// What both lead to and what only one does, less what is on the playlist.
	require.Equal(t, sortedIDs(near[:29]...), similar)

	// The copy alone stands for the song, and the station plays the best one.
	only := alice.playlistStation(alice.newList("Copy", copyOf))
	own, similar = alice.split(only)
	require.Equal(t, []string{song}, own)
	require.Equal(t, sortedIDs(append([]string{edit}, near[:19]...)...), similar, "a playlist of one song has 20 similar ones")

	// None of them is analysed: the station plays the playlist.
	own, similar = alice.split(alice.playlistStation(alice.newList("Raw", notAnalysed)))
	require.Equal(t, []string{notAnalysed}, own)
	require.Empty(t, similar)
}

// The number of similar songs goes by ADR 0009: as many as there are songs on
// the playlist, or enough for 40.
func TestHowManySimilarSongsAPlaylistStationHas(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs, near := f.songs("song", "", 45), f.songs("near", "", 100)
	for i, song := range songs {
		// The first song on every list is the same one, so it is always chosen.
		f.neighbours(song, near[0], near[1+i*2], near[2+i*2])
	}
	f.syncArtists()
	few, many := alice.playlistStation(alice.newList("Few", songs[:15]...)), alice.playlistStation(alice.newList("Many", songs...))
	own, similar := alice.split(few)
	require.Len(t, own, 15)
	require.Len(t, similar, 25)
	require.Contains(t, similar, near[0])
	own, similar = alice.split(many)
	require.Len(t, own, 45)
	require.Len(t, similar, 45)
	require.Contains(t, similar, near[0])
}

// The similar songs of a long playlist come from 200 of its songs, the same
// ones each time.
func TestSimilarSongsOfALongPlaylist(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs, near := f.songs("song", "", 203), f.songs("near", "", 203)
	for i, song := range songs {
		f.neighbours(song, near[i])
	}
	f.syncArtists()
	list := alice.newList("Long", songs...)
	id := alice.playlistStation(list)
	st := alice.do(http.StatusOK, http.MethodGet, "/api/stations/"+id, nil)
	require.EqualValues(t, 203, st["playlist_track_count"])
	require.EqualValues(t, 200, st["similar_track_count"])

	lead := slices.Clone(songs)
	slices.Sort(lead)
	want := []string{}
	for _, song := range lead[:200] {
		want = append(want, near[slices.Index(songs, song)])
	}
	// A page has 100 of each.
	page, got := alice.queue(id), []string{}
	require.Len(t, page, 200)
	for _, s := range page {
		if s["similar"] == true {
			got = append(got, s["id"].(string))
		}
	}
	require.Len(t, got, 100)
	require.Subset(t, want, got)
}

func TestPlaylistStationTakesTurns(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs, near := f.songs("song", "", 4), f.songs("near", "", 10)
	f.neighbours(songs[0], near...)
	f.syncArtists()
	st := alice.playlistStation(alice.newList("List", songs...))
	turns := func() (out string) {
		for _, s := range alice.queue(st) {
			if s["similar"] == true {
				out += "s"
			} else {
				out += "p"
			}
		}
		return out
	}
	require.Equal(t, "pspspsps"+"ssssss", turns())

	// What was heard on the station has its turn after the others of its sort.
	alice.playOn(st, songs[2], 90)
	alice.playOn(st, near[4], 60)
	require.Equal(t, "pspspsps"+"ssssss", turns())
	queue := idsOf(alice.queue(st))
	require.Equal(t, songs[2], queue[6])
	require.Equal(t, near[4], queue[13])
}

func TestPlaylistStationWithoutSimilarSongs(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs, near := f.songs("song", "", 2), f.songs("near", "", 3)
	f.neighbours(songs[0], near...)
	f.syncArtists()
	st := alice.playlistStation(alice.newList("List", songs...))

	off := alice.put(st, fields{"similar_songs": false})
	require.Equal(t, false, off["enhance"], "the button of installed apps shows the same")
	own, similar := alice.split(st)
	require.Equal(t, sortedIDs(songs...), own)
	require.Empty(t, similar)

	// The Enhance button of installed apps switches them too.
	require.Equal(t, true, alice.put(st, fields{"enhance": true})["similar_songs"])
	_, similar = alice.split(st)
	require.Equal(t, sortedIDs(near...), similar)
	require.Equal(t, false, alice.put(st, fields{"enhance": true, "similar_songs": false})["similar_songs"])
}

func TestPlaylistStationBansAndHides(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs, near := f.songs("song", "", 3), f.songs("near", "", 30)
	f.neighbours(songs[0], near[:10]...)
	f.neighbours(songs[1], near[10:20]...)
	f.syncArtists()
	list := alice.newList("List", songs...)
	st := alice.playlistStation(list)

	// A song that is banned or hidden goes, and no other takes its place. A
	// banned song stays on the playlist, and so do the songs like it here.
	alice.ban(songs[0])
	alice.ban(near[3])
	alice.hide(st, songs[2])
	alice.hide(st, near[12])
	own, similar := alice.split(st)
	require.Equal(t, []string{songs[1]}, own)
	require.Equal(t, sortedIDs(slices.Concat(near[:3], near[4:12], near[13:20])...), similar)
	require.Len(t, alice.entries(list), 3, "the playlist keeps them")

	// Hidden here is not hidden on the user's other stations.
	other := alice.playlistStation(alice.newList("Other", songs[2]))
	own, _ = alice.split(other)
	require.Equal(t, []string{songs[2]}, own)

	// All of the playlist is off: what is left plays, and nothing fails.
	alice.ban(songs[1])
	own, similar = alice.split(st)
	require.Empty(t, own)
	require.Len(t, similar, 18)
	alice.put(st, fields{"similar_songs": false})
	require.Empty(t, alice.queue(st))
}

func TestPlaylistStationFollowsItsPlaylist(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs, near := f.songs("song", "", 3), f.songs("near", "", 6)
	for i, song := range songs {
		f.neighbours(song, near[i*2], near[i*2+1])
	}
	f.syncArtists()
	list := alice.newList("List", songs[0])
	st := alice.playlistStation(list)
	plays := func(n ...int) {
		t.Helper()
		wantOwn, wantSimilar := []string{}, []string{}
		for _, i := range n {
			wantOwn, wantSimilar = append(wantOwn, songs[i]), append(wantSimilar, near[i*2], near[i*2+1])
		}
		own, similar := alice.split(st)
		require.Equal(t, sortedIDs(wantOwn...), own)
		require.Equal(t, sortedIDs(wantSimilar...), similar)
	}
	changed := func() string { return alice.station(st)["updated_at"].(string) }
	plays(0)

	// Each change counts with the next answer. updated_at says so to a phone that
	// has the station downloaded.
	before := changed()
	alice.add(list, songs[1:], nil)
	plays(0, 1, 2)
	require.NotEqual(t, before, changed())
	before = changed()
	alice.remove(list, alice.entries(list)[1].id)
	plays(0, 2)
	require.NotEqual(t, before, changed())
	// A similar song that is put on the playlist is one of its songs.
	alice.add(list, near[:1], nil)
	own, similar := alice.split(st)
	require.Equal(t, sortedIDs(songs[0], songs[2], near[0]), own)
	require.Equal(t, sortedIDs(near[1], near[4], near[5]), similar)

	// A file that leaves the library takes its entry along.
	f.exec(`DELETE FROM tracks WHERE id = ANY($1::uuid[])`, []string{songs[2], near[0]})
	own, similar = alice.split(st)
	require.Equal(t, songs[:1], own)
	require.Equal(t, near[1:2], similar)

	// An empty playlist: the station stays and plays nothing, until there are
	// songs again.
	alice.remove(list, alice.entries(list)[0].id)
	plays()
	require.Equal(t, st, alice.playlistStation(list), "starting it again gives the same station")
	alice.add(list, songs[1:2], nil)
	plays(1)
}

func TestPlaylistStationName(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	list := alice.newList("One", f.songs("song", "", 1)...)
	st := alice.playlistStation(list)
	rename := func(name string) {
		alice.do(http.StatusOK, http.MethodPut, list, fields{"name": name})
	}
	named := func(name, playlist string) {
		t.Helper()
		got := alice.station(st)
		require.Equal(t, name, got["name"])
		require.Equal(t, playlist, got["personal_playlist"].(map[string]any)["name"])
	}

	// It is called as its playlist is, now and later. Switching similar songs
	// does not change that, nor does an editor that sends the name it showed.
	rename("Two")
	named("Two", "Two")
	alice.put(st, fields{"similar_songs": false})
	alice.put(st, fields{"name": "Two", "similar_songs": true})
	rename("Three")
	named("Three", "Three")

	// A name that the user gave it stays.
	alice.put(st, fields{"name": "Mine"})
	rename("Four")
	named("Mine", "Four")
	alice.put(st, fields{"enhance": false})
	named("Mine", "Four")
	// The playlist's name is no name of its own.
	alice.put(st, fields{"name": " Four "})
	rename("Five")
	named("Five", "Five")

	// The list of stations is in the order of the names that show.
	other := alice.playlistStation(alice.newList("Alpha", f.songs("other", "", 1)...))
	names := func() (out []string) {
		for _, s := range alice.do(http.StatusOK, http.MethodGet, "/api/stations", nil)["stations"].([]any) {
			out = append(out, s.(map[string]any)["name"].(string))
		}
		return out
	}
	require.Equal(t, []string{"Alpha", "Five"}, names())
	rename("Aaa")
	require.Equal(t, []string{"Aaa", "Alpha"}, names())
	require.NotEqual(t, st, other)
}

// The editor of an installed app offers Spotify playlists and genres on it.
func TestPlaylistStationStaysOne(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.songs("song", "", 2)
	list, other := alice.newList("List", songs[0]), alice.newList("Other", songs[1])
	st := alice.playlistStation(list)
	spotify := f.playlist("list", 3, "techno")
	before := alice.station(st)
	for _, body := range []string{
		`{"name":"New","all_playlists":false,"playlist_ids":["` + spotify + `"],"genres":[],"enhance":true}`,
		`{"name":"New","all_playlists":true,"playlist_ids":[],"genres":[],"enhance":true}`,
		`{"name":"New","genres":["techno"]}`,
	} {
		require.Equal(t, "This station plays one of your own playlists. Only its name and similar songs change.",
			alice.refused(http.StatusBadRequest, http.MethodPut, "/api/stations/"+st, body))
	}
	alice.refused(http.StatusBadRequest, http.MethodPut, "/api/stations/"+st, `{"personal_playlist_id":"`+idIn(other)+`"}`)
	alice.refused(http.StatusBadRequest, http.MethodPut, "/api/stations/"+st, `{"artist_id":"`+uuid.NewString()+`"}`)
	alice.refused(http.StatusBadRequest, http.MethodPut, "/api/stations/"+st, `{"song_id":"`+songs[0]+`"}`)
	require.Equal(t, before, alice.station(st))
	// Without a choice of playlists it is a rename.
	require.Equal(t, "New", alice.put(st, fields{"name": "New", "all_playlists": false, "playlist_ids": []string{}, "genres": []string{}, "enhance": true})["name"])

	// Deleting the station leaves the playlist, and it can be made again.
	alice.do(http.StatusNoContent, http.MethodDelete, "/api/stations/"+st, nil)
	require.Len(t, alice.entries(list), 1)
	require.NotEqual(t, st, alice.playlistStation(list))

	// Another station does not become one either.
	f.syncArtists()
	artist := alice.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"artist_id": f.artistID("artist of song-0")})["id"].(string)
	alice.refused(http.StatusBadRequest, http.MethodPut, "/api/stations/"+artist, `{"personal_playlist_id":"`+idIn(other)+`"}`)
}

func TestDeletingAPlaylistDeletesItsStation(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.songs("song", "", 3)
	list, other := alice.newList("List", songs...), alice.newList("Other", songs...)
	st, kept := alice.playlistStation(list), alice.playlistStation(other)
	alice.playOn(st, songs[0], 10)
	alice.playOn(kept, songs[0], 5)
	alice.hide(st, songs[1])
	alice.hide(kept, songs[1])

	alice.do(http.StatusNoContent, http.MethodDelete, list, nil)
	require.Equal(t, 1, alice.stationCount())
	alice.station(kept)
	for _, path := range []string{"", "/queue", "/cover", "/hidden-tracks"} {
		require.Equal(t, "station not found", alice.refused(http.StatusNotFound, http.MethodGet, "/api/stations/"+st+path, ""))
	}
	// What was heard stays in the history, without the station.
	require.Equal(t, "2 1", f.one(`SELECT COUNT(*) || ' ' || COUNT(station_id) FROM listening_history`))
	require.Equal(t, "1", f.one(`SELECT COUNT(*)::text FROM station_hidden_tracks`))
	require.Equal(t, kept, alice.do(http.StatusOK, http.MethodGet, "/api/browse?node=recent", nil)["items"].([]any)[0].(map[string]any)["station_id"])

	// A player that still has its songs goes on reporting them.
	alice.played(songs[2], fields{"station_id": st})
	require.Equal(t, "3 1", f.one(`SELECT COUNT(*) || ' ' || COUNT(station_id) FROM listening_history`))
	alice.refused(http.StatusNotFound, http.MethodPost, "/api/stations/"+st+"/hidden-tracks", `{"track_id":"`+songs[0]+`"}`)
	require.Equal(t, "playlist not found", alice.refused(http.StatusNotFound, http.MethodPost, "/api/stations", `{"personal_playlist_id":"`+idIn(list)+`"}`))
}

func TestPlaylistStationsArePrivate(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	songs := f.songs("song", "", 2)
	f.syncArtists()
	list := alice.newList("Xylophone secret", songs...)
	st := alice.playlistStation(list)
	alice.playOn(st, songs[0], 10)

	path := "/api/stations/" + st
	for _, s := range []*session{bob, admin} {
		for _, call := range [][3]string{
			{http.MethodGet, path}, {http.MethodGet, path + "/queue"}, {http.MethodGet, path + "/cover"}, {http.MethodGet, path + "/hidden-tracks"},
			{http.MethodPut, path, `{"name":"Mine now"}`}, {http.MethodDelete, path},
			{http.MethodPost, path + "/hidden-tracks", `{"track_id":"` + songs[0] + `"}`},
			{http.MethodDelete, path + "/hidden-tracks/" + songs[0]},
		} {
			unknown := s.refused(http.StatusNotFound, call[0], strings.Replace(call[1], st, uuid.NewString(), 1), call[2])
			require.Equal(t, unknown, s.refused(http.StatusNotFound, call[0], call[1], call[2]))
		}
		for _, path := range []string{
			"/api/stations", "/api/browse?node=stations", "/api/browse?node=recent", "/api/browse?node=playlists", "/api/browse?node=genres",
			"/api/search/stations?q=xylophone", "/api/search?q=xylophone", "/api/playlists", "/api/personal-playlists",
		} {
			rec := s.send(http.MethodGet, path, "")
			require.Equal(t, http.StatusOK, rec.Code, path)
			require.NotContains(t, rec.Body.String(), st, path)
			require.NotContains(t, rec.Body.String(), "Xylophone", path)
		}
	}
	for _, path := range []string{"/api/admin/stations", "/api/admin/genre-stations", "/api/admin/station-suggestions"} {
		require.NotContains(t, admin.send(http.MethodGet, path, "").Body.String(), "Xylophone", path)
	}
	require.Equal(t, "Xylophone secret", alice.station(st)["name"])
}

// Nothing that works with Spotify playlists knows of it, and the other sorts
// of station play what they did.
func TestPlaylistStationLeavesTheOthersAlone(t *testing.T) {
	f := newStationsFixture(t)
	alice, admin := f.signIn("alice", false), f.signIn("admin", true)
	f.playlist("spotify", 30, "techno")
	f.refresh()
	all := admin.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": "Everything", "all_playlists": true})["id"].(string)
	mine := f.songs("mine", "", 3)
	f.syncArtists()
	answers := func() (out []string) {
		for _, path := range []string{"/api/stations/genres?all_playlists=true", "/api/playlists", "/api/browse?node=playlists", "/api/browse?node=genres"} {
			out = append(out, alice.send(http.MethodGet, path, "").Body.String())
		}
		return append(out, admin.send(http.MethodGet, "/api/admin/station-suggestions", "").Body.String())
	}
	before, pool := answers(), sortedIDs(idsOf(alice.queue(all))...)
	require.Len(t, pool, 30)

	st := alice.playlistStation(alice.newList("Techno", mine...))
	require.Equal(t, before, answers())
	require.Equal(t, pool, sortedIDs(idsOf(alice.queue(all))...))
	own, _ := alice.split(st)
	require.Equal(t, sortedIDs(mine...), own)

	// It is with the user's own stations, for Android Auto too.
	items := alice.do(http.StatusOK, http.MethodGet, "/api/browse?node=stations", nil)["items"].([]any)
	last := items[len(items)-1].(map[string]any)
	require.Equal(t, st, last["station_id"])
	require.Equal(t, "Techno", last["title"])
	require.Equal(t, "3 tracks", last["subtitle"])
	// Asked for by a name that two have, the one for everybody still comes first.
	for range 5 {
		found := alice.do(http.StatusOK, http.MethodGet, "/api/search/stations?q=play+techno", nil)["results"].([]any)
		require.NotEqual(t, st, found[0].(map[string]any)["station_id"])
		require.Equal(t, st, found[1].(map[string]any)["station_id"])
	}
}

func TestPlaylistStationCover(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.songs("song", "", 3)
	f.neighbours(songs[0], songs[2])
	list := alice.newList("List", songs[0], songs[1])
	st := alice.playlistStation(list)
	_, music := useFakeCovers(f)
	cover := func() *httptest.ResponseRecorder { return alice.send(http.MethodGet, "/api/stations/"+st+"/cover", "") }

	// Not that of a similar song.
	retag(t, filepath.Join(music, "song-2"), "cover")
	require.Equal(t, http.StatusNoContent, cover().Code)
	// The playlist's: that of its first song that has one.
	retag(t, filepath.Join(music, "song-1"), "cover")
	require.Equal(t, testffmpeg.JPEG, cover().Body.String())
	require.Equal(t, alice.send(http.MethodGet, list+"/cover", "").Header()["Cache-Control"], cover().Header()["Cache-Control"])
	alice.remove(list, alice.entries(list)[1].id)
	require.Equal(t, http.StatusNoContent, cover().Code)
}

func TestPlaylistStationsMigration(t *testing.T) {
	pool, migrateTo := testdb.NewPoolAt(t, 49)
	one := func(sql string, args ...any) (v string) {
		t.Helper()
		require.NoError(t, pool.QueryRow(t.Context(), sql, args...).Scan(&v))
		return v
	}
	user := one(`INSERT INTO users (username, password_hash) VALUES ('u', 'x') RETURNING id::text`)
	list := one(`INSERT INTO personal_playlists (user_id, name) VALUES ($1::uuid, 'List') RETURNING id::text`, user)
	one(`INSERT INTO stations (user_id, name) VALUES ($1::uuid, 'Own') RETURNING id::text`, user)
	one(`INSERT INTO stations (user_id, name, personal_playlist_id) VALUES ($1::uuid, 'List', $2::uuid) RETURNING id::text`, user, list)

	// Down takes the stations along, which the version before could not play,
	// and nothing else. Then up again.
	migrateTo(48)
	require.Equal(t, "Own", one(`SELECT string_agg(name, ',') FROM stations`))
	require.Equal(t, "1", one(`SELECT COUNT(*)::text FROM personal_playlists`))
	migrateTo(49)
	one(`INSERT INTO stations (user_id, name, personal_playlist_id) VALUES ($1::uuid, 'List', $2::uuid) RETURNING id::text`, user, list)
	for name, sql := range map[string]string{
		"a second one":   `INSERT INTO stations (user_id, name, personal_playlist_id) VALUES ($1::uuid, 'List', $2::uuid)`,
		"a shared one":   `UPDATE stations SET user_id = NULL WHERE user_id = $1::uuid AND personal_playlist_id = $2::uuid`,
		"with genres":    `UPDATE stations SET genres = '{techno}' WHERE user_id = $1::uuid AND personal_playlist_id = $2::uuid`,
		"with all lists": `UPDATE stations SET all_playlists = TRUE WHERE user_id = $1::uuid AND personal_playlist_id = $2::uuid`,
	} {
		_, err := pool.Exec(t.Context(), sql, user, list)
		require.Error(t, err, name)
	}
}
