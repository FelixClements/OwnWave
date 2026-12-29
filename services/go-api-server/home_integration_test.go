//go:build integration

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
)

// page is a Home as a test compares it.
type page struct {
	newUser bool
	types   []string
	items   map[string][]fields
	text    string
}

func (s *session) home() page {
	s.f.t.Helper()
	rec := s.send(http.MethodGet, "/api/home", "")
	require.Equal(s.f.t, http.StatusOK, rec.Code, rec.Body.String())
	var body struct {
		NewUser  *bool `json:"new_user"`
		Sections []struct {
			Type, Title string
			Items       []fields
		}
	}
	require.NoError(s.f.t, json.Unmarshal(rec.Body.Bytes(), &body))
	require.NotNil(s.f.t, body.NewUser)
	require.NotNil(s.f.t, body.Sections)
	p := page{newUser: *body.NewUser, types: []string{}, items: map[string][]fields{}, text: rec.Body.String()}
	for _, section := range body.Sections {
		require.NotEmpty(s.f.t, section.Title)
		require.NotEmpty(s.f.t, section.Items, section.Type)
		p.types = append(p.types, section.Type)
		p.items[section.Type] = section.Items
	}
	return p
}

// titles are those of the items of a section, none if it is not there.
func (p page) titles(section string) []string {
	out := []string{}
	for _, item := range p.items[section] {
		out = append(out, item["title"].(string))
	}
	return out
}

// from records a listen to something the user started.
func (s *session) from(sort, id, song string, ago time.Duration, seconds float64) {
	s.f.t.Helper()
	s.f.exec(`INSERT INTO listens (id, user_id, track_id, started_at, seconds_heard, end_reason, from_type, from_id)
		VALUES ($1::uuid, $2::uuid, $3::uuid, $4, $5, 'next', $6, NULLIF($7, '')::uuid)`,
		uuid.NewString(), s.user.ID, song, time.Now().Add(-ago), seconds, sort, id)
}

// finishesAll finishes each of these songs once, an hour ago.
func (s *session) finishesAll(songs ...string) {
	s.f.t.Helper()
	for _, id := range songs {
		s.finishes(id, "", time.Now().Add(-time.Hour))
	}
}

// makes creates a station of all playlists and returns its id.
func (s *session) makes(name string) string {
	s.f.t.Helper()
	return s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": name, "all_playlists": true})["id"].(string)
}

// added says how long ago these files came into the library.
func (f *stationsFixture) added(days int, tracks ...string) {
	f.t.Helper()
	f.exec(`UPDATE tracks SET created_at = NOW() - make_interval(days => $2) WHERE id = ANY($1::uuid[])`, tracks, days)
}

// genreStations makes them, as the pipeline does.
func (f *stationsFixture) genreStations() {
	f.t.Helper()
	_, err := f.h.stations.Refresh(f.ctx)
	require.NoError(f.t, err)
}

var allSections = []string{"jump_back_in", "made_for_you", "your_stations", "stations_to_try", "new_in_library", "genre_stations"}

// fullHome is a user whose Home has every section. No two of them need the same
// optional part of the database, for TestOneSectionOfHomeFails.
func fullHome(f *stationsFixture) *session {
	f.t.Helper()
	s, admin := f.signIn("listener", false), f.signIn("admin", true)
	f.playlist("Charts", 3, "")
	techno := f.songsOf("techno", "techno", 30)
	f.songsOf("house", "house", 30)
	often := f.songs("often", "Often", 12)
	f.exec(`UPDATE tracks SET created_at = NOW() - INTERVAL '90 days'`)
	f.song("fresh", "Fresh song", "Somebody", "Fresh", 1)
	f.syncArtists()
	f.genreStations()
	admin.makes("Shared station")
	own := s.makes("Own station")
	s.like(1, techno[:20]...)
	s.finishesAll(often[:5]...)
	f.makeDaily(time.Now())
	s.from("station", own, techno[0], time.Minute, 200)
	return s
}

func TestHomeHasItsSectionsInOrder(t *testing.T) {
	f := newStationsFixture(t)
	s := fullHome(f)
	home := s.home()
	require.False(t, home.newUser)
	require.Equal(t, allSections, home.types)
	require.Equal(t, []string{"Own station"}, home.titles("jump_back_in"))
	require.Equal(t, []string{"Techno daily mix"}, home.titles("made_for_you"))
	require.Equal(t, []string{"Own station", "Shared station"}, home.titles("your_stations"))
	require.Equal(t, []string{"Often"}, home.titles("stations_to_try"))
	require.Equal(t, []string{"Fresh"}, home.titles("new_in_library"))
	require.Equal(t, []string{"House & Disco", "Techno"}, home.titles("genre_stations"))

	// Nothing changes by itself, and an admin gets their own Home.
	require.Equal(t, home.text, s.home().text)
	admin := &session{f: f, router: s.router, user: auth.User{Username: "admin"}, token: f.login("admin")}
	require.Equal(t, []string{"your_stations", "new_in_library", "genre_stations"}, admin.home().types)
	require.Equal(t, []string{"Shared station"}, admin.home().titles("your_stations"))
	require.Equal(t, http.StatusUnauthorized, (&session{f: f, router: s.router}).send(http.MethodGet, "/api/home", "").Code)
}

func (f *stationsFixture) login(name string) string {
	f.t.Helper()
	token, _, _, err := f.h.auth.LoginDevice(f.ctx, name, "correct horse battery", "phone")
	require.NoError(f.t, err)
	return token
}

// A card has what is needed to show and play it. A station is the one that the
// other endpoints give.
func TestHomeCards(t *testing.T) {
	f := newStationsFixture(t)
	s := fullHome(f)
	song := f.song("listed", "Listed", "Listed artist", "Listed release", 1)
	f.added(90, song)
	f.exec(`UPDATE releases SET album_artist = 'Album artist' WHERE title = 'Listed release'`)
	charts := f.one(`SELECT id::text FROM playlists`)
	charted := f.one(`SELECT id::text FROM tracks WHERE path = '/m/Charts/0'`)
	f.syncArtists()
	list := s.newList("My list", song, charted)
	version := s.meta(list)["version"].(string)
	release, artist := f.releaseID("Listed release"), f.artistID("listed artist")
	s.from("release", release, song, 5*time.Second, 200)
	s.from("personal_playlist", idIn(list), song, 4*time.Second, 200)
	s.from("artist", artist, song, 3*time.Second, 200)
	s.from("playlist", charts, charted, 2*time.Second, 200)

	home := s.home()
	stations := map[string]any{}
	for _, st := range s.list() {
		stations[st["id"].(string)] = st
	}
	seen := 0
	for _, section := range home.types {
		for _, item := range home.items[section] {
			if item["type"] == "station" {
				require.Equal(t, stations[item["id"].(string)], item["station"], item["title"])
				seen++
			}
		}
	}
	require.Equal(t, 6, seen)

	require.Equal(t, []fields{
		{"type": "playlist", "id": charts, "title": "Charts", "has_cover": false, "song_count": 3.0},
		{"type": "artist", "id": artist, "title": "Listed artist", "song_count": 1.0},
		{"type": "personal_playlist", "id": idIn(list), "title": "My list", "song_count": 2.0, "version": version},
		{"type": "release", "id": release, "title": "Listed release", "album_artist": "Album artist", "song_count": 1.0},
	}, home.items["jump_back_in"][:4])
	require.Equal(t, fields{"id": "house", "name": "House & Disco"}, home.items["genre_stations"][0]["genre"])

	mix := home.items["made_for_you"][0]
	require.Equal(t, fields{"id": "techno", "name": "Techno"}, mix["genre"])
	require.Len(t, mix["artists"], 3)
	for _, a := range mix["artists"].([]any) {
		require.Contains(t, a.(fields)["name"], "Artist of techno-")
		s.do(http.StatusOK, http.MethodGet, "/api/artists/"+a.(fields)["id"].(string), nil)
	}

	// The card of an artist to try starts the station, and is then one of them.
	try := home.items["stations_to_try"][0]
	require.Equal(t, fields{"type": "try_artist_station", "id": f.artistID("often"), "title": "Often", "song_count": 12.0}, try)
	made := s.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"artist_id": try["id"]})
	home = s.home()
	require.NotContains(t, home.types, "stations_to_try")
	require.Equal(t, made["id"], home.items["your_stations"][0]["id"])

	// Nothing tells that a station was deleted, so the artist is back.
	s.do(http.StatusNoContent, http.MethodDelete, "/api/stations/"+made["id"].(string), nil)
	require.Equal(t, []string{"Often"}, s.home().titles("stations_to_try"))
}

func TestHomeOfANewUser(t *testing.T) {
	f := newStationsFixture(t)
	s, admin := f.signIn("new", false), f.signIn("admin", true)
	// Not even a library.
	home := s.home()
	require.True(t, home.newUser)
	require.Empty(t, home.types)
	require.Contains(t, home.text, `"sections":[]`)

	// After the first scan all of it is new, which says nothing.
	f.playlist("Charts", 3, "")
	f.songsOf("techno", "techno", 30)
	jazz := f.songsOf("jazz", "jazz", 30)
	f.songsOf("house", "house", 30)
	f.song("song", "Song", "Somebody", "Release", 1)
	f.syncArtists()
	f.genreStations()
	admin.makes("Shared station")
	admin.finishesAll(jazz...)
	admin.like(1, jazz...)
	home = s.home()
	require.True(t, home.newUser, "others are not")
	require.Equal(t, []string{"your_stations", "genre_stations"}, home.types)
	require.Equal(t, []string{"House & Disco", "Jazz", "Techno"}, home.titles("genre_stations"), "as the list of stations has them")

	// A first listen, a play of an old app or a like: each is a beginning.
	for table, begin := range map[string]func(){
		"listens":           func() { s.from("library", "", jazz[0], time.Hour, 3) },
		"listening_history": func() { s.reports(jazz[0], time.Now()) },
		"track_feedback":    func() { s.like(0, jazz[0]) },
	} {
		begin()
		require.False(t, s.home().newUser, table)
		f.exec(`DELETE FROM `+table+` WHERE user_id = $1::uuid`, s.user.ID)
		require.True(t, s.home().newUser, table)
	}
}

func TestJumpBackIn(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	f.playlist("Charts", 3, "")
	song := f.song("song", "Song", "Artist", "Release", 1)
	f.syncArtists()
	station, charts := s.makes("Station"), f.one(`SELECT id::text FROM playlists`)
	list, release, artist := idIn(s.newList("List", song)), f.releaseID("Release"), f.artistID("artist")

	s.from("station", station, song, 5*time.Hour, 200)
	s.from("release", release, song, 4*time.Hour, 200)
	s.from("playlist", charts, song, 3*time.Hour, 200)
	s.from("personal_playlist", list, song, 2*time.Hour, 200)
	s.from("artist", artist, song, time.Hour, 200)
	require.Equal(t, []string{"Artist", "List", "Charts", "Release", "Station"}, s.home().titles("jump_back_in"))

	// The last listen counts, each thing is there once, and a phone may report
	// one that is older than what is known.
	s.from("station", station, song, 30*time.Minute, 200)
	s.from("artist", artist, song, 9*time.Hour, 200)
	want := []string{"Station", "Artist", "List", "Charts", "Release"}
	require.Equal(t, want, s.home().titles("jump_back_in"))

	// Nobody starts these, or they have no page of their own.
	for _, sort := range []string{"liked", "library", "search", "similar"} {
		s.from(sort, "", song, time.Minute, 200)
		s.from(sort, release, song, time.Minute, 200)
	}
	// Too short for a play, which half of a short song is not.
	s.from("release", release, song, time.Minute, 29)
	require.Equal(t, want, s.home().titles("jump_back_in"))
	f.exec(`UPDATE tracks SET duration_seconds = 40 WHERE id = $1::uuid`, song)
	require.Equal(t, "Release", s.home().titles("jump_back_in")[0])

	// Nobody else's listens, and none of more than a year ago.
	other := f.signIn("other", false)
	require.NotContains(t, other.home().types, "jump_back_in")
	other.from("release", release, song, 366*day, 200)
	require.NotContains(t, other.home().types, "jump_back_in")
	other.from("release", release, song, 364*day, 200)
	require.Equal(t, []string{"Release"}, other.home().titles("jump_back_in"))
	// What is from long ago comes after what is not.
	other.from("artist", artist, song, 40*day, 200)
	other.from("playlist", charts, song, 50*day, 200)
	other.from("playlist", charts, song, time.Hour, 200)
	require.Equal(t, []string{"Charts", "Artist", "Release"}, other.home().titles("jump_back_in"))
}

// What is gone, is not the user's or plays nothing is not there, and what they
// played before takes its place.
func TestJumpBackInLeavesOutWhatIsNotThere(t *testing.T) {
	f := newStationsFixture(t)
	s, other, admin := f.signIn("listener", false), f.signIn("other", false), f.signIn("admin", true)
	f.playlist("Charts", 3, "")
	techno := f.songsOf("techno", "techno", 30)
	song := f.song("song", "Song", "Somebody", "", 0)
	banned := f.song("banned", "Banned", "Secret banned", "Secret banned", 1)
	untagged := f.song("untagged", "Untagged", "Somebody", "Unknown Album", 1)
	f.syncArtists()
	f.genreStations()
	s.like(1, techno[:20]...)
	s.finishes(techno[0], "", time.Now().Add(-day))
	f.makeDaily(time.Now())
	mix := s.mixes()["techno"]
	require.NotEmpty(t, mix)

	ago := time.Minute
	left := func(sort, id, song string) {
		s.from(sort, id, song, ago, 200)
		ago += time.Minute
	}
	left("station", mix, techno[0]) // it is in Made for you
	gone := s.makes("Secret deleted")
	s.do(http.StatusNoContent, http.MethodDelete, "/api/stations/"+gone, nil)
	left("station", gone, song)
	left("station", other.makes("Secret of another"), song)
	left("personal_playlist", idIn(other.newList("Secret list", song)), song)
	list := s.newList("Secret deleted list", song)
	s.do(http.StatusNoContent, http.MethodDelete, list, nil)
	left("personal_playlist", idIn(list), song)
	left("personal_playlist", idIn(s.newList("Secret empty list")), song)
	playlist := f.playlist("Secret playlist", 1, "")
	admin.do(http.StatusNoContent, http.MethodDelete, "/api/admin/playlists/"+playlist, nil)
	left("playlist", playlist, song)
	left("playlist", f.playlist("Secret without songs", 0, ""), song)
	left("release", uuid.NewString(), song) // the song is on no release now
	left("release", f.releaseID("Unknown Album"), untagged)
	left("artist", uuid.NewString(), song)
	left("station", f.releaseID("Secret banned"), song) // not what it says
	left("release", f.releaseID("Secret banned"), banned)
	left("artist", f.artistID("secret banned"), banned)
	left("personal_playlist", idIn(s.newList("Secret banned list", banned)), banned)
	s.ban(banned)
	left("station", f.one(`SELECT id::text FROM stations WHERE auto_genre = 'techno'`), techno[0])
	f.exec(`UPDATE stations SET auto_active = FALSE, name = 'Secret genre' WHERE auto_genre = 'techno'`)

	require.NotContains(t, s.home().types, "jump_back_in")
	want := []string{}
	for i := range 7 {
		name := fmt.Sprintf("List %d", i)
		left("personal_playlist", idIn(s.newList(name, song)), song)
		want = append(want, name)
	}
	home := s.home()
	require.Equal(t, want[:6], home.titles("jump_back_in"))
	require.NotContains(t, home.text, "Secret")

	// A daily mix that is not made today is nowhere.
	f.exec(`UPDATE stations SET daily_active = FALSE WHERE id = $1::uuid`, mix)
	home = s.home()
	require.Equal(t, want[:6], home.titles("jump_back_in"))
	require.NotContains(t, home.text, mix)
}

// A scan can make a release again under another id. The song that was heard is
// then on the new one.
func TestJumpBackInFindsAReleaseThatWasMadeAgain(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Somebody", "Before", 1)
	old := f.releaseID("Before")
	s.from("release", old, song, time.Hour, 200)
	require.Equal(t, []string{"Before"}, s.home().titles("jump_back_in"))
	f.exec(`INSERT INTO releases (folder, title) VALUES ('/m', 'After')`)
	f.exec(`UPDATE tracks SET release_id = (SELECT id FROM releases WHERE title = 'After') WHERE id = $1::uuid`, song)
	require.NotContains(t, s.home().types, "jump_back_in", "the old one is there, without songs")
	f.exec(`DELETE FROM releases WHERE id = $1::uuid`, old)
	require.Equal(t, []string{"After"}, s.home().titles("jump_back_in"))
	s.from("release", f.releaseID("After"), song, 2*time.Hour, 200)
	home := s.home()
	require.Equal(t, []string{"After"}, home.titles("jump_back_in"), "once, also when both ids were played")
	require.Equal(t, f.releaseID("After"), home.items["jump_back_in"][0]["id"])
}

func TestMadeForYou(t *testing.T) {
	f := newStationsFixture(t)
	s, other := f.listener("listener"), f.listener("other")
	techno, house := f.songsOf("techno", "techno", 30), f.songsOf("house", "house", 30)
	s.like(1, techno[:20]...)
	s.like(1, house[:15]...)
	s.like(100, f.songs("long ago", "", 20)...)
	other.like(1, house[:15]...)
	f.syncArtists()
	f.makeDaily(time.Now())

	// The mixes come first, the one of the genre they like most first.
	home := s.home()
	require.Equal(t, []string{"Techno daily mix", "House & Disco daily mix", "Rediscover"}, home.titles("made_for_you"))
	require.NotContains(t, home.types, "your_stations", "daily stations are in one section")
	rediscover := home.items["made_for_you"][2]
	require.NotContains(t, rediscover, "genre")
	require.Len(t, rediscover["artists"], 3)
	require.Equal(t, []string{"House & Disco daily mix"}, other.home().titles("made_for_you"))

	f.exec(`UPDATE stations SET daily_active = FALSE WHERE user_id = $1::uuid AND name LIKE 'Techno%'`, s.user.ID)
	require.Equal(t, []string{"House & Disco daily mix", "Rediscover"}, s.home().titles("made_for_you"))
}

func TestYourStationsOnHome(t *testing.T) {
	f := newStationsFixture(t)
	s, other, admin := f.signIn("listener", false), f.signIn("other", false), f.signIn("admin", true)
	f.playlist("Charts", 3, "")
	song := f.song("song", "Song", "Somebody", "", 0)
	made := func(by *session, name string, daysAgo int) string {
		id := by.makes(name)
		f.exec(`UPDATE stations SET created_at = NOW() - make_interval(days => $2) WHERE id = $1::uuid`, id, daysAgo)
		return id
	}
	first, shared := made(s, "First", 30), made(admin, "Shared first", 40)
	made(s, "Second", 20)
	made(admin, "Shared second", 5)
	made(other, "Of another", 1)
	s.newList("Empty")
	require.Equal(t, []string{"Second", "First", "Shared second", "Shared first"}, s.home().titles("your_stations"))

	// The last used comes first. What others play says nothing.
	s.playOn(first, song, 60)
	other.playOn(shared, song, 1)
	require.Equal(t, []string{"First", "Second", "Shared second", "Shared first"}, s.home().titles("your_stations"))
	s.playOn(shared, song, 60)
	require.Equal(t, []string{"First", "Second", "Shared first", "Shared second"}, s.home().titles("your_stations"))

	// While there is room, a station in Jump back in is here too. Then the
	// others go first.
	s.from("station", first, song, time.Hour, 200)
	require.Equal(t, "First", s.home().titles("your_stations")[0])
	for i := range 8 {
		made(s, fmt.Sprintf("More %d", i), 10+i)
	}
	home := s.home()
	require.Len(t, home.titles("your_stations"), 12, "all of them")
	require.Equal(t, "First", home.titles("your_stations")[0])
	made(s, "More 8", 18)
	home = s.home()
	require.Equal(t, []string{"First"}, home.titles("jump_back_in"))
	require.Len(t, home.titles("your_stations"), 12)
	require.NotContains(t, home.titles("your_stations"), "First")
}

// A station that plays nothing makes room for the next.
func TestHomeLeavesOutStationsWithoutSongs(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song := f.song("song", "Song", "Somebody", "", 0)
	path := s.newList("Emptied", song)
	s.playlistStation(path)
	require.Equal(t, []string{"Emptied"}, s.home().titles("your_stations"))
	s.remove(path, s.entries(path)[0].id)
	require.NotContains(t, s.home().types, "your_stations")

	for i := range 13 {
		list := s.newList(fmt.Sprintf("Later %d", i), song)
		s.playlistStation(list)
		s.remove(list, s.entries(list)[0].id)
	}
	require.NotContains(t, s.home().types, "your_stations")
	s.add(path, []string{song}, nil)
	require.Equal(t, []string{"Emptied"}, s.home().titles("your_stations"), "the oldest of fourteen")
}

func TestStationsToTry(t *testing.T) {
	f := newStationsFixture(t)
	s, other := f.signIn("listener", false), f.signIn("other", false)
	often := f.songs("often", "Often", 10)
	twoSongs := f.songs("two", "Two Songs", 10)
	repeated := f.songs("repeated", "Repeated", 10)
	seldom := f.songs("seldom", "Seldom", 10)
	small := f.songs("small", "Small", 9)
	smallNear := f.songs("near", "Small With Similar", 9)
	skipped := f.songs("skipped", "Skipped", 10)
	banned := f.songs("banned", "Banned", 12)
	various := f.songs("various", "Various Artists", 10)
	seldomJoint := f.songs("joint", "Left; Right", 10)
	joint := f.songs("pair", "One; Other", 10)
	longAgo := f.songs("ago", "Long Ago", 10)
	liked := f.songs("liked", "Liked", 10)
	others := f.songs("others", "Of Others", 10)
	has := f.songs("has", "Has Station", 10)
	f.syncArtists()
	f.neighbours(smallNear[0], often[0])

	s.finishesAll(often[:7]...)
	s.finishesAll(twoSongs[0], twoSongs[0], twoSongs[0], twoSongs[1], twoSongs[1])
	for range 20 {
		s.finishesAll(repeated[0])
	}
	s.finishesAll(seldom[:4]...)
	s.finishesAll(small...)
	s.finishesAll(smallNear[:6]...)
	s.finishesAll(skipped[:5]...)
	s.hears(skipped[5], "", time.Now().Add(-time.Hour), 3, "next")
	s.finishesAll(banned[:7]...)
	s.ban(banned[8])
	s.finishesAll(various...)
	s.finishesAll(seldomJoint[:5]...)
	s.finishesAll(joint...)
	for _, id := range longAgo {
		s.finishes(id, "", time.Now().Add(-91*day))
	}
	s.like(1, liked...)
	s.follow(f.artistID("liked"))
	other.finishesAll(others...)
	s.finishesAll(has...)
	station := f.artistStation(s.user, "has station")

	try := s.home().titles("stations_to_try")
	require.Equal(t, []string{"Often", "Small With Similar"}, try[:2])
	require.ElementsMatch(t, []string{"Two Songs", "One", "Other"}, try[2:])
	require.Equal(t, try, s.home().titles("stations_to_try"))
	require.Equal(t, []string{"Of Others"}, other.home().titles("stations_to_try"))

	// Somebody else's station of the artist does not count.
	f.artistStation(other.user, "often")
	require.Equal(t, try, s.home().titles("stations_to_try"))

	// At most six, the most heard. A play of an app that reports no listens
	// counts as much.
	s.do(http.StatusNoContent, http.MethodDelete, "/api/stations/"+station.ID, nil)
	s.reports(seldom[4], time.Now().Add(-89*day))
	s.reports(seldom[5], time.Now().Add(-89*day))
	six := s.home().titles("stations_to_try")
	require.Equal(t, []string{"Has Station", "Often"}, six[:2])
	require.ElementsMatch(t, []string{"Small With Similar", "Seldom"}, six[2:4])
	require.Len(t, six, 6)
}

func TestNewInLibrary(t *testing.T) {
	f := newStationsFixture(t)
	s, other := f.signIn("listener", false), f.signIn("other", false)
	release := func(title string, credit string, days ...int) (songs []string) {
		for i, ago := range days {
			songs = append(songs, f.song(fmt.Sprintf("%s/%d", title, i), fmt.Sprintf("%s %d", title, i), credit, title, i+1))
			f.added(ago, songs[i])
		}
		return songs
	}
	f.added(100, f.songs("filler", "", 40)...)
	release("Album", "Somebody", 3, 3, 3, 3)
	release("Single", "Somebody", 1)
	release("Almost too old", "Somebody", 29)
	release("Too old", "Somebody", 31)
	release("Followed", "Followed", 20)
	release("Old with one more", "Followed", 100, 100, 1)
	single := release("Follows its single", "Somebody", 100, 2, 2, 2, 2)[0]
	release("Unknown Album", "Somebody", 1)
	release("Banned", "Somebody", 1)
	s.ban(f.one(`SELECT id::text FROM tracks WHERE title = 'Banned 0'`))
	// A better file of a song that was there.
	better := release("Better file", "Somebody", 100, 1)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, better[0], better[1])
	// An old song by an artist the user follows says nothing about the new ones.
	f.exec(`UPDATE tracks SET artist_id = (SELECT id FROM artists WHERE name = 'Followed') WHERE id = $1::uuid`, single)
	f.syncArtists()
	s.follow(f.artistID("followed"))
	other.follow(f.artistID("somebody"))

	// All releases were made just now: only the dates of the songs count.
	want := []string{"Follows its single", "Album", "Followed", "Single", "Almost too old"}
	require.Equal(t, want, s.home().titles("new_in_library"))
	require.Equal(t, []string{"Follows its single", "Album", "Banned", "Single", "Almost too old", "Followed"}, other.home().titles("new_in_library"))

	release("One more", "Somebody", 4)
	release("And another", "Somebody", 28)
	require.Equal(t, []string{"Follows its single", "Album", "Followed", "Single", "One more", "And another"}, s.home().titles("new_in_library"))

	// Three songs are enough to come before the smaller ones, two are not. Among
	// those, the ones by who the user follows are first.
	release("Three", "Somebody", 25, 25, 25)
	release("Two", "Somebody", 1, 1)
	release("Three of followed", "Followed", 26, 26, 26)
	f.syncArtists()
	require.Equal(t, []string{"Three of followed", "Follows its single", "Album", "Three", "Followed"}, s.home().titles("new_in_library")[:5])
	// A copy is no song more.
	again := f.song("Two/again", "Two again", "Somebody", "Two", 3)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) SELECT $1::uuid, id FROM tracks WHERE title = 'Two 0'`, again)
	require.Equal(t, "Followed", s.home().titles("new_in_library")[4])
}

func without(list []string, value string) (out []string) {
	for _, v := range list {
		if v != value {
			out = append(out, v)
		}
	}
	return out
}

// When more than half of the library is new, being new says nothing.
func TestNewInLibraryAfterAFirstScan(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	songs := []string{}
	for i := range 10 {
		songs = append(songs, f.song(fmt.Sprint(i), fmt.Sprint(i), "Somebody", "Release", i))
	}
	f.added(1, songs...)
	require.NotContains(t, s.home().types, "new_in_library")
	f.added(100, songs[:4]...)
	require.NotContains(t, s.home().types, "new_in_library", "six of ten")
	f.added(100, songs[4])
	f.song("single", "Single", "Somebody", "Single", 1)
	f.added(100, f.song("old", "Old", "Somebody", "", 0))
	require.Equal(t, []string{"Single"}, s.home().titles("new_in_library"), "six of twelve")
	// A copy is no song of its own, and has none of its dates.
	f.copyOf(songs[0], "copy")
	require.Equal(t, []string{"Single"}, s.home().titles("new_in_library"))
	f.song("one more", "One more", "Somebody", "", 0)
	require.NotContains(t, s.home().types, "new_in_library", "seven of thirteen")
}

func TestGenreStationsOnHome(t *testing.T) {
	f := newStationsFixture(t)
	s, other := f.signIn("listener", false), f.signIn("other", false)
	jazz, techno := f.songsOf("jazz", "jazz", 30), f.songsOf("techno", "techno", 30)
	f.songsOf("house", "house", 30)
	f.songsOf("pop", "pop", 30)
	f.decidedSongs("style", 30, "techno", "hard_techno")
	f.genreStations()
	require.Equal(t, "1", f.one(`SELECT COUNT(*)::text FROM stations WHERE auto_genre = 'hard_techno'`), "it is on the page of its genre")

	require.Equal(t, []string{"House & Disco", "Jazz", "Pop", "Techno"}, s.home().titles("genre_stations"))
	s.finishesAll(techno[0], techno[1], jazz[0])
	other.finishesAll(jazz...)
	require.Equal(t, []string{"Techno", "Jazz", "House & Disco", "Pop"}, s.home().titles("genre_stations"))
	// Skips count against a genre, but put it no lower than one never heard.
	for _, id := range jazz[1:5] {
		s.hears(id, "", time.Now().Add(-time.Hour), 3, "next")
	}
	require.Equal(t, []string{"Techno", "House & Disco", "Jazz", "Pop"}, s.home().titles("genre_stations"))
	f.exec(`UPDATE stations SET auto_active = FALSE WHERE auto_genre = 'techno'`)
	require.Equal(t, []string{"House & Disco", "Jazz", "Pop"}, s.home().titles("genre_stations"))
}

// logs collects what is logged during a test.
func logs(t *testing.T) *bytes.Buffer {
	var logged bytes.Buffer
	before := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&logged, nil)))
	t.Cleanup(func() { slog.SetDefault(before) })
	return &logged
}

// Each section in turn meets a query that fails: it is left out, with a line in
// the log, and the others are as before.
func TestOneSectionOfHomeFails(t *testing.T) {
	for section, breakIt := range map[string]string{
		"jump_back_in":    `ALTER TABLE listens RENAME COLUMN from_id TO gone`,
		"made_for_you":    `ALTER TABLE stations RENAME COLUMN daily_place TO gone`,
		"your_stations":   `ALTER TABLE listening_history RENAME COLUMN station_id TO gone`,
		"stations_to_try": `ALTER TABLE song_neighbours RENAME TO gone`,
		"new_in_library":  `ALTER TABLE followed_artists RENAME TO gone`,
		"genre_stations":  `ALTER TABLE track_station_genres RENAME COLUMN is_primary TO gone`,
	} {
		t.Run(section, func(t *testing.T) {
			f := newStationsFixture(t)
			s := fullHome(f)
			want := s.home()
			require.Equal(t, allSections, want.types)
			logged := logs(t)
			f.exec(breakIt)
			home := s.home()
			require.Equal(t, without(allSections, section), home.types)
			delete(want.items, section)
			require.Equal(t, want.items, home.items)
			require.Equal(t, 1, strings.Count(logged.String(), "home: a part is left out"), logged.String())
			require.Contains(t, logged.String(), "part="+section)
			require.NotContains(t, home.text, "gone")
		})
	}
}

func TestMoreOfHomeFails(t *testing.T) {
	f := newStationsFixture(t)
	s := fullHome(f)
	logged := logs(t)
	// Four parts read it, and one of them says who is new.
	f.exec(`ALTER TABLE listening_history RENAME TO gone`)
	home := s.home()
	require.Equal(t, []string{"jump_back_in", "made_for_you", "new_in_library"}, home.types)
	require.False(t, home.newUser)
	require.Equal(t, 4, strings.Count(logged.String(), "home: a part is left out"), logged.String())
	require.Contains(t, logged.String(), "part=new_user")

	// With nothing to show it is an error, not a Home without anything.
	f.exec(`ALTER TABLE tracks RENAME TO no_tracks`)
	rec := s.send(http.MethodGet, "/api/home", "")
	require.Equal(t, http.StatusInternalServerError, rec.Code, rec.Body.String())
	require.NotContains(t, rec.Body.String(), "tracks")
}

// A client that has gone or a database that is away is no section that fails.
func TestHomeWithoutClientOrDatabase(t *testing.T) {
	f := newStationsFixture(t)
	s := fullHome(f)
	get := func(ctx context.Context, h *Handler) *httptest.ResponseRecorder {
		rec := httptest.NewRecorder()
		h.GetHome(rec, httptest.NewRequest(http.MethodGet, "/api/home", nil).WithContext(auth.WithUser(ctx, s.user)))
		return rec
	}
	logged := logs(t)
	require.Equal(t, http.StatusOK, get(f.ctx, f.h).Code)

	gone, cancel := context.WithCancel(f.ctx)
	cancel()
	require.Equal(t, http.StatusServiceUnavailable, get(gone, f.h).Code)
	require.Empty(t, logged.String())

	pool, err := pgxpool.NewWithConfig(f.ctx, f.pool.Config())
	require.NoError(t, err)
	away := NewHandler(pool, Config{})
	require.Equal(t, http.StatusOK, get(f.ctx, away).Code)
	pool.Close()
	rec := get(f.ctx, away)
	require.Equal(t, http.StatusServiceUnavailable, rec.Code)
	require.Contains(t, rec.Body.String(), "try again")
	require.NotContains(t, logged.String(), "left out")
	require.Equal(t, 1, strings.Count(logged.String(), "\n"), logged.String())
}

// A scan makes a release again when its tags or its folder change. Its files keep
// their date, so it is not new, and Jump back in goes on to the new one. Files
// that are replaced and moved at once are new files to the scan.
func TestRealScanAndHome(t *testing.T) {
	move := func(s *scans) {
		for i := range 4 {
			s.send(fields{"do": "move", "path": track("Album", i), "to": track("Moved", i)})
		}
	}
	for name, change := range map[string]struct {
		do    func(s *scans)
		isNew bool
	}{
		"other tags":     {func(s *scans) { s.tag("Album", 0, 4, fields{"musicbrainz_albumid": mbReleaseA}) }, false},
		"another folder": {move, false},
		"replaced and moved": {func(s *scans) {
			s.tag("Album", 0, 4, fields{"musicbrainz_albumid": mbReleaseA, "comment": strings.Repeat("long ", 5000)})
			move(s)
		}, true},
	} {
		t.Run(name, func(t *testing.T) {
			s := newScans(t)
			s.album("Album", "Album", 4, nil)
			s.album("Other", "Other", 8, nil)
			s.scan()
			s.f.runPipeline()
			require.NotContains(t, s.home().types, "new_in_library", "a first scan")
			s.f.exec(`UPDATE tracks SET created_at = NOW() - INTERVAL '100 days'`)
			require.NotContains(t, s.home().types, "new_in_library")
			old := s.releaseIn(track("Album", 0))
			s.from("release", old, s.trackIn(track("Album", 0)), time.Hour, 200)
			require.Equal(t, old, s.home().items["jump_back_in"][0]["id"])

			change.do(s)
			s.album("Fresh", "Fresh", 1, nil)
			s.scan()
			s.f.runPipeline()
			s.do(http.StatusNotFound, http.MethodGet, "/api/releases/"+old, nil)
			home := s.home()
			want := []string{"Fresh"}
			if change.isNew {
				want = append(want, "Album")
			} else {
				require.Equal(t, []string{"Album"}, home.titles("jump_back_in"))
				require.NotEqual(t, old, home.items["jump_back_in"][0]["id"])
			}
			require.ElementsMatch(t, want, home.titles("new_in_library"))
		})
	}
}
