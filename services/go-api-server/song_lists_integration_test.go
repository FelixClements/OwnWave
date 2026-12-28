//go:build integration

package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"testing"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
)

// getJSON calls a handler and returns the decoded body.
func (f *stationsFixture) getJSON(handler http.HandlerFunc, user auth.User, target, id string) map[string]any {
	f.t.Helper()
	rec := f.call(handler, user, http.MethodGet, target, id, "")
	require.Equal(f.t, http.StatusOK, rec.Code, target+": "+rec.Body.String())
	require.NotContains(f.t, rec.Body.String(), "/m/", "file paths stay on the server")
	var body map[string]any
	require.NoError(f.t, json.Unmarshal(rec.Body.Bytes(), &body))
	return body
}

// songsIn finds every song in a response, by id.
func songsIn(body any) map[string]map[string]any {
	out := map[string]map[string]any{}
	var walk func(v any)
	walk = func(v any) {
		switch x := v.(type) {
		case map[string]any:
			if id, ok := x["track_id"].(string); ok {
				out[id] = x
			} else if _, ok := x["duration_seconds"]; ok && x["songs"] == nil {
				out[x["id"].(string)] = x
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
	return out
}

// Every list of songs carries what a player needs: the length, the artists,
// whether the user liked or banned the song through any of its copies, and
// the release.
func TestSongListsCarryWhatAPlayerNeeds(t *testing.T) {
	f := newStationsFixture(t)
	user, other := f.user("listener", false), f.user("other", false)
	liked := f.song("liked.flac", "Tune Liked", "Virtua", "Big Album", 1)
	banned := f.song("banned.flac", "Tune Banned", "Virtua", "Big Album", 2)
	plain := f.song("plain.flac", "Tune Plain", "Virtua", "Big Album", 3)
	loose := f.song("loose.flac", "Tune Loose", "Virtua", "Unknown Album", 0)
	// The user rated a worse copy, on another release.
	for path, title := range map[string]string{"liked.mp3": "Tune Liked", "banned.mp3": "Tune Banned"} {
		worse := f.song(path, title, "Virtua", "Another Album", 1)
		f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, worse)
	}
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback)
		SELECT $1::uuid, id, CASE WHEN path = '/m/liked.mp3' THEN 'like' ELSE 'ban' END
		FROM tracks WHERE path IN ('/m/liked.mp3', '/m/banned.mp3')`, user.ID)
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) VALUES ($1::uuid, $2::uuid, 'like')`, other.ID, plain)
	album := f.one(`SELECT id::text FROM releases WHERE title = 'Big Album'`)

	list := f.one(`INSERT INTO playlists (spotify_id, name) VALUES ('list', 'List') RETURNING id::text`)
	f.exec(`INSERT INTO playlist_items (playlist_id, spotify_track_id, title) VALUES ($1::uuid, 'missing', 'Missing')`, list)
	for _, id := range []string{liked, banned, plain, loose} {
		f.exec(`INSERT INTO playlist_items (playlist_id, spotify_track_id, title) VALUES ($1::uuid, $2, 'Item')`, list, id)
		f.exec(`INSERT INTO spotify_track_matches (spotify_track_id, track_id, method) VALUES ($1::text, $1::uuid, 'exact')`, id)
		f.exec(`INSERT INTO listening_history (user_id, track_id) VALUES ($1::uuid, $2::uuid)`, user.ID, id)
	}
	f.runPipeline()

	for name, c := range map[string]struct {
		handler http.HandlerFunc
		target  string
		id      string
		artists string
	}{
		"library":     {f.h.ListTracks, "/", "", "artists"},
		"filter":      {f.h.ListTracks, "/?q=tune", "", "artists"},
		"search":      {f.h.Search, "/?q=tune", "", "artists"},
		"artist page": {f.h.GetArtist, "/", f.artistID("virtua"), "artists"},
		"history":     {f.h.ListHistory, "/", "", "artists"},
		"playlist":    {f.h.GetPlaylist, "/", list, "local_artists"},
		"matched":     {f.h.GetPlaylist, "/?items=matched", list, "local_artists"},
	} {
		songs := songsIn(f.getJSON(c.handler, user, c.target, c.id))
		for id, want := range map[string]struct {
			liked, banned bool
			release       any
		}{
			liked:  {true, false, album},
			banned: {false, true, album},
			plain:  {false, false, album},
			// Songs without an album tag have no release.
			loose: {false, false, nil},
		} {
			song := songs[id]
			require.NotNil(t, song, name)
			require.Equal(t, 200.0, song["duration_seconds"], name)
			require.Equal(t, want.liked, song["liked"], name)
			require.Equal(t, want.banned, song["banned"], name)
			require.Equal(t, want.release, song["release_id"], name)
			require.Equal(t, []any{map[string]any{"id": f.artistID("virtua"), "name": "Virtua"}}, song[c.artists], name)
		}
	}

	// The feedback lists hold the files the user rated.
	for kind, path := range map[string]string{"like": "/m/liked.mp3", "ban": "/m/banned.mp3"} {
		id := f.one(`SELECT id::text FROM tracks WHERE path = $1`, path)
		song := songsIn(f.getJSON(f.h.ListFeedback, user, "/?feedback="+kind, ""))[id]
		require.NotNil(t, song, kind)
		require.Equal(t, 200.0, song["duration_seconds"])
		require.Equal(t, kind == "like", song["liked"])
		require.Equal(t, kind == "ban", song["banned"])
		require.Equal(t, f.one(`SELECT id::text FROM releases WHERE title = 'Another Album'`), song["release_id"])
		require.NotEmpty(t, song["artists"])
	}

	// A playlist item without a local file has none of it.
	for _, item := range f.getJSON(f.h.GetPlaylist, user, "/?items=missing", list)["items"].([]any) {
		for _, field := range []string{"track_id", "duration_seconds", "liked", "banned", "release_id", "local_artists"} {
			require.NotContains(t, item, field)
		}
	}
}

// The station queue names the release too, so a player can link to it.
func TestQueueNamesTheRelease(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	song := f.song("a.flac", "Song", "Virtua", "Big Album", 1)
	loose := f.song("b.flac", "Loose", "Akraa", "Unknown Album", 1)
	list := f.one(`INSERT INTO playlists (spotify_id, name) VALUES ('list', 'List') RETURNING id::text`)
	for _, id := range []string{song, loose} {
		f.exec(`INSERT INTO playlist_items (playlist_id, spotify_track_id, title) VALUES ($1::uuid, $2, 'Item')`, list, id)
		f.exec(`INSERT INTO spotify_track_matches (spotify_track_id, track_id, method) VALUES ($1::text, $1::uuid, 'exact')`, id)
	}
	station := f.one(`INSERT INTO stations (name) VALUES ('Station') RETURNING id::text`)
	f.exec(`INSERT INTO station_playlists (station_id, playlist_id) VALUES ($1::uuid, $2::uuid)`, station, list)

	songs := songsIn(f.getJSON(f.h.GetQueue, user, "/", station))
	require.Len(t, songs, 2)
	require.Equal(t, f.one(`SELECT id::text FROM releases WHERE title = 'Big Album'`), songs[song]["release_id"])
	require.NotContains(t, songs[loose], "release_id")
}

// Liked songs, bans and the history can be read to the end, page by page,
// also when many rows have the same time.
func TestFeedbackAndHistoryPaging(t *testing.T) {
	f := newStationsFixture(t)
	user, other := f.user("listener", false), f.user("other", false)
	f.exec(`INSERT INTO tracks (path, title) SELECT '/m/' || i, 'Song ' || i FROM generate_series(1, 260) i`)
	for _, kind := range []string{"like", "ban"} {
		// Songs 1 to 250, five at a time at one moment, the highest last.
		f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback, created_at)
			SELECT $1::uuid, id, $2, TIMESTAMPTZ '2026-01-01' + make_interval(mins => substr(path, 4)::int / 5)
			FROM tracks WHERE substr(path, 4)::int <= 250`, user.ID, kind)
	}
	f.exec(`INSERT INTO listening_history (user_id, track_id, played_at)
		SELECT $1::uuid, id, TIMESTAMPTZ '2026-01-01' + make_interval(mins => substr(path, 4)::int / 5)
		FROM tracks WHERE substr(path, 4)::int <= 250`, user.ID)
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) SELECT $1::uuid, id, 'like' FROM tracks`, other.ID)
	f.exec(`INSERT INTO listening_history (user_id, track_id) SELECT $1::uuid, id FROM tracks`, other.ID)

	for _, c := range []struct {
		name, list, id string
		handler        http.HandlerFunc
		query          url.Values
		defaultLimit   int
	}{
		{"liked", "tracks", "id", f.h.ListFeedback, url.Values{"feedback": {"like"}}, 100},
		{"banned", "tracks", "id", f.h.ListFeedback, url.Values{"feedback": {"ban"}}, 100},
		{"history", "history", "track_id", f.h.ListHistory, url.Values{}, 50},
	} {
		page := func(params ...string) []string {
			t.Helper()
			q := url.Values{}
			for k, v := range c.query {
				q[k] = v
			}
			for i := 0; i < len(params); i += 2 {
				q.Set(params[i], params[i+1])
			}
			body := f.getJSON(c.handler, user, "/?"+q.Encode(), "")
			require.Equal(t, 250.0, body["total"], c.name)
			ids := []string{}
			for _, song := range body[c.list].([]any) {
				ids = append(ids, song.(map[string]any)[c.id].(string))
			}
			return ids
		}

		var all []string
		for offset := 0; offset < 280; offset += 70 {
			all = append(all, page("limit", "70", "offset", fmt.Sprint(offset))...)
		}
		require.Len(t, all, 250, c.name)
		seen := map[string]bool{}
		minute := 1 << 30
		for _, id := range all {
			require.False(t, seen[id], "%s: a song twice", c.name)
			seen[id] = true
			var m int
			require.NoError(t, f.pool.QueryRow(f.ctx, `SELECT substr(path, 4)::int / 5 FROM tracks WHERE id = $1::uuid`, id).Scan(&m))
			require.LessOrEqual(t, m, minute, "%s: newest first", c.name)
			minute = m
		}

		require.Equal(t, all[:c.defaultLimit], page(), "%s: as before without parameters", c.name)
		require.Equal(t, all[:200], page("limit", "1000"), "%s: at most 200", c.name)
		require.Equal(t, all[200:], page("limit", "200", "offset", "200"), c.name)
		require.Empty(t, page("offset", "250"), c.name)
		require.Equal(t, all[:c.defaultLimit], page("limit", "-1", "offset", "-5"), c.name)
		require.Equal(t, all[:c.defaultLimit], page("limit", "x", "offset", "x"), c.name)
	}
}

// Pages of the library do not overlap when songs share a title.
func TestLibraryPagesAreStable(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	f.exec(`INSERT INTO tracks (path, title) SELECT '/m/' || i, 'Intro' FROM generate_series(1, 60) i`)
	want := f.one(`SELECT string_agg(id::text, ' ' ORDER BY id) FROM tracks`)
	got := ""
	for offset := 0; offset < 60; offset += 7 {
		body := f.getJSON(f.h.ListTracks, user, fmt.Sprintf("/?limit=7&offset=%d", offset), "")
		for _, song := range body["tracks"].([]any) {
			got += " " + song.(map[string]any)["id"].(string)
		}
	}
	require.Equal(t, " "+want, got)
	f.getJSON(f.h.ListTracks, user, "/?offset=-1", "")
}

// One song by itself has all that it has in a list, and its loudness.
func TestTrackCarriesWhatAListDoes(t *testing.T) {
	f := newStationsFixture(t)
	s, other := f.signIn("listener", false), f.signIn("other", false)
	song := f.song("song.flac", "Song", "Virtua; Akraa", "Big Album", 3)
	loose := f.song("loose.flac", "Loose", "Virtua", "Unknown Album", 0)
	album := f.one(`INSERT INTO albums (title) VALUES ('Big Album') RETURNING id::text`)
	f.exec(`UPDATE tracks SET disc_number = 2, channels = 2, album_id = $2::uuid WHERE id = $1::uuid`, song, album)
	f.exec(`INSERT INTO audio_features (track_id, loudness) VALUES ($1::uuid, -9.5)`, song)
	f.runPipeline()
	s.do(http.StatusNoContent, http.MethodPost, "/api/tracks/"+song+"/feedback", fields{"feedback": "like"})

	got := s.do(http.StatusOK, http.MethodGet, "/api/tracks/"+song, nil)
	require.Equal(t, fields{
		"id": song, "title": "Song", "artist": "Virtua; Akraa", "album": "Big Album", "disc_number": 2.0, "track_number": 3.0,
		"artists":          []any{fields{"id": f.artistID("virtua"), "name": "Virtua"}, fields{"id": f.artistID("akraa"), "name": "Akraa"}},
		"duration_seconds": 200.0, "sample_rate": 44100.0, "channels": 2.0, "loudness": -9.5,
		"release_id": f.releaseID("Big Album"), "liked": true, "banned": false,
	}, got)
	listed := songsIn(s.do(http.StatusOK, http.MethodGet, "/api/tracks", nil))
	delete(got, "loudness")
	require.Equal(t, listed[song], got)
	require.Equal(t, false, other.do(http.StatusOK, http.MethodGet, "/api/tracks/"+song, nil)["liked"])
	require.Equal(t, listed[loose], s.do(http.StatusOK, http.MethodGet, "/api/tracks/"+loose, nil), "no release without an album tag")
	s.do(http.StatusNotFound, http.MethodGet, "/api/tracks/"+noSuchID, nil)

	// A station's queue names the disc as well.
	f.neighbours(loose, song)
	require.EqualValues(t, 2, s.queue(s.songStation(loose)["id"].(string))[1]["disc_number"])
}
