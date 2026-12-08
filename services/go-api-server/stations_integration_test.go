//go:build integration

package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/go-chi/chi/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
	"ownwave/api/internal/stations"
	"ownwave/api/internal/testutil/testdb"
)

type stationsFixture struct {
	t    *testing.T
	ctx  context.Context
	pool *pgxpool.Pool
	h    *Handler
	exec func(sql string, args ...any)
	one  func(sql string, args ...any) string
}

func newStationsFixture(t *testing.T) *stationsFixture {
	pool := testdb.NewPool(t)
	ctx := context.Background()
	f := &stationsFixture{t: t, ctx: ctx, pool: pool, h: NewHandler(pool, Config{})}
	f.exec = func(sql string, args ...any) {
		t.Helper()
		_, err := pool.Exec(ctx, sql, args...)
		require.NoError(t, err)
	}
	f.one = func(sql string, args ...any) string {
		t.Helper()
		var v string
		require.NoError(t, pool.QueryRow(ctx, sql, args...).Scan(&v))
		return v
	}
	// The catalog is the genre v2 catalog from migration 038 (techno, house,
	// other and their styles, among others).
	return f
}

func (f *stationsFixture) user(name string, admin bool) auth.User {
	u := auth.User{Username: name, IsAdmin: admin}
	u.ID = f.one(`INSERT INTO users (username, password_hash, is_admin) VALUES ($1, 'x', $2) RETURNING id::text`, name, admin)
	return u
}

// playlist adds a playlist with n matched tracks of the given genre.
func (f *stationsFixture) playlist(name string, n int, genre string) string {
	id := f.one(`INSERT INTO playlists (spotify_id, name) VALUES ($1, $1) RETURNING id::text`, name)
	f.addTracks(id, name, n, genre)
	return id
}

// addTracks adds n matched tracks of the genre ("" = none) to a playlist;
// prefix keeps their paths and Spotify ids unique.
func (f *stationsFixture) addTracks(playlistID, prefix string, n int, genre string) {
	for i := 0; i < n; i++ {
		track := f.one(`INSERT INTO tracks (path, title) VALUES ($1, $1) RETURNING id::text`, fmt.Sprintf("/m/%s/%d", prefix, i))
		sp := fmt.Sprintf("sp-%s-%d", prefix, i)
		f.exec(`INSERT INTO playlist_items (playlist_id, spotify_track_id, title) VALUES ($1::uuid, $2, $2)`, playlistID, sp)
		f.exec(`INSERT INTO spotify_track_matches (spotify_track_id, track_id, method) VALUES ($1, $2::uuid, 'exact')`, sp, track)
		if genre != "" {
			f.exec(`INSERT INTO track_station_genres (track_id, genre, score, is_primary) VALUES ($1::uuid, $2, 1, true)`, track, genre)
		}
	}
}

func (f *stationsFixture) call(handler http.HandlerFunc, user auth.User, method, target, id, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, target, strings.NewReader(body))
	rctx := chi.NewRouteContext()
	rctx.URLParams.Add("id", id)
	req = req.WithContext(context.WithValue(auth.WithUser(req.Context(), user), chi.RouteCtxKey, rctx))
	rec := httptest.NewRecorder()
	handler(rec, req)
	return rec
}

func decode[T any](t *testing.T, rec *httptest.ResponseRecorder) T {
	t.Helper()
	var v T
	require.NoError(t, json.Unmarshal(rec.Body.Bytes(), &v), rec.Body.String())
	return v
}

func TestStationsCRUDAndPermissions(t *testing.T) {
	f := newStationsFixture(t)
	admin, alice := f.user("admin", true), f.user("alice", false)
	rock := f.playlist("rock", 3, "techno")

	bad := map[string]string{
		"no name":          `{"playlist_ids":["` + rock + `"]}`,
		"no playlists":     `{"name":"x"}`,
		"unknown playlist": `{"name":"x","playlist_ids":["6f1b8c6e-6a43-4e4b-9b1e-2b3f8d1a0c55"]}`,
		"unknown genre":    `{"name":"x","playlist_ids":["` + rock + `"],"genres":["nope"]}`,
		"non-station":      `{"name":"x","playlist_ids":["` + rock + `"],"genres":["other"]}`,
	}
	for name, body := range bad {
		rec := f.call(f.h.CreateStation, admin, http.MethodPost, "/stations", "", body)
		require.Equal(t, http.StatusBadRequest, rec.Code, name+": "+rec.Body.String())
	}

	rec := f.call(f.h.CreateStation, admin, http.MethodPost, "/stations", "", `{"name":" Techno ","playlist_ids":["`+rock+`"],"genres":["techno","techno"]}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	shared := decode[stations.Station](t, rec)
	require.True(t, shared.Shared)
	require.Equal(t, "Techno", shared.Name)
	require.Equal(t, []string{"techno"}, shared.Genres)
	require.Equal(t, 3, shared.TrackCount)

	// Everyone sees and plays the shared station; only admins change it.
	list := decode[map[string][]stations.Station](t, f.call(f.h.ListStations, alice, http.MethodGet, "/stations", "", ""))
	require.Len(t, list["stations"], 1)
	require.Equal(t, http.StatusOK, f.call(f.h.GetQueue, alice, http.MethodGet, "/q", shared.ID, "").Code)
	require.Equal(t, http.StatusForbidden, f.call(f.h.UpdateStation, alice, http.MethodPut, "/s", shared.ID, `{"name":"Mine"}`).Code)
	require.Equal(t, http.StatusForbidden, f.call(f.h.DeleteStation, alice, http.MethodDelete, "/s", shared.ID, "").Code)

	rec = f.call(f.h.UpdateStation, admin, http.MethodPut, "/s", shared.ID, `{"genres":[]}`)
	require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
	updated := decode[stations.Station](t, rec)
	require.Equal(t, "Techno", updated.Name, "name kept")
	require.Empty(t, updated.Genres)

	// A playlist in use cannot be deleted.
	require.Equal(t, http.StatusConflict, f.call(f.h.DeletePlaylist, admin, http.MethodDelete, "/p", rock, "").Code)

	// Non-admins create personal stations that stay private.
	rec = f.call(f.h.CreateStation, alice, http.MethodPost, "/stations", "", `{"name":"Mine","playlist_ids":["`+rock+`"]}`)
	require.Equal(t, http.StatusCreated, rec.Code)
	mine := decode[stations.Station](t, rec)
	require.False(t, mine.Shared)
	require.Equal(t, http.StatusNotFound, f.call(f.h.DeleteStation, admin, http.MethodDelete, "/s", mine.ID, "").Code)
	require.Equal(t, http.StatusNoContent, f.call(f.h.DeleteStation, alice, http.MethodDelete, "/s", mine.ID, "").Code)
	require.Equal(t, http.StatusNoContent, f.call(f.h.DeleteStation, admin, http.MethodDelete, "/s", shared.ID, "").Code)
	require.Equal(t, http.StatusNoContent, f.call(f.h.DeletePlaylist, admin, http.MethodDelete, "/p", rock, "").Code)
}

func TestStationSuggestionsAndGenreCounts(t *testing.T) {
	f := newStationsFixture(t)
	admin := f.user("admin", true)
	techno := f.playlist("techno-list", 30, "techno")
	mixed := f.playlist("mixed-list", 26, "techno")
	f.addTracks(mixed, "mixed-house", 10, "house")
	f.playlist("tiny", 3, "techno")
	_, err := f.h.pipeline.Run(f.ctx, "test", true) // Techno genre station: 59 tracks
	require.NoError(t, err)

	type suggestions struct {
		Suggestions []stations.Suggestion `json:"suggestions"`
	}
	names := func() []string {
		s := decode[suggestions](t, f.call(f.h.ListStationSuggestions, admin, http.MethodGet, "/s", "", ""))
		out := []string{}
		for _, x := range s.Suggestions {
			out = append(out, fmt.Sprintf("%s/%d", x.Name, x.TrackCount))
		}
		return out
	}
	// One whole playlist at a time, never split by genre; "tiny" (3) is
	// too small. Nothing for all playlists together: the genre stations
	// cover it.
	require.Equal(t, []string{"mixed-list/36", "techno-list/30"}, names())

	rec := f.call(f.h.DismissStationSuggestion, admin, http.MethodPost, "/d", "",
		`{"playlist_ids":["`+techno+`"]}`)
	require.Equal(t, http.StatusNoContent, rec.Code)
	require.Equal(t, []string{"mixed-list/36"}, names())
	rec = f.call(f.h.DismissStationSuggestion, admin, http.MethodPost, "/d", "",
		`{"playlist_ids":["`+techno+`","`+mixed+`"]}`)
	require.Equal(t, http.StatusBadRequest, rec.Code, "suggestions are for one playlist")

	// A station of part of the playlist leaves the suggestion; one of the
	// whole playlist accepts it.
	rec = f.call(f.h.CreateStation, admin, http.MethodPost, "/stations", "", `{"name":"Mixed techno","playlist_ids":["`+mixed+`"],"genres":["techno"]}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	require.Equal(t, []string{"mixed-list/36"}, names())
	rec = f.call(f.h.CreateStation, admin, http.MethodPost, "/stations", "", `{"name":"Mixed","playlist_ids":["`+mixed+`"]}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	require.Equal(t, []string{}, names())

	counts := decode[stations.PoolGenres](t, f.call(f.h.ListStationGenres, admin, http.MethodGet,
		"/stations/genres?playlist_ids="+techno+","+mixed, "", ""))
	require.Equal(t, 66, counts.Tracks)
	require.Equal(t, []stations.GenreCount{
		{Genre: stations.Genre{ID: "techno", Name: "Techno"}, Tracks: 56},
		{Genre: stations.Genre{ID: "house", Name: "House & Disco"}, Tracks: 10},
	}, counts.Genres)
	counts = decode[stations.PoolGenres](t, f.call(f.h.ListStationGenres, admin, http.MethodGet,
		"/stations/genres?all_playlists=true", "", ""))
	require.Equal(t, 69, counts.Tracks)
	require.Equal(t, http.StatusBadRequest, f.call(f.h.ListStationGenres, admin, http.MethodGet, "/stations/genres", "", "").Code)
}

func TestEnhanceMixesInLibraryPicks(t *testing.T) {
	f := newStationsFixture(t)
	admin := f.user("admin", true)
	list := f.playlist("list", 30, "techno")
	// Five library songs that sound like the playlist, outside it.
	for i := 0; i < 5; i++ {
		track := f.one(`INSERT INTO tracks (path, title) VALUES ($1, $1) RETURNING id::text`, fmt.Sprintf("/m/pick/%d", i))
		f.exec(`INSERT INTO playlist_library_picks (playlist_id, track_id, hits, similarity) VALUES ($1::uuid, $2::uuid, 1, 0.9)`, list, track)
	}

	// Picks never count towards a suggestion or the editor's pool.
	s := decode[struct {
		Suggestions []stations.Suggestion `json:"suggestions"`
	}](t, f.call(f.h.ListStationSuggestions, admin, http.MethodGet, "/s", "", ""))
	require.Len(t, s.Suggestions, 1)
	require.Equal(t, 30, s.Suggestions[0].TrackCount)
	counts := decode[stations.PoolGenres](t, f.call(f.h.ListStationGenres, admin, http.MethodGet, "/stations/genres?playlist_ids="+list, "", ""))
	require.Equal(t, 30, counts.Tracks)

	// A playlist station plays just the playlist until Enhance is on.
	rec := f.call(f.h.CreateStation, admin, http.MethodPost, "/stations", "", `{"name":"List","playlist_ids":["`+list+`"]}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	st := decode[stations.Station](t, rec)
	require.False(t, st.Enhance)
	require.Equal(t, 30, st.TrackCount)

	rec = f.call(f.h.UpdateStation, admin, http.MethodPut, "/stations/"+st.ID, st.ID, `{"enhance":true}`)
	require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
	st = decode[stations.Station](t, rec)
	require.True(t, st.Enhance)
	require.Equal(t, 35, st.TrackCount)

	// Changing something else keeps Enhance.
	rec = f.call(f.h.UpdateStation, admin, http.MethodPut, "/stations/"+st.ID, st.ID, `{"name":"Renamed"}`)
	require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
	require.True(t, decode[stations.Station](t, rec).Enhance)

	rec = f.call(f.h.CreateStation, admin, http.MethodPost, "/stations", "", `{"name":"Enhanced","playlist_ids":["`+list+`"],"enhance":true}`)
	require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
	require.Equal(t, 35, decode[stations.Station](t, rec).TrackCount)
}

func TestBrowseTreeAndVoiceSearch(t *testing.T) {
	f := newStationsFixture(t)
	admin := f.user("admin", true)
	technoList := f.playlist("Techno Bunker", 3, "techno")
	houseList := f.playlist("House Party", 2, "house")
	f.exec(`UPDATE playlists SET name = spotify_id`)
	// Two tracks by one artist in the house list.
	artist := f.one(`INSERT INTO artists (name) VALUES ('Amelie Lens') RETURNING id::text`)
	f.exec(`UPDATE tracks SET artist_id = $1::uuid WHERE path LIKE '/m/House Party/%'`, artist)

	create := func(body string) stations.Station {
		rec := f.call(f.h.CreateStation, admin, http.MethodPost, "/stations", "", body)
		require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
		return decode[stations.Station](t, rec)
	}
	techno := create(`{"name":"Bunker Techno","playlist_ids":["` + technoList + `"],"genres":["techno"]}`)
	house := create(`{"name":"Party","playlist_ids":["` + houseList + `"],"genres":["house"]}`)
	mixed := create(`{"name":"Everything","playlist_ids":["` + technoList + `","` + houseList + `"]}`)
	// Without genres of its own, Everything is listed under the genres of
	// at least 20% of its songs: techno (3 of 5), then house (2 of 5).
	require.Equal(t, []string{"techno", "house"}, mixed.MainGenres)
	require.Empty(t, techno.MainGenres)

	browse := func(node string) (int, stations.BrowseNode) {
		rec := f.call(f.h.Browse, admin, http.MethodGet, "/browse?node="+node, "", "")
		if rec.Code != http.StatusOK {
			return rec.Code, stations.BrowseNode{}
		}
		return rec.Code, decode[stations.BrowseNode](t, rec)
	}
	ids := func(n stations.BrowseNode) []string {
		var out []string
		for _, it := range n.Items {
			out = append(out, it.ID)
		}
		return out
	}

	_, root := browse("")
	require.Equal(t, []string{"stations", "recent", "genres", "playlists"}, ids(root))

	_, all := browse("stations")
	require.Len(t, all.Items, 3)
	item := all.Items[0] // sorted by name: Bunker Techno
	require.Equal(t, "station:"+techno.ID, item.ID)
	require.True(t, item.Playable)
	require.Equal(t, "3 tracks · Techno", item.Subtitle)
	require.Equal(t, "/api/stations/"+techno.ID+"/cover", item.ArtworkURL)

	_, genres := browse("genres")
	require.Equal(t, []string{"genre:techno", "genre:house"}, ids(genres))
	_, technoNode := browse("genre:techno")
	require.Equal(t, "Techno", technoNode.Title)
	require.Equal(t, []string{"station:" + techno.ID, "station:" + mixed.ID}, ids(technoNode))
	require.Equal(t, "2 stations", genres.Items[0].Subtitle)
	_, houseNode := browse("genre:house")
	require.Equal(t, []string{"station:" + house.ID, "station:" + mixed.ID}, ids(houseNode))

	_, lists := browse("playlists")
	require.Equal(t, []string{"playlist:" + houseList, "playlist:" + technoList}, ids(lists))
	_, inList := browse("playlist:" + houseList)
	require.ElementsMatch(t, []string{"station:" + house.ID, "station:" + mixed.ID}, ids(inList))

	// Recently played: most recent first.
	track := f.one(`SELECT id::text FROM tracks LIMIT 1`)
	f.exec(`INSERT INTO listening_history (user_id, track_id, station_id, played_at) VALUES
		($1::uuid, $2::uuid, $3::uuid, NOW() - INTERVAL '1 hour'), ($1::uuid, $2::uuid, $4::uuid, NOW())`,
		admin.ID, track, techno.ID, mixed.ID)
	_, recent := browse("recent")
	require.Equal(t, []string{"station:" + mixed.ID, "station:" + techno.ID}, ids(recent))

	for _, bad := range []string{"nope", "genre:nope", "playlist:not-a-uuid", "playlist:6f1b8c6e-6a43-4e4b-9b1e-2b3f8d1a0c55"} {
		code, _ := browse(bad)
		require.Equal(t, http.StatusNotFound, code, bad)
	}

	search := func(q string) []string {
		rec := f.call(f.h.SearchStations, admin, http.MethodGet, "/search/stations?q="+strings.ReplaceAll(q, " ", "+"), "", "")
		require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
		var out []string
		for _, h := range decode[struct {
			Results []stations.SearchHit `json:"results"`
		}](t, rec).Results {
			out = append(out, h.Reason+":"+h.Title)
		}
		return out
	}
	require.Equal(t, []string{"station:Everything"}, search("play everything on OwnWave"))
	// Name match beats genre match; "Everything" plays the Techno Bunker playlist.
	require.Equal(t, []string{"station:Bunker Techno", "playlist:Everything"}, search("techno radio"))
	require.Equal(t, []string{"genre:Party", "playlist:Everything"}, search("play house music"))
	// "disco" only names the genre ("House & Disco"): a main genre ranks below a chosen one.
	require.Equal(t, []string{"genre:Party", "genre:Everything"}, search("disco"))
	// "house party" is no genre name ("House & Disco"): only the playlist name matches.
	require.Equal(t, []string{"playlist:Everything", "playlist:Party"}, search("house party"))
	require.Equal(t, []string{"artist:Party", "artist:Everything"}, search("amelie lens"), "the station with the larger share first")
	require.Empty(t, search("nope"))
}

func TestCleanQuery(t *testing.T) {
	for in, want := range map[string]string{
		"play techno radio on OwnWave": "techno",
		"Play Hard Techno":             "Hard Techno",
		"listen to drum and bass mix":  "drum and bass",
		"house":                        "house",
	} {
		require.Equal(t, want, stations.CleanQuery(in), in)
	}
}
