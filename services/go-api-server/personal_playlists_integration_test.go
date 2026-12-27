//go:build integration

package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
	"ownwave/api/internal/testutil/testdb"
	"ownwave/api/internal/testutil/testffmpeg"
)

const personalPath = "/api/personal-playlists"

// session is a signed-in user who calls the API through the router, so that
// a test covers the routes and who may use them.
type session struct {
	f      *stationsFixture
	router http.Handler
	user   auth.User
	token  string
}

func (f *stationsFixture) signIn(name string, admin bool) *session {
	f.t.Helper()
	_, err := f.h.auth.CreateUser(f.ctx, name, "correct horse battery")
	require.NoError(f.t, err)
	f.exec(`UPDATE users SET is_admin = $2 WHERE username = $1`, name, admin)
	token, user, _, err := f.h.auth.LoginDevice(f.ctx, name, "correct horse battery", "phone")
	require.NoError(f.t, err)
	return &session{f: f, router: newRouter(f.h, ""), user: user, token: token}
}

func (s *session) send(method, path, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+s.token)
	rec := httptest.NewRecorder()
	s.router.ServeHTTP(rec, req)
	return rec
}

// do sends a request that must get this status and returns the answer.
func (s *session) do(want int, method, path string, body any) map[string]any {
	s.f.t.Helper()
	text := ""
	if body != nil {
		b, err := json.Marshal(body)
		require.NoError(s.f.t, err)
		text = string(b)
	}
	rec := s.send(method, path, text)
	require.Equal(s.f.t, want, rec.Code, "%s %s %s: %s", method, path, text, rec.Body.String())
	out := map[string]any{}
	if want < 300 && rec.Body.Len() > 0 {
		require.NotContains(s.f.t, rec.Body.String(), `"path"`, "file paths stay on the server")
		require.NoError(s.f.t, json.Unmarshal(rec.Body.Bytes(), &out))
	}
	return out
}

type fields = map[string]any

// newList makes a personal playlist and returns its path.
func (s *session) newList(name string, trackIDs ...string) string {
	s.f.t.Helper()
	path := personalPath + "/" + s.do(http.StatusCreated, http.MethodPost, personalPath, fields{"name": name})["id"].(string)
	if len(trackIDs) > 0 {
		s.add(path, trackIDs, nil)
	}
	return path
}

func (s *session) add(path string, trackIDs []string, more fields) map[string]any {
	s.f.t.Helper()
	body := fields{"track_ids": trackIDs}
	for k, v := range more {
		body[k] = v
	}
	return s.do(http.StatusOK, http.MethodPost, path+"/entries", body)
}

func (s *session) remove(path string, entryIDs ...string) map[string]any {
	s.f.t.Helper()
	return s.do(http.StatusOK, http.MethodPost, path+"/entries/remove", fields{"entry_ids": entryIDs})
}

// entry is an entry as a test compares it.
type entry struct{ id, track string }

func (s *session) entries(path string) []entry {
	s.f.t.Helper()
	out := []entry{}
	for _, e := range s.do(http.StatusOK, http.MethodGet, path+"?limit=200", nil)["entries"].([]any) {
		e := e.(map[string]any)
		out = append(out, entry{e["id"].(string), e["track"].(map[string]any)["id"].(string)})
	}
	return out
}

func (s *session) tracksOf(path string) []string {
	s.f.t.Helper()
	out := []string{}
	for _, e := range s.entries(path) {
		out = append(out, e.track)
	}
	return out
}

func (s *session) meta(path string) map[string]any {
	s.f.t.Helper()
	return s.do(http.StatusOK, http.MethodGet, path+"?limit=1", nil)["playlist"].(map[string]any)
}

// tracks adds n files that are all songs of their own.
func (f *stationsFixture) tracks(prefix string, n int) []string {
	f.t.Helper()
	ids := make([]string, n)
	for i := range ids {
		ids[i] = f.song(fmt.Sprintf("%s-%02d", prefix, i), fmt.Sprintf("%s %02d", prefix, i), prefix, "Release "+prefix, i+1)
	}
	return ids
}

func texts(v any) []string {
	out := []string{}
	for _, x := range v.([]any) {
		out = append(out, x.(string))
	}
	return out
}

func TestPersonalPlaylists(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 5)

	require.Equal(t, []any{}, alice.do(http.StatusOK, http.MethodGet, personalPath, nil)["playlists"])
	made := alice.do(http.StatusCreated, http.MethodPost, personalPath, fields{"name": "  Road trip "})
	require.Equal(t, "Road trip", made["name"])
	require.Equal(t, 0.0, made["song_count"])
	path := personalPath + "/" + made["id"].(string)
	require.Equal(t, []any{}, alice.do(http.StatusOK, http.MethodGet, path, nil)["entries"])

	// A whole release goes to the end, in the order given.
	answer := alice.add(path, []string{songs[2], songs[0], songs[1]}, nil)
	added := answer["added"].([]any)
	require.Len(t, added, 3)
	require.Equal(t, 3.0, answer["playlist"].(map[string]any)["song_count"])
	require.Equal(t, 600.0, answer["playlist"].(map[string]any)["duration_seconds"])
	alice.add(path, []string{songs[4], songs[3]}, nil)
	entries := alice.entries(path)
	require.Equal(t, []string{songs[2], songs[0], songs[1], songs[4], songs[3]}, alice.tracksOf(path))
	for i := range added {
		require.Equal(t, fields{"id": entries[i].id, "track_id": entries[i].track}, added[i])
	}

	before := alice.meta(path)
	require.NotContains(t, before, "previous_version")
	renamed := alice.do(http.StatusOK, http.MethodPut, path, fields{"name": "Summer"})
	require.Equal(t, "Summer", renamed["name"])
	require.Equal(t, 5.0, renamed["song_count"])
	require.Equal(t, before["version"], renamed["previous_version"])

	// The list has all a page needs, the one added to last first.
	other := alice.newList("Other")
	list := alice.do(http.StatusOK, http.MethodGet, personalPath, nil)
	require.Equal(t, []string{"Other", "Summer"}, listed(list, "playlists", "name"))
	require.Equal(t, []string{"0", "5"}, listed(list, "playlists", "song_count"))
	require.Equal(t, []string{"0", "1000"}, listed(list, "playlists", "duration_seconds"))
	for _, p := range list["playlists"].([]any) {
		for _, field := range []string{"id", "version", "created_at", "updated_at", "last_used_at"} {
			require.NotEmpty(t, p.(map[string]any)[field], field)
		}
	}
	require.Equal(t, alice.meta(path), list["playlists"].([]any)[1], "the list and the page agree")

	alice.do(http.StatusNoContent, http.MethodDelete, other, nil)
	alice.do(http.StatusNotFound, http.MethodDelete, other, nil)
	require.Equal(t, []string{"Summer"}, listed(alice.do(http.StatusOK, http.MethodGet, personalPath, nil), "playlists", "name"))
	alice.do(http.StatusNoContent, http.MethodDelete, path, nil)
	require.Equal(t, "0", f.one(`SELECT COUNT(*)::text FROM personal_playlist_entries`))
	require.Equal(t, "5", f.one(`SELECT COUNT(*)::text FROM tracks`))
}

// Last used is when songs were added last. Nothing else moves it.
func TestPersonalPlaylistLastUsed(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 3)
	first, second := alice.newList("First", songs[0], songs[1]), alice.newList("Second")
	order := func() []string {
		return listed(alice.do(http.StatusOK, http.MethodGet, personalPath, nil), "playlists", "name")
	}
	require.Equal(t, []string{"Second", "First"}, order())

	entries := alice.entries(first)
	alice.do(http.StatusOK, http.MethodPut, first+"/entries/"+entries[1].id+"/position", fields{"first": true})
	alice.remove(first, entries[0].id)
	alice.do(http.StatusOK, http.MethodPut, first, fields{"name": "Renamed"})
	alice.add(first, []string{songs[1]}, nil) // it is there already
	require.Equal(t, []string{"Second", "Renamed"}, order())
	alice.add(first, []string{songs[2]}, nil)
	require.Equal(t, []string{"Renamed", "Second"}, order())
	require.NotNil(t, second)
}

// Nobody but its owner can tell that a personal playlist exists. An admin is
// nobody special. The answer is the one for a playlist that never was.
func TestPersonalPlaylistsArePrivate(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	songs := f.tracks("song", 2)
	path := alice.newList("Secret garden", songs...)
	id := strings.TrimPrefix(path, personalPath+"/")
	item := alice.entries(path)[0].id
	before := alice.do(http.StatusOK, http.MethodGet, path, nil)

	requests := []struct{ method, path, body string }{
		{http.MethodGet, "", ""},
		{http.MethodPut, "", `{"name":"Mine now"}`},
		{http.MethodDelete, "", ""},
		{http.MethodGet, "/cover", ""},
		{http.MethodPost, "/entries", `{"track_ids":["` + songs[0] + `"],"allow_duplicates":true}`},
		{http.MethodPost, "/entries/remove", `{"entry_ids":["` + item + `"]}`},
		{http.MethodPut, "/entries/" + item + "/position", `{"first":true}`},
	}
	for _, who := range []*session{bob, admin} {
		for _, r := range requests {
			theirs := who.send(r.method, path+r.path, r.body)
			none := who.send(r.method, personalPath+"/"+noSuchID+r.path, r.body)
			require.Equal(t, http.StatusNotFound, theirs.Code, "%s %s%s", who.user.Username, r.method, r.path)
			require.Equal(t, none.Code, theirs.Code)
			require.Equal(t, none.Body.String(), theirs.Body.String())
			for _, rec := range []*httptest.ResponseRecorder{none, theirs} {
				rec.Header().Del("X-Ratelimit-Remaining") // of the covers: it counts down
				rec.Header().Del("X-Ratelimit-Reset")
			}
			require.Equal(t, none.Header(), theirs.Header())
		}
		require.Empty(t, who.do(http.StatusOK, http.MethodGet, personalPath, nil)["playlists"])
		require.Empty(t, who.do(http.StatusOK, http.MethodGet, "/api/search?q=secret", nil)["personal_playlists"])

		// The endpoints for Spotify playlists and stations do not know the id.
		for _, other := range []string{"/api/playlists/" + id, "/api/playlists/" + id + "/cover", "/api/playlists/" + id + "/picks",
			"/api/stations/" + id, "/api/stations/" + id + "/cover", "/api/releases/" + id + "/cover", "/api/browse?node=playlist:" + id} {
			rec := who.send(http.MethodGet, other, "")
			require.Equal(t, http.StatusNotFound, rec.Code, other)
			require.NotContains(t, rec.Body.String(), "Secret")
		}

		// An entry of one's own playlist is not reached through another's.
		own := who.newList("Own", songs...)
		who.do(http.StatusNotFound, http.MethodPut, own+"/entries/"+item+"/position", fields{"first": true})
		require.Empty(t, who.remove(own, item)["removed"])
		require.Equal(t, songs, who.tracksOf(own))
	}
	require.Equal(t, before, alice.do(http.StatusOK, http.MethodGet, path, nil), "nothing changed")

	// Without a session it is a 401 like everywhere.
	rec := httptest.NewRecorder()
	alice.router.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, path, nil))
	require.Equal(t, http.StatusUnauthorized, rec.Code)
}

// Songs that are on the playlist are reported and left out, through any copy
// of the song, unless the client asks to add them anyway.
func TestAddingSongsThatAreAlreadyThere(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 3)
	worse := f.song("song-00.mp3", "song 00", "song", "", 0)
	worst := f.song("song-00.ogg", "song 00", "song", "", 0)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = ANY($1::uuid[])`, []string{worse, worst})
	f.runPipeline()
	require.Equal(t, "2", f.one(`SELECT COUNT(*)::text FROM track_copies WHERE copy_of = $1::uuid`, songs[0]))

	path := alice.newList("List", worse)
	require.Equal(t, []string{worse}, alice.tracksOf(path), "the file that was added")

	for _, copies := range []string{songs[0], worse, worst} {
		answer := alice.add(path, []string{copies, songs[1]}, nil)
		require.Equal(t, []string{copies}, texts(answer["already_there"])[:1])
	}
	require.Equal(t, []string{worse, songs[1]}, alice.tracksOf(path))

	// Twice in one call: the first counts.
	answer := alice.add(path, []string{songs[2], songs[2], songs[0]}, nil)
	require.Len(t, answer["added"], 1)
	require.Equal(t, []string{songs[2], songs[0]}, texts(answer["already_there"]))
	require.Equal(t, []any{}, answer["missing"])

	// Add them anyway.
	answer = alice.add(path, []string{songs[0], songs[2], songs[2]}, fields{"allow_duplicates": true})
	require.Len(t, answer["added"], 3)
	require.Equal(t, []any{}, answer["already_there"])
	require.Equal(t, []string{worse, songs[1], songs[2], songs[0], songs[2], songs[2]}, alice.tracksOf(path))
	require.Len(t, map[string]bool{alice.entries(path)[2].id: true, alice.entries(path)[4].id: true, alice.entries(path)[5].id: true}, 3)
}

func TestAddingWhatCannotBeAdded(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 2)
	path := alice.newList("List")
	many := make([]string, 1001)
	for i := range many {
		many[i] = uuid.NewString()
	}
	for name, body := range map[string]any{
		"no list":       fields{},
		"empty":         fields{"track_ids": []string{}},
		"not a uuid":    fields{"track_ids": []string{songs[0], "nope"}},
		"a number":      fields{"track_ids": []any{songs[0], 7}},
		"too many":      fields{"track_ids": many},
		"bad after":     fields{"track_ids": songs, "after": "nope"},
		"two places":    fields{"track_ids": songs, "after": uuid.NewString(), "first": true},
		"not an object": []string{songs[0]},
	} {
		b, err := json.Marshal(body)
		require.NoError(t, err)
		rec := alice.send(http.MethodPost, path+"/entries", string(b))
		require.Equal(t, http.StatusBadRequest, rec.Code, "%s: %s", name, rec.Body.String())
	}
	require.Equal(t, http.StatusRequestEntityTooLarge,
		alice.send(http.MethodPost, path+"/entries", `{"track_ids":["`+strings.Repeat("x", 2<<20)+`"]}`).Code)
	require.Empty(t, alice.entries(path))

	// A song that is gone is reported, and the others are added.
	gone := uuid.NewString()
	answer := alice.add(path, []string{songs[0], gone, songs[1]}, nil)
	require.Equal(t, []string{gone}, texts(answer["missing"]))
	require.Equal(t, songs, alice.tracksOf(path))
	require.Equal(t, []any{}, alice.add(path, []string{gone}, nil)["added"])
	require.Len(t, alice.add(path, many[:1000], nil)["missing"], 1000)
	// The other ways to write a UUID are UUIDs too.
	require.Len(t, alice.add(path, []string{"urn:uuid:" + songs[0], strings.ToUpper(songs[1])}, nil)["already_there"], 2)
	require.Equal(t, songs, alice.tracksOf("/api/personal-playlists/urn:uuid:"+strings.TrimPrefix(path, personalPath+"/")))
}

func TestPersonalPlaylistHoldsAtMost10000Songs(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 2)
	path := alice.newList("List")
	f.exec(`INSERT INTO tracks (path, title) SELECT '/m/many/' || i, 'Many ' || i FROM generate_series(1, 9999) i`)
	f.exec(`INSERT INTO personal_playlist_entries (playlist_id, track_id, position)
		SELECT p.id, t.id, ROW_NUMBER() OVER (ORDER BY t.id) FROM personal_playlists p, tracks t WHERE t.path LIKE '/m/many/%'`)

	rec := alice.send(http.MethodPost, path+"/entries", `{"track_ids":["`+strings.Join(songs, `","`)+`"]}`)
	require.Equal(t, http.StatusConflict, rec.Code)
	require.Contains(t, rec.Body.String(), "10,000")
	require.Equal(t, 9999.0, alice.meta(path)["song_count"], "nothing was added")
	alice.add(path, songs[:1], nil)
	require.Equal(t, http.StatusConflict, alice.send(http.MethodPost, path+"/entries", `{"track_ids":["`+songs[1]+`"]}`).Code)
	// What is there already takes no room.
	require.Len(t, alice.add(path, songs[:1], nil)["already_there"], 1)

	// It can be read to the end, in pages of 200.
	seen := map[string]bool{}
	for offset := 0; offset < 10_000; offset += 200 {
		page := alice.do(http.StatusOK, http.MethodGet, fmt.Sprintf("%s?limit=200&offset=%d", path, offset), nil)
		require.Len(t, page["entries"], 200)
		for _, e := range page["entries"].([]any) {
			seen[e.(map[string]any)["id"].(string)] = true
		}
	}
	require.Len(t, seen, 10_000)
	require.Empty(t, alice.do(http.StatusOK, http.MethodGet, path+"?offset=10000", nil)["entries"])
}

func TestPersonalPlaylistPages(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	f.exec(`INSERT INTO tracks (path, title) SELECT '/m/' || i, 'Same' FROM generate_series(1, 250) i`)
	ids := strings.Fields(f.one(`SELECT string_agg(id::text, ' ' ORDER BY random()) FROM tracks`))
	path := alice.newList("List", ids...)
	page := func(query string) []string {
		out := []string{}
		for _, e := range alice.do(http.StatusOK, http.MethodGet, path+query, nil)["entries"].([]any) {
			out = append(out, e.(map[string]any)["track"].(map[string]any)["id"].(string))
		}
		return out
	}
	require.Equal(t, ids[:100], page(""))
	require.Equal(t, ids[:200], page("?limit=1000"))
	require.Equal(t, ids[200:], page("?limit=200&offset=200"))
	require.Equal(t, ids[70:140], page("?limit=70&offset=70"))
	require.Equal(t, ids[:100], page("?limit=-1&offset=-1"))
}

func TestMovingAnEntry(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 4)
	path := alice.newList("List", songs...)
	e := alice.entries(path)
	move := func(want int, id string, body any) {
		t.Helper()
		alice.do(want, http.MethodPut, path+"/entries/"+id+"/position", body)
	}
	order := func(want ...int) {
		t.Helper()
		got := []int{}
		for _, at := range alice.entries(path) {
			for i := range e {
				if e[i] == at {
					got = append(got, i)
				}
			}
		}
		require.Equal(t, want, got)
	}
	move(http.StatusOK, e[2].id, fields{"first": true})
	order(2, 0, 1, 3)
	move(http.StatusOK, e[2].id, fields{"after": e[3].id})
	order(0, 1, 3, 2)
	move(http.StatusOK, e[0].id, fields{"after": e[1].id})
	order(1, 0, 3, 2)
	move(http.StatusOK, e[2].id, fields{"after": e[1].id})
	order(1, 2, 0, 3)

	// A place it already has changes nothing.
	version := alice.meta(path)["version"]
	move(http.StatusOK, e[2].id, fields{"after": e[1].id})
	move(http.StatusOK, e[1].id, fields{"first": true})
	require.Equal(t, version, alice.meta(path)["version"])

	for _, body := range []any{fields{}, fields{"first": false}, fields{"after": "nope"}, fields{"after": nil},
		fields{"after": e[0].id, "first": true}, fields{"after": e[2].id}} {
		move(http.StatusBadRequest, e[2].id, body)
	}
	move(http.StatusBadRequest, "nope", fields{"first": true})

	// Another device removed one of the two: nothing moves.
	alice.remove(path, e[0].id)
	move(http.StatusNotFound, e[0].id, fields{"first": true})
	move(http.StatusConflict, e[1].id, fields{"after": e[0].id})
	order(1, 2, 3)
}

// A song goes between the same two others again and again, until there is no
// number left between them.
func TestMovingBetweenTheSameTwoEntries(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 5)
	path := alice.newList("List", songs...)
	e := alice.entries(path)
	for i := range 90 {
		// The second and third entry change places.
		at := alice.entries(path)
		alice.do(http.StatusOK, http.MethodPut, path+"/entries/"+at[2].id+"/position", fields{"after": e[0].id})
		got := alice.entries(path)
		require.Equal(t, []entry{e[0], at[2], at[1], e[3], e[4]}, got, "move %d", i)
	}
}

// #187 undoes an add and a remove.
func TestUndo(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 8)
	path := alice.newList("List", songs[:6]...)

	// Undo an add: remove the entries it answers with.
	ids := []string{}
	for _, a := range alice.add(path, songs[4:], nil)["added"].([]any) {
		ids = append(ids, a.(map[string]any)["id"].(string))
	}
	require.Len(t, ids, 2)
	alice.remove(path, ids...)
	require.Equal(t, songs[:6], alice.tracksOf(path))

	// Undo a remove: add each run it answers with.
	undo := func(removed any) {
		t.Helper()
		for _, run := range removed.([]any) {
			body := run.(map[string]any)
			body["allow_duplicates"] = true
			alice.do(http.StatusOK, http.MethodPost, path+"/entries", body)
		}
	}
	for _, which := range [][]int{{2}, {0}, {5}, {0, 1}, {1, 2, 4}, {0, 2, 3, 5}, {0, 1, 2, 3, 4, 5}} {
		entries, remove := alice.entries(path), []string{}
		for i := range which { // in any order
			remove = append(remove, entries[which[len(which)-1-i]].id)
		}
		removed := alice.remove(path, remove...)["removed"]
		require.Len(t, alice.entries(path), 6-len(which))
		undo(removed)
		require.Equal(t, songs[:6], alice.tracksOf(path), "%v", which)
	}

	// The entry before it is gone by then: it comes back at the end.
	entries := alice.entries(path)
	removed := alice.remove(path, entries[3].id)["removed"]
	alice.remove(path, entries[2].id)
	undo(removed)
	require.Equal(t, []string{songs[0], songs[1], songs[4], songs[5], songs[3]}, alice.tracksOf(path))

	// Removing what is gone is no error.
	version := alice.meta(path)["version"]
	require.Equal(t, []any{}, alice.remove(path, entries[3].id, entries[2].id)["removed"])
	require.Equal(t, version, alice.meta(path)["version"])
	for _, body := range []string{`{}`, `{"entry_ids":[]}`, `{"entry_ids":["nope"]}`} {
		require.Equal(t, http.StatusBadRequest, alice.send(http.MethodPost, path+"/entries/remove", body).Code, body)
	}
}

// The songs carry what a player needs, and banned ones stay and are marked.
func TestPersonalPlaylistSongsCarryTheTaste(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob := f.signIn("alice", false), f.signIn("bob", false)
	songs := f.tracks("song", 3)
	worse := f.song("worse", "song 00", "song", "Another", 1)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, worse)
	f.runPipeline()
	path := alice.newList("List", worse, songs[1], songs[2])
	// Rated through the other copy.
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodPost, "/api/tracks/"+songs[0]+"/feedback", `{"feedback":"ban"}`).Code)
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodPost, "/api/tracks/"+songs[1]+"/feedback", `{"feedback":"like"}`).Code)
	require.Equal(t, http.StatusNoContent, bob.send(http.MethodPost, "/api/tracks/"+songs[2]+"/feedback", `{"feedback":"ban"}`).Code)

	page := alice.do(http.StatusOK, http.MethodGet, path, nil)
	require.Equal(t, 3.0, page["playlist"].(map[string]any)["song_count"], "banned songs count")
	for i, want := range []struct {
		id            string
		liked, banned bool
	}{{worse, false, true}, {songs[1], true, false}, {songs[2], false, false}} {
		e := page["entries"].([]any)[i].(map[string]any)
		song := e["track"].(map[string]any)
		require.NotEmpty(t, e["added_at"])
		require.Equal(t, want.id, song["id"])
		require.Equal(t, want.liked, song["liked"], i)
		require.Equal(t, want.banned, song["banned"], i)
		require.Equal(t, 200.0, song["duration_seconds"])
		require.NotEmpty(t, song["release_id"])
		require.Equal(t, []any{map[string]any{"id": f.artistID("song"), "name": "song"}}, song["artists"])
	}

	// And a ban or a play through the entry's file counts for the song.
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodDelete, "/api/tracks/"+worse+"/feedback", `{"feedback":"ban"}`).Code)
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodPost, "/api/tracks/"+worse+"/feedback", `{"feedback":"like"}`).Code)
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodPost, "/api/tracks/"+worse+"/played", ``).Code)
	found := songsIn(alice.do(http.StatusOK, http.MethodGet, "/api/tracks?q=song", nil))[songs[0]]
	require.Equal(t, true, found["liked"])
	require.Equal(t, false, found["banned"])
}

// A file that leaves the library takes its entries along, also when the song
// has another copy, and the version tells that something changed.
func TestDeletedFileLeavesPersonalPlaylists(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 4)
	worse := f.song("worse", "song 00", "song", "", 0)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, worse)
	f.runPipeline()
	path, other := alice.newList("List", songs...), alice.newList("Other", songs[1])
	alice.add(path, []string{songs[1]}, fields{"allow_duplicates": true})

	seen := map[any]bool{}
	changed := func(what string) {
		t.Helper()
		version := alice.meta(path)["version"]
		require.False(t, seen[version], what)
		seen[version] = true
		require.Equal(t, version, alice.meta(path)["version"], "reading changes nothing")
	}
	changed("at first")
	otherVersion := alice.meta(other)["version"]
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, songs[0])
	changed("a deleted file")
	require.Equal(t, []string{songs[1], songs[2], songs[3], songs[1]}, alice.tracksOf(path))
	require.Equal(t, 800.0, alice.meta(path)["duration_seconds"])
	require.Equal(t, otherVersion, alice.meta(other)["version"])

	alice.add(path, []string{worse}, nil)
	changed("an add")
	f.exec(`DELETE FROM tracks WHERE id = $1::uuid`, songs[1])
	changed("a deleted file that was there twice")
	e := alice.entries(path)
	require.Len(t, e, 3)
	alice.do(http.StatusOK, http.MethodPut, path+"/entries/"+e[0].id+"/position", fields{"after": e[2].id})
	changed("a move")
	alice.remove(path, e[0].id)
	changed("a remove")
	require.Empty(t, alice.entries(other))
	require.NotEqual(t, otherVersion, alice.meta(other)["version"])

	// A new name is no change of the songs.
	alice.do(http.StatusOK, http.MethodPut, path, fields{"name": "New"})
	require.True(t, seen[alice.meta(path)["version"]])
}

func TestPersonalPlaylistNames(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	path := alice.newList("List")
	for name, body := range map[string]string{
		"missing":      `{}`,
		"empty":        `{"name":""}`,
		"spaces":       `{"name":" \t "}`,
		"invisible":    `{"name":"\u200b\u200d"}`,
		"NUL":          `{"name":"a\u0000b"}`,
		"a raw NUL":    "{\"name\":\"a\x00b\"}",
		"a line break": `{"name":"a\nb"}`,
		"too long":     `{"name":"` + strings.Repeat("é", 101) + `"}`,
		"a number":     `{"name":7}`,
		"not JSON":     `name`,
	} {
		require.Equal(t, http.StatusBadRequest, alice.send(http.MethodPost, personalPath, body).Code, name)
		require.Equal(t, http.StatusBadRequest, alice.send(http.MethodPut, path, body).Code, name)
	}
	require.Equal(t, "List", alice.meta(path)["name"])
	for body, want := range map[string]string{
		`{"name":"` + strings.Repeat("é", 100) + `"}`: strings.Repeat("é", 100),
		"{\"name\":\"a\xffb\"}":                       "a\uFFFDb", // what JSON makes of invalid UTF-8
		`{"name":"\u00a0 👩‍🚀 \u3000"}`:                "👩‍🚀",
		`{"name":"'; DROP TABLE users; --"}`:          `'; DROP TABLE users; --`,
	} {
		rec := alice.send(http.MethodPut, path, body)
		require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
		require.Equal(t, want, decode[map[string]any](t, rec)["name"])
	}
	// Two may have one name.
	alice.newList("Twice")
	alice.newList("Twice")
}

func TestSearchFindsPersonalPlaylists(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob := f.signIn("alice", false), f.signIn("bob", false)
	song := f.song("a", "Storm", "Virtua", "Storm", 1)
	path := alice.newList("Storm", song)
	alice.newList("Stormy days")
	alice.newList("After the storm")
	alice.newList("Beyoncé & AC/DC")
	alice.newList("Calm")
	bob.newList("Storm of bob")
	search := func(q string) map[string]any {
		return alice.do(http.StatusOK, http.MethodGet, "/api/search?q="+q, nil)
	}
	found := search("storm")
	require.Equal(t, []string{"Storm", "Stormy days", "After the storm"}, listed(found, "personal_playlists", "name"))
	require.Equal(t, []string{"0", "1", "2"}, listed(found, "personal_playlists", "match_rank"))
	require.Equal(t, []string{"1", "0", "0"}, listed(found, "personal_playlists", "song_count"))
	require.Equal(t, strings.TrimPrefix(path, personalPath+"/"), found["personal_playlists"].([]any)[0].(map[string]any)["id"])
	require.Equal(t, []string{"Storm"}, listed(found, "tracks", "title"), "the rest is as before")
	require.Equal(t, []string{"Storm"}, listed(found, "releases", "title"))
	for q, want := range map[string][]string{"beyonce": {"Beyoncé & AC/DC"}, "acdc": {"Beyoncé & AC/DC"}, "strmy": {"Stormy days"}, "%25": {}, "": {}, "nothing": {}} {
		require.Equal(t, want, listed(search(q), "personal_playlists", "name"), q)
	}
	require.Equal(t, []string{"Storm of bob"}, listed(bob.do(http.StatusOK, http.MethodGet, "/api/search?q=storm", nil), "personal_playlists", "name"))
	for range 25 {
		alice.newList("Crowd")
	}
	require.Len(t, search("crowd")["personal_playlists"], 20)
}

// Everything that reads the Spotify playlists goes on as if personal ones did
// not exist: the lists, "all playlists" stations, suggestions, browsing, the
// station search, matching and SoulLite.
func TestPersonalPlaylistsAreNoSpotifyPlaylists(t *testing.T) {
	f := newStationsFixture(t)
	alice, admin := f.signIn("alice", false), f.signIn("admin", true)
	spotify := f.playlist("Spotify list", 3, "techno")
	f.runPipeline()
	created := admin.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": "Everything", "all_playlists": true})
	station := "/api/stations/" + created["id"].(string)

	snapshot := func(who *session) string {
		t.Helper()
		out := ""
		for _, path := range []string{"/api/playlists", "/api/playlists/" + spotify, station, "/api/stations/genres?all_playlists=true",
			"/api/admin/station-suggestions", "/api/admin/stations", "/api/admin/genre-stations", "/api/browse?node=playlists",
			"/api/browse?node=root", "/api/search/stations?q=Hideaway", "/api/stations"} {
			rec := who.send(http.MethodGet, path, "")
			out += path + " " + fmt.Sprint(rec.Code) + " " + rec.Body.String() + "\n"
		}
		queue := songsIn(who.do(http.StatusOK, http.MethodGet, station+"/queue", nil))
		return out + fmt.Sprint(len(queue))
	}
	counts := func() string {
		return f.one(`SELECT concat_ws(' ', (SELECT COUNT(*) FROM playlists), (SELECT COUNT(*) FROM playlist_items),
			(SELECT COUNT(*) FROM playlist_library_picks), (SELECT COUNT(*) FROM spotify_track_matches), (SELECT COUNT(*) FROM stations))`)
	}
	f.tracks("private", 40)
	f.exec(`INSERT INTO track_station_genres (track_id, genre, score, is_primary) SELECT id, 'house', 1, true FROM tracks WHERE title LIKE 'private%'`)
	f.runPipeline()
	aliceBefore, adminBefore, countsBefore := snapshot(alice), snapshot(admin), counts()

	private := strings.Fields(f.one(`SELECT string_agg(id::text, ' ') FROM tracks WHERE title LIKE 'private%'`))
	for _, who := range []*session{alice, admin} {
		who.newList("Hideaway", private...)
	}
	f.runPipeline()
	require.Equal(t, aliceBefore, snapshot(alice))
	require.Equal(t, adminBefore, snapshot(admin))
	require.Equal(t, countsBefore, counts())
	require.Contains(t, adminBefore, "Spotify list")

	list, err := f.h.playlists.List(f.ctx) // what SoulLite gets
	require.NoError(t, err)
	require.Len(t, list, 1)
}

func TestDeletingAUserDeletesTheirPlaylists(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	songs := f.tracks("song", 3)
	alice.newList("A", songs...)
	kept := bob.newList("B", songs...)
	admin.do(http.StatusNoContent, http.MethodDelete, "/api/admin/users/"+alice.user.ID, nil)
	require.Equal(t, "1 3", f.one(`SELECT concat_ws(' ', (SELECT COUNT(*) FROM personal_playlists), (SELECT COUNT(*) FROM personal_playlist_entries))`))
	require.Equal(t, songs, bob.tracksOf(kept))
}

// The cover is that of the first song that has one.
func TestPersonalPlaylistCover(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := f.tracks("song", 20)
	_, music := useFakeCovers(f)
	path, empty := alice.newList("List", songs...), alice.newList("Empty")

	require.Equal(t, http.StatusNoContent, alice.send(http.MethodGet, empty+"/cover", "").Code)
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodGet, path+"/cover", "").Code)
	retag(t, filepath.Join(music, "song-15"), "cover")
	rec := alice.send(http.MethodGet, path+"/cover", "")
	require.Equal(t, http.StatusOK, rec.Code)
	require.Equal(t, testffmpeg.JPEG, rec.Body.String())
	require.Equal(t, "private, max-age=3600", rec.Header().Get("Cache-Control"))
	alice.remove(path, alice.entries(path)[15].id)
	require.Equal(t, http.StatusNoContent, alice.send(http.MethodGet, path+"/cover", "").Code)
}

func TestPersonalPlaylistsMigration(t *testing.T) {
	pool, migrateTo := testdb.NewPoolAt(t, 42)
	tables := func() (n int) {
		require.NoError(t, pool.QueryRow(t.Context(), `SELECT COUNT(*) FROM information_schema.tables WHERE table_name LIKE 'personal_playlist%'`).Scan(&n))
		return n
	}
	for range 2 {
		require.Zero(t, tables())
		migrateTo(43)
		require.Equal(t, 2, tables())
		migrateTo(42)
	}
}
