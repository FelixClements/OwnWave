//go:build integration

package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/library"
	"ownwave/api/internal/testutil/testffmpeg"
)

// song adds a library file as the scan stores it; release "" is none.
func (f *stationsFixture) song(path, title, credit, release string, number int) string {
	f.t.Helper()
	artist := f.one(`INSERT INTO artists (name) VALUES ($1) ON CONFLICT (name) DO UPDATE SET name = EXCLUDED.name RETURNING id::text`, credit)
	id := f.one(`INSERT INTO tracks (path, title, artist_id, duration_seconds, sample_rate, track_number)
		VALUES ('/m/' || $1, $2, $3::uuid, 200, 44100, NULLIF($4, 0)) RETURNING id::text`, path, title, artist, number)
	if release != "" {
		f.exec(`INSERT INTO releases (folder, title) VALUES ('/m', $1) ON CONFLICT DO NOTHING`, release)
		f.exec(`UPDATE tracks SET release_id = (SELECT id FROM releases WHERE title = $2) WHERE id = $1::uuid`, id, release)
	}
	return id
}

func (f *stationsFixture) genre(trackID, genre string) {
	f.t.Helper()
	f.exec(`INSERT INTO track_station_genres (track_id, genre, score, is_primary) VALUES ($1::uuid, $2, 1, true)`, trackID, genre)
}

func (f *stationsFixture) runPipeline() {
	f.t.Helper()
	_, err := f.h.pipeline.Run(f.ctx, "test", true)
	require.NoError(f.t, err)
}

func (f *stationsFixture) artistID(key string) string {
	f.t.Helper()
	return f.one(`SELECT id::text FROM credited_artists WHERE name_key = $1`, key)
}

func TestArtistPage(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)

	b2 := f.song("b2.flac", "Second", "Virtua", "Big Album", 2)
	b1 := f.song("b1.flac", "First", "Virtua; Akraa", "Big Album", 1)
	b0 := f.song("b0.flac", "Unnumbered", "Virtua", "Big Album", 0)
	single := f.song("s.flac", "Single", "Akraa feat. Virtua", "A Single", 1)
	loose := f.song("l.flac", "Loose", "Virtua", "", 0)
	untagged := f.song("u.flac", "Untagged", "Virtua", "Unknown Album", 0)
	f.song("other.flac", "Other", "Someone", "Big Album", 3)
	// A worse copy of First, on another release.
	worse := f.song("b1.mp3", "First", "Virtua; Akraa", "A Single", 2)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, worse)
	// 2 of 6 songs are techno, 2 house, 1 metal (17%), 1 unsure.
	for id, genre := range map[string]string{b1: "techno", b2: "techno", b0: "house", single: "house", loose: "metal"} {
		f.genre(id, genre)
	}
	f.runPipeline()

	get := func(id string) *httptest.ResponseRecorder {
		return f.call(f.h.GetArtist, user, http.MethodGet, "/api/artists/"+id, id, "")
	}
	rec := get(f.artistID("virtua"))
	require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
	page := decode[ArtistPage](t, rec)
	require.Equal(t, "Virtua", page.Name)
	require.Equal(t, 6, page.SongCount, "the copy of First counts once")
	require.Equal(t, []string{"house", "techno"}, page.MainGenres)
	type release struct {
		title string
		songs []string
	}
	var got []release
	for _, r := range page.Releases {
		out := release{title: "-"}
		if r.Title != nil {
			require.NotNil(t, r.ID)
			out.title = *r.Title
		}
		for _, s := range r.Songs {
			out.songs = append(out.songs, s.ID)
		}
		got = append(got, out)
	}
	require.Equal(t, []release{
		{"Big Album", []string{b1, b2, b0}},
		{"A Single", []string{single}},
		{"-", []string{loose, untagged}},
	}, got)
	first := page.Releases[0].Songs[0]
	require.Equal(t, "Virtua; Akraa", *first.Artist)
	require.Len(t, first.Artists, 2)
	require.Equal(t, f.artistID("akraa"), first.Artists[1].ID)

	require.Equal(t, http.StatusNotFound, get("6f1b8c6e-6a43-4e4b-9b1e-2b3f8d1a0c55").Code)
	require.Equal(t, http.StatusBadRequest, get("nope").Code)

	// The scan removed every song and the pipeline has not run yet. Who follows
	// the artist still has the page.
	require.NoError(t, f.h.personal.Follow(f.ctx, user.ID, f.artistID("virtua")))
	f.exec(`DELETE FROM tracks`)
	require.Equal(t, http.StatusNotFound, get(f.artistID("akraa")).Code)
	rec = get(f.artistID("virtua"))
	require.Equal(t, http.StatusOK, rec.Code)
	require.JSONEq(t, `{"id":"`+f.artistID("virtua")+`","name":"Virtua","song_count":0,"main_genres":[],"releases":[],"similar_count":0,"followed":true}`, rec.Body.String())
}

func TestArtistCover(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	f.song("a", "One", "Virtua", "Album", 1)
	f.song("b", "Two", "Virtua; Akraa", "Album", 2)
	f.runPipeline()
	_, music := useFakeCovers(f)
	cover := func(id string) *httptest.ResponseRecorder {
		return f.call(f.h.GetArtistCover, user, http.MethodGet, "/api/artists/"+id+"/cover", id, "")
	}

	rec := cover(f.artistID("virtua"))
	require.Equal(t, http.StatusNoContent, rec.Code, "no song has art")
	require.Equal(t, "private, max-age=86400", rec.Header().Get("Cache-Control"))

	retag(t, filepath.Join(music, "b"), "cover")
	for _, artist := range []string{"virtua", "akraa"} {
		rec = cover(f.artistID(artist))
		require.Equal(t, http.StatusOK, rec.Code, artist)
		require.Equal(t, "image/jpeg", rec.Header().Get("Content-Type"))
		require.Equal(t, testffmpeg.JPEG, rec.Body.String())
	}
	require.Equal(t, http.StatusNotFound, cover("6f1b8c6e-6a43-4e4b-9b1e-2b3f8d1a0c55").Code)
	require.Equal(t, http.StatusBadRequest, cover("nope").Code)
}

func TestArtistListAndSearch(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	for i, credit := range []string{
		"Carl Cox", "Carl Cox; Fatboy Slim", "Nina Kraviz; Carl Cox", "Carla Bley", "Tom Carlson",
		"AC/DC", "KI/KI", "Earth, Wind & Fire", "Beyoncé", "Beyoncé", "beyonce", "!!!", "100% Pure", "Unknown Artist",
	} {
		f.song(string(rune('a'+i)), "Title "+string(rune('a'+i)), credit, "", 0)
	}
	// A second file of the first song.
	f.song("copy", "Title a", "Carl Cox", "", 0)
	f.runPipeline()

	named := func(list []library.Artist) map[string]int {
		out := map[string]int{}
		for _, a := range list {
			require.NotEmpty(t, a.ID)
			out[a.Name] = a.SongCount
		}
		return out
	}
	all := decode[struct{ Artists []library.Artist }](t, f.call(f.h.ListArtists, user, http.MethodGet, "/api/artists", "", "")).Artists
	require.Equal(t, map[string]int{
		"Carl Cox": 3, "Fatboy Slim": 1, "Nina Kraviz": 1, "Carla Bley": 1, "Tom Carlson": 1, "AC/DC": 1, "KI/KI": 1,
		"Earth, Wind & Fire": 1, "Beyoncé": 3, "!!!": 1, "100% Pure": 1,
	}, named(all))

	for query, want := range map[string][]string{
		"carl cox":   {"Carl Cox"},
		"Cox, Carl!": {"Carl Cox"},
		"CARL":       {"Carl Cox", "Carla Bley", "Tom Carlson"}, // most songs first, then later words
		"beyonce":    {"Beyoncé"},
		"BEYONCÉ":    {"Beyoncé"},
		"ac/dc":      {"AC/DC"},
		"ki/ki":      {"KI/KI"},
		"earth fire": {"Earth, Wind & Fire"},
		"!!!":        {"!!!"},
		"100%":       {"100% Pure"},
		"0%":         nil, // not the start of a word, and % is no pattern
		"unknown":    nil,
		" ":          nil,
	} {
		rec := f.call(f.h.Search, user, http.MethodGet, "/api/search?q="+url.QueryEscape(query), "", "")
		require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
		var names []string
		for _, a := range decode[library.SearchResults](t, rec).Artists {
			names = append(names, a.Name)
			require.Positive(t, a.SongCount)
		}
		require.Equal(t, want, names, query)
	}
}

// Every response with a song's artist text names the credited artists, and
// the text stays as it was.
func TestSongsCarryTheirArtists(t *testing.T) {
	f := newStationsFixture(t)
	admin := f.user("admin", true)
	track := f.song("a.flac", "Obsidian", "Virtua; Akraa", "Album", 1)
	list := f.one(`INSERT INTO playlists (spotify_id, name) VALUES ('list', 'List') RETURNING id::text`)
	f.exec(`INSERT INTO playlist_items (playlist_id, spotify_track_id, title) VALUES ($1::uuid, 'sp', 'Obsidian'), ($1::uuid, 'missing', 'Missing')`, list)
	f.exec(`INSERT INTO spotify_track_matches (spotify_track_id, track_id, method) VALUES ('sp', $1::uuid, 'exact')`, track)
	f.runPipeline()
	station := f.one(`INSERT INTO stations (name) VALUES ('Station') RETURNING id::text`)
	f.exec(`INSERT INTO station_playlists (station_id, playlist_id) VALUES ($1::uuid, $2::uuid)`, station, list)
	other := f.one(`INSERT INTO stations (name, all_playlists) VALUES ('Other', TRUE) RETURNING id::text`)
	f.exec(`INSERT INTO station_hidden_tracks (user_id, station_id, track_id) VALUES ($1::uuid, $2::uuid, $3::uuid)`, admin.ID, other, track)
	f.exec(`INSERT INTO listening_history (user_id, track_id) VALUES ($1::uuid, $2::uuid)`, admin.ID, track)
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) VALUES ($1::uuid, $2::uuid, 'like')`, admin.ID, track)
	f.exec(`INSERT INTO playlist_library_picks (playlist_id, track_id, hits, similarity) VALUES ($1::uuid, $2::uuid, 1, 0.9)`, list, track)
	f.exec(`INSERT INTO genre_corrections (track_id, genre) VALUES ($1::uuid, 'techno')`, track)
	f.exec(`INSERT INTO track_genre_decisions (track_id, source, unsure_reason, catalog_version) VALUES ($1::uuid, 'unsure', 'no_audio', 'v')`, track)

	want := []any{
		map[string]any{"id": f.artistID("virtua"), "name": "Virtua"},
		map[string]any{"id": f.artistID("akraa"), "name": "Akraa"},
	}
	for _, c := range []struct {
		name    string
		handler http.HandlerFunc
		target  string
		id      string
		text    string
		artists string
	}{
		{"library", f.h.ListTracks, "/?q=obsidian", "", "artist", "artists"},
		{"search", f.h.Search, "/?q=obsidian", "", "artist", "artists"},
		{"history", f.h.ListHistory, "/", "", "artist", "artists"},
		{"feedback", f.h.ListFeedback, "/?feedback=like", "", "artist", "artists"},
		{"queue", f.h.GetQueue, "/", station, "artist", "artists"},
		{"hidden tracks", f.h.ListHiddenTracks, "/", other, "artist", "artists"},
		{"playlist", f.h.GetPlaylist, "/", list, "local_artist", "local_artists"},
		{"picks", f.h.ListPlaylistPicks, "/", list, "artist", "artists"},
		{"artist page", f.h.GetArtist, "/", f.artistID("akraa"), "artist", "artists"},
		{"genre review", f.h.AdminGenreReview, "/", "", "artist", "artists"},
		{"genre decision", f.h.AdminGenreDecision, "/", track, "artist", "artists"},
		{"genre corrections", f.h.AdminGenreCorrections, "/", "", "track_artist", "track_artists"},
	} {
		rec := f.call(c.handler, admin, http.MethodGet, c.target, c.id, "")
		require.Equal(t, http.StatusOK, rec.Code, c.name+": "+rec.Body.String())
		var body any
		require.NoError(t, json.Unmarshal(rec.Body.Bytes(), &body))
		songs := 0
		var walk func(v any)
		walk = func(v any) {
			switch x := v.(type) {
			case map[string]any:
				if x[c.text] != nil {
					songs++
					require.Equal(t, "Virtua; Akraa", x[c.text], c.name)
					require.Equal(t, want, x[c.artists], c.name)
				}
				for _, v := range x {
					walk(v)
				}
			case []any:
				for _, v := range x {
					walk(v)
				}
			}
		}
		walk(body)
		require.Equal(t, 1, songs, c.name+": "+rec.Body.String())
	}
}
