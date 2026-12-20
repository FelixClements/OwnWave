//go:build integration

package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/auth"
	"ownwave/api/internal/library"
	"ownwave/api/internal/stations"
	"ownwave/api/internal/testutil/testffmpeg"
)

// syncArtists updates the credited artists only: a whole pipeline run would
// remove the neighbour lists these tests write, which have no embeddings.
func (f *stationsFixture) syncArtists() {
	f.t.Helper()
	_, err := artists.NewService(f.pool).Sync(f.ctx)
	require.NoError(f.t, err)
}

// songs adds n songs with their own credit each ("" = one artist per song).
func (f *stationsFixture) songs(prefix, credit string, n int) []string {
	f.t.Helper()
	ids := make([]string, n)
	for i := range ids {
		title := fmt.Sprintf("%s-%d", prefix, i)
		by := credit
		if by == "" {
			by = "Artist of " + title
		}
		ids[i] = f.song(title, title, by, "", 0)
	}
	return ids
}

// neighbours stores a song's neighbour list, the first one the nearest.
func (f *stationsFixture) neighbours(song string, near ...string) {
	f.t.Helper()
	f.exec(`INSERT INTO song_neighbour_lists (song_id, analyzed_at, version, depth) VALUES ($1::uuid, NOW(), 1, 1280)`, song)
	f.exec(`INSERT INTO song_neighbours (song_id, neighbour_id, similarity)
		SELECT $1::uuid, v.id, 1 - 0.001 * v.n FROM unnest($2::uuid[]) WITH ORDINALITY AS v(id, n)`, song, near)
}

func (f *stationsFixture) create(user auth.User, body string) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.call(f.h.CreateStation, user, http.MethodPost, "/api/stations", "", body)
}

// artistStation creates the user's station of the artist with the name key.
func (f *stationsFixture) artistStation(user auth.User, key string) stations.Station {
	f.t.Helper()
	rec := f.create(user, `{"artist_id":"`+f.artistID(key)+`"}`)
	require.Equal(f.t, http.StatusCreated, rec.Code, rec.Body.String())
	return decode[stations.Station](f.t, rec)
}

func (f *stationsFixture) update(user auth.User, id, body string) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.call(f.h.UpdateStation, user, http.MethodPut, "/api/stations/"+id, id, body)
}

// plays returns the ids of the artist's and the similar songs the station
// plays, sorted, after checking that the queue, the station and the station
// list count the same.
func (f *stationsFixture) plays(user auth.User, id string) (own, similar []string) {
	f.t.Helper()
	rec := f.call(f.h.GetQueue, user, http.MethodGet, "/", id, "")
	require.Equal(f.t, http.StatusOK, rec.Code, rec.Body.String())
	for _, t := range decode[map[string][]stations.QueueTrack](f.t, rec)["queue"] {
		if t.Similar {
			similar = append(similar, t.ID)
		} else {
			own = append(own, t.ID)
		}
	}
	slices.Sort(own)
	slices.Sort(similar)

	got := []stations.Station{decode[stations.Station](f.t, f.call(f.h.GetStation, user, http.MethodGet, "/", id, ""))}
	for _, st := range decode[map[string][]stations.Station](f.t, f.call(f.h.ListStations, user, http.MethodGet, "/", "", ""))["stations"] {
		if st.ID == id {
			got = append(got, st)
		}
	}
	require.Len(f.t, got, 2, "the station is listed")
	for _, st := range got {
		require.Equal(f.t, len(own)+len(similar), st.TrackCount)
		require.Equal(f.t, len(own), *st.ArtistTrackCount)
		require.Equal(f.t, len(similar), *st.SimilarTrackCount)
	}
	return own, similar
}

func sortedIDs(ids ...string) []string {
	out := slices.Clone(ids)
	slices.Sort(out)
	return out
}

func TestCreateArtistStation(t *testing.T) {
	f := newStationsFixture(t)
	admin, alice, bob := f.user("admin", true), f.user("alice", false), f.user("bob", false)
	solo := f.song("a", "Solo", "Virtua", "", 0)
	joint := f.song("b", "Joint", "Akraa feat. Virtua", "", 0)
	long := strings.Repeat("é", 99) + " and more"
	f.song("c", "Long", long, "", 0)
	list := f.playlist("list", 3, "techno")
	f.syncArtists()
	artist := f.artistID("virtua")

	// An artist station looks like a custom station to clients that do not
	// know it: every field they require is there.
	rec := f.create(alice, `{"artist_id":"`+artist+`"}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	mine := decode[stations.Station](t, rec)
	var raw map[string]any
	require.NoError(t, json.Unmarshal(rec.Body.Bytes(), &raw))
	delete(raw, "updated_at")
	require.Equal(t, map[string]any{
		"id": mine.ID, "name": "Virtua", "shared": false, "kind": "custom", "all_playlists": false,
		"playlist_ids": []any{}, "genres": []any{}, "main_genres": []any{}, "enhance": true, "track_count": 2.0,
		"artist":        map[string]any{"id": artist, "name": "Virtua"},
		"similar_songs": true, "artist_track_count": 2.0, "similar_track_count": 0.0,
	}, raw)

	// Again: the same station, unchanged, whatever else the request says.
	rec = f.create(alice, `{"artist_id":"`+strings.ToUpper(artist)+`","name":"Other","similar_songs":false}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	require.Equal(t, mine, decode[stations.Station](t, rec))

	// Another user has their own, and an admin's is personal too.
	rec = f.create(bob, `{"artist_id":"`+artist+`","name":" Bob's ","similar_songs":false}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	bobs := decode[stations.Station](t, rec)
	require.NotEqual(t, mine.ID, bobs.ID)
	require.Equal(t, "Bob's", bobs.Name)
	require.False(t, *bobs.SimilarSongs)
	admins := f.artistStation(admin, "virtua")
	require.False(t, admins.Shared)
	listed := decode[map[string][]stations.Station](t, f.call(f.h.ListStations, alice, http.MethodGet, "/", "", ""))["stations"]
	require.Len(t, listed, 1)
	require.Equal(t, mine.ID, listed[0].ID)
	require.Equal(t, http.StatusNotFound, f.call(f.h.GetQueue, alice, http.MethodGet, "/", admins.ID, "").Code)
	require.Equal(t, http.StatusNotFound, f.call(f.h.DeleteStation, admin, http.MethodDelete, "/", mine.ID, "").Code)

	// A joint credit is on the station of each of its artists.
	own, _ := f.plays(alice, mine.ID)
	require.Equal(t, sortedIDs(solo, joint), own)
	own, _ = f.plays(alice, f.artistStation(alice, "akraa").ID)
	require.Equal(t, []string{joint}, own)

	// The default name fits a station name.
	require.Equal(t, strings.Repeat("é", 99), f.artistStation(alice, artists.Key(long)).Name)

	for name, body := range map[string]string{
		"with playlists":     `{"artist_id":"` + artist + `","playlist_ids":["` + list + `"]}`,
		"with all playlists": `{"artist_id":"` + artist + `","all_playlists":true}`,
		"with genres":        `{"artist_id":"` + artist + `","genres":["techno"]}`,
		"empty name":         `{"artist_id":"` + artist + `","name":" "}`,
		"unknown artist":     `{"artist_id":"6f1b8c6e-6a43-4e4b-9b1e-2b3f8d1a0c55"}`,
		"no id":              `{"artist_id":""}`,
		"switch alone":       `{"name":"x","playlist_ids":["` + list + `"],"similar_songs":true}`,
	} {
		require.Equal(t, http.StatusBadRequest, f.create(admin, body).Code, name)
	}
}

func TestCreateArtistStationAtOnce(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	f.song("a", "Solo", "Virtua", "", 0)
	f.syncArtists()
	artist := f.artistID("virtua")

	const requests = 8
	recs := make([]*httptest.ResponseRecorder, requests)
	var wg sync.WaitGroup
	for i := range recs {
		wg.Go(func() { recs[i] = f.create(user, `{"artist_id":"`+artist+`"}`) })
	}
	wg.Wait()
	first := decode[stations.Station](t, recs[0])
	for _, rec := range recs {
		require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
		require.Equal(t, first.ID, decode[stations.Station](t, rec).ID)
	}
	require.Equal(t, "1", f.one(`SELECT COUNT(*)::text FROM stations`))
}

func TestEditArtistStation(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	own := f.song("a", "Solo", "Virtua", "", 0)
	f.neighbours(own, f.songs("near", "", 3)...)
	list := f.playlist("list", 3, "techno")
	f.syncArtists()
	st := f.artistStation(user, "virtua")
	require.Equal(t, 3, *st.SimilarTrackCount)

	edit := func(body string) stations.Station {
		t.Helper()
		rec := f.update(user, st.ID, body)
		require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
		return decode[stations.Station](t, rec)
	}
	got := edit(`{"name":"Mine"}`)
	require.Equal(t, "Mine", got.Name)
	require.True(t, *got.SimilarSongs)
	got = edit(`{"similar_songs":false}`)
	require.Equal(t, "Mine", got.Name)
	require.False(t, *got.SimilarSongs)
	ownSongs, similar := f.plays(user, st.ID)
	require.Equal(t, []string{own}, ownSongs)
	require.Empty(t, similar)
	// Enhance, the button of apps from before artist stations, is the switch.
	got = edit(`{"enhance":true}`)
	require.True(t, *got.SimilarSongs)
	require.True(t, got.Enhance)
	require.Equal(t, 4, got.TrackCount)

	for name, body := range map[string]string{
		"artist":        `{"artist_id":"` + f.artistID("virtua") + `"}`,
		"playlists":     `{"playlist_ids":["` + list + `"]}`,
		"all playlists": `{"all_playlists":true}`,
		"genres":        `{"genres":["techno"]}`,
		"empty name":    `{"name":""}`,
	} {
		require.Equal(t, http.StatusBadRequest, f.update(user, st.ID, body).Code, name)
	}
	rec := f.create(user, `{"name":"Playlist","playlist_ids":["`+list+`"]}`)
	require.Equal(t, http.StatusCreated, rec.Code)
	other := decode[stations.Station](t, rec)
	require.Nil(t, other.Artist)
	require.NotContains(t, rec.Body.String(), "similar")
	require.Equal(t, http.StatusBadRequest, f.update(user, other.ID, `{"similar_songs":true}`).Code)
	require.Equal(t, http.StatusBadRequest, f.update(user, other.ID, `{"artist_id":"`+f.artistID("virtua")+`"}`).Code)
}

func TestSimilarSongsOfAnArtistStation(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)

	// One song: of its grown list only the first 20 count, and of those not
	// the song that credits the artist, a copy or a song that is gone.
	one := f.song("one", "One", "One", "", 0)
	near := f.songs("near-one", "", 30)
	guest := f.song("guest", "Guest", "Someone feat. One", "", 0)
	copied, gone := near[3], near[4]
	f.neighbours(one, append([]string{guest}, near...)...)
	f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, copied, near[25])
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, gone)

	// Five songs with 100 songs near them: the 35 most similar.
	five := f.songs("five", "Five", 5)
	nearFive := f.songs("near-five", "", 100)
	want := []string{}
	for i, song := range five {
		f.neighbours(song, nearFive[i*20:(i+1)*20]...)
		want = append(want, nearFive[i*20:i*20+7]...)
	}

	// Fifty songs: as many similar songs, and first those more songs list,
	// however similar the others are.
	fifty := f.songs("fifty", "Fifty; Guest", 50)
	often, once := f.songs("often", "", 50), f.songs("once", "", 50)
	for i, song := range fifty {
		f.neighbours(song, once[i], often[i], often[(i+1)%50])
	}
	f.syncArtists()

	st := f.artistStation(user, "one")
	own, similar := f.plays(user, st.ID)
	require.Equal(t, sortedIDs(one, guest), own)
	expect := slices.Concat(near[:3], near[5:19])
	require.Equal(t, sortedIDs(expect...), similar)

	st = f.artistStation(user, "five")
	own, similar = f.plays(user, st.ID)
	require.Equal(t, sortedIDs(five...), own)
	require.Equal(t, sortedIDs(want...), similar, "40 songs in total, the most similar ones")

	st = f.artistStation(user, "fifty")
	own, similar = f.plays(user, st.ID)
	require.Equal(t, sortedIDs(fifty...), own)
	require.Equal(t, sortedIDs(often...), similar)

	// The artist's page says how many it would play.
	page := decode[ArtistPage](t, f.call(f.h.GetArtist, user, http.MethodGet, "/", f.artistID("five"), ""))
	require.Equal(t, 35, page.SimilarCount)
}

func TestArtistStationPlayOrder(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	own := f.songs("own", "Virtua", 3)
	f.neighbours(own[0], f.songs("near", "", 8)...)
	f.syncArtists()
	st := f.artistStation(user, "virtua")

	queue := func() []stations.QueueTrack {
		return decode[map[string][]stations.QueueTrack](t, f.call(f.h.GetQueue, user, http.MethodGet, "/", st.ID, ""))["queue"]
	}
	marks := func(q []stations.QueueTrack) (out string) {
		for _, t := range q {
			out += map[bool]string{false: "A", true: "s"}[t.Similar]
		}
		return out
	}
	q := queue()
	require.Equal(t, "AsAsAssssss", marks(q))
	require.Equal(t, "Virtua", q[0].Artists[0].Name)

	// The songs just played come last in their group.
	for i, played := range q[:4] {
		f.exec(`INSERT INTO listening_history (user_id, track_id, station_id, played_at)
			VALUES ($1::uuid, $2::uuid, $3::uuid, NOW() - make_interval(mins => $4))`, user.ID, played.ID, st.ID, 60-i)
	}
	next := queue()
	require.Equal(t, "AsAsAssssss", marks(next))
	require.Equal(t, []string{q[4].ID, q[0].ID, q[2].ID}, []string{next[0].ID, next[2].ID, next[4].ID})
	require.Equal(t, []string{q[1].ID, q[3].ID}, []string{next[9].ID, next[10].ID})

	require.Equal(t, http.StatusOK, f.update(user, st.ID, `{"similar_songs":false}`).Code)
	require.Equal(t, "AAA", marks(queue()))
}

func TestArtistStationBansAndHides(t *testing.T) {
	f := newStationsFixture(t)
	user, other := f.user("listener", false), f.user("other", false)
	own := f.songs("own", "Virtua", 10)
	near := make([]string, 0, 60)
	for i, song := range own[:3] {
		batch := f.songs(fmt.Sprintf("near-%d", i), "", 20)
		f.neighbours(song, batch...)
		near = append(near, batch...)
	}
	f.syncArtists()
	st, theirs := f.artistStation(user, "virtua"), f.artistStation(other, "virtua")
	_, similar := f.plays(user, st.ID)
	require.Len(t, similar, 30)

	// Taken out without replacement, though 30 more songs are near.
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) VALUES ($1::uuid, $2::uuid, 'ban'), ($1::uuid, $3::uuid, 'ban')`,
		user.ID, own[0], near[0])
	for _, id := range []string{own[1], near[1]} {
		rec := f.call(f.h.HideTrack, user, http.MethodPost, "/", st.ID, `{"track_id":"`+id+`"}`)
		require.Equal(t, http.StatusNoContent, rec.Code, rec.Body.String())
	}
	gotOwn, gotSimilar := f.plays(user, st.ID)
	require.Equal(t, sortedIDs(own[2:]...), gotOwn)
	require.Equal(t, sortedIDs(slices.DeleteFunc(slices.Clone(similar), func(id string) bool { return id == near[0] || id == near[1] })...), gotSimilar)

	// Nobody else's station changes.
	gotOwn, gotSimilar = f.plays(other, theirs.ID)
	require.Len(t, gotOwn, 10)
	require.Equal(t, similar, gotSimilar)
}

func TestArtistStationListings(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	own := f.songs("own", "Virtua", 30)
	f.neighbours(own[0], f.song("near", "Near", "Other", "Other Album", 1))
	for _, id := range own {
		f.genre(id, "techno")
	}
	f.playlist("list", 30, "techno")
	f.syncArtists()
	artist := f.artistID("virtua")
	artistPage := func() ArtistPage {
		return decode[ArtistPage](t, f.call(f.h.GetArtist, user, http.MethodGet, "/", artist, ""))
	}
	require.Nil(t, artistPage().Station)
	require.Equal(t, 1, artistPage().SimilarCount)
	suggested := f.call(f.h.ListStationSuggestions, user, http.MethodGet, "/", "", "").Body.String()

	st := f.artistStation(user, "virtua")
	require.Equal(t, &st, artistPage().Station)
	stranger := f.user("stranger", false)
	require.NotContains(t, f.call(f.h.GetArtist, stranger, http.MethodGet, "/", artist, "").Body.String(), `"station"`)
	require.Equal(t, suggested, f.call(f.h.ListStationSuggestions, user, http.MethodGet, "/", "", "").Body.String())

	// It has songs of one genre, and still is on no genre page.
	browse := func(node string) (ids []string) {
		rec := f.call(f.h.Browse, user, http.MethodGet, "/?node="+node, "", "")
		require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
		for _, item := range decode[stations.BrowseNode](t, rec).Items {
			ids = append(ids, item.ID)
		}
		return ids
	}
	require.Equal(t, []string{"station:" + st.ID}, browse("stations"))
	require.Empty(t, browse("genres"))
	require.Empty(t, browse("genre:techno"))
	require.Empty(t, browse("playlists"))
	require.Empty(t, browse("recent"))
	require.NoError(t, f.h.listening.Record(f.ctx, user.ID, own[0], st.ID))
	require.Equal(t, []string{"station:" + st.ID}, browse("recent"))

	search := func(q string) []stations.SearchHit {
		rec := f.call(f.h.SearchStations, user, http.MethodGet, "/?q="+url.QueryEscape(q), "", "")
		require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
		return decode[struct{ Results []stations.SearchHit }](t, rec).Results
	}
	hits := search("play virtua radio")
	require.Len(t, hits, 1)
	require.Equal(t, st.ID, hits[0].StationID)
	require.Equal(t, "station", hits[0].Reason)
	require.Empty(t, search("techno"))

	// Voice search finds stations, it makes none.
	f.song("new", "New", "Newcomer", "", 0)
	f.syncArtists()
	require.Empty(t, search("play newcomer"))
	require.Equal(t, "1", f.one(`SELECT COUNT(*)::text FROM stations`))

	// The cover is the artist's, never a similar song's.
	_, music := useFakeCovers(f)
	retag(t, filepath.Join(music, "near"), "cover")
	cover := f.call(f.h.GetStationCover, user, http.MethodGet, "/", st.ID, "")
	require.Equal(t, http.StatusNoContent, cover.Code)
	for i := range own {
		retag(t, filepath.Join(music, fmt.Sprintf("own-%d", i)), "cover")
	}
	cover = f.call(f.h.GetStationCover, user, http.MethodGet, "/", st.ID, "")
	require.Equal(t, http.StatusOK, cover.Code)
	require.Equal(t, testffmpeg.JPEG, cover.Body.String())
}

func TestArtistStationOutlivesTheSongs(t *testing.T) {
	f := newStationsFixture(t)
	user, other := f.user("listener", false), f.user("other", false)
	song := f.song("a", "Solo", "Virtúa", "", 0)
	f.neighbours(song, f.songs("near", "", 2)...)
	f.syncArtists()
	artist := f.artistID("virtua")
	st := f.artistStation(user, "virtua")
	require.Equal(t, 3, st.TrackCount)

	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, song)
	f.runPipeline()
	require.Equal(t, artist, f.artistID("virtua"))
	n, err := artists.NewService(f.pool).Sync(f.ctx)
	require.NoError(t, err)
	require.Zero(t, n, "keeping the artist is no change")
	own, similar := f.plays(user, st.ID)
	require.Empty(t, own)
	require.Empty(t, similar)
	empty := decode[stations.Station](t, f.call(f.h.GetStation, user, http.MethodGet, "/", st.ID, ""))
	require.Equal(t, artists.Ref{ID: artist, Name: "Virtúa"}, *empty.Artist)
	require.Equal(t, http.StatusNoContent, f.call(f.h.GetStationCover, user, http.MethodGet, "/", st.ID, "").Code)

	// The artist is listed nowhere and starts no new station, but the user's
	// own one is still found.
	for _, a := range decode[struct{ Artists []library.Artist }](t, f.call(f.h.ListArtists, user, http.MethodGet, "/", "", "")).Artists {
		require.NotEqual(t, artist, a.ID)
	}
	require.Empty(t, decode[library.SearchResults](t, f.call(f.h.Search, user, http.MethodGet, "/?q=virtua", "", "")).Artists)
	require.Equal(t, http.StatusBadRequest, f.create(other, `{"artist_id":"`+artist+`"}`).Code)
	require.Equal(t, st.ID, f.artistStation(user, "virtua").ID)
	page := decode[ArtistPage](t, f.call(f.h.GetArtist, user, http.MethodGet, "/", artist, ""))
	require.Zero(t, page.SongCount)
	require.Equal(t, st.ID, page.Station.ID)

	// Songs return under that name, in another spelling.
	back := f.song("b", "Back", "VIRTUA", "", 0)
	f.syncArtists()
	own, _ = f.plays(user, st.ID)
	require.Equal(t, []string{back}, own)
	require.Equal(t, artist, f.artistID("virtua"))

	// Without songs and without a station the artist goes.
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, back)
	f.syncArtists()
	require.Equal(t, http.StatusNoContent, f.call(f.h.DeleteStation, user, http.MethodDelete, "/", st.ID, "").Code)
	f.syncArtists()
	require.Equal(t, "0", f.one(`SELECT COUNT(*)::text FROM credited_artists WHERE name_key = 'virtua'`))
}
