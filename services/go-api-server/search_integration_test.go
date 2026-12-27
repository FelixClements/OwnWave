//go:build integration

package main

import (
	"fmt"
	"math"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
)

// searchFor returns the answer to a search.
func (f *stationsFixture) searchFor(user auth.User, query string) map[string]any {
	f.t.Helper()
	return f.getJSON(f.h.Search, user, "/api/search?q="+url.QueryEscape(query), "")
}

// filterBy returns a page of the library filtered by a text.
func (f *stationsFixture) filterBy(user auth.User, query, page string) map[string]any {
	f.t.Helper()
	return f.getJSON(f.h.ListTracks, user, "/api/tracks?q="+url.QueryEscape(query)+page, "")
}

// listed is one field of every entry of a list in an answer.
func listed(body map[string]any, list, field string) []string {
	out := []string{}
	for _, entry := range body[list].([]any) {
		out = append(out, fmt.Sprint(entry.(map[string]any)[field]))
	}
	return out
}

func TestSearchMatches(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	f.song("1", "Enter Sandman", "Metallica", "The Black One", 1)
	f.song("2", "One More Time", "Daft Punk feat. Romanthony", "Discovery", 1)
	f.song("3", "Halo", "Beyoncé", "I Am… Sasha Fierce", 1)
	f.song("4", "Don't Stop", "Fleetwood Mac", "Rumours", 1)
	f.song("5", "First Date", "blink-182", "Take Off", 1)
	f.song("6", "Obsidian", "Virtua; Akraa", "Split 100%", 1)
	f.song("7", "Группа крови", "Кино", "Группа крови", 1)
	f.song("8", "Cat", "Someone", "Cats", 1)
	f.runPipeline()

	for query, want := range map[string]struct{ song, artist, release string }{
		// The start of a word.
		"metal":    {"Enter Sandman", "Metallica", ""},
		"sand":     {"Enter Sandman", "", ""},
		"disc":     {"One More Time", "", "Discovery"},
		"tallica":  {},
		"METALLIC": {"Enter Sandman", "Metallica", ""},
		// Accents.
		"beyonce": {"Halo", "Beyoncé", ""},
		"BEYONCÉ": {"Halo", "Beyoncé", ""},
		"крови":   {"Группа крови", "", "Группа крови"},
		// One typo, also in a word that is not finished.
		"metalica":    {"Enter Sandman", "Metallica", ""},
		"metalic":     {"Enter Sandman", "Metallica", ""},
		"discvoery":   {"One More Time", "", "Discovery"},
		"fleetwod ma": {"Don't Stop", "Fleetwood Mac", ""},
		"cot":         {}, // too short for one
		// Several words, over title, artists and release.
		"daft one more":            {"One More Time", "", ""},
		"romanthony one discovery": {"One More Time", "", ""},
		"metallica black":          {"Enter Sandman", "", ""},
		"daft one more sandman":    {},
		"virtua & akraa":           {"Obsidian", "", ""},
		"virtua feat akraa":        {"Obsidian", "", ""},
		"daft punk ft. romanthony": {"One More Time", "", ""},
		// Punctuation.
		"dont stop":  {"Don't Stop", "", ""},
		"don’t stop": {"Don't Stop", "", ""},
		"blink 182":  {"First Date", "blink-182", ""},
		"blink182":   {"First Date", "blink-182", ""},
		"blink-1":    {"First Date", "blink-182", ""},
		"100%":       {"Obsidian", "", "Split 100%"},
		// Nothing in a search is a pattern, and nothing breaks it.
		"%": {}, "_": {}, `\`: {}, "'": {}, `"`: {}, "\x00": {}, "\xff": {}, "met%ica": {}, "m_tallica": {}, "'; --": {},
		"metallica\x00": {"Enter Sandman", "Metallica", ""},
		"":              {},
		"  ":            {},
	} {
		body := f.searchFor(user, query)
		list := func(name string) []string {
			if name == "" {
				return []string{}
			}
			return []string{name}
		}
		require.Equal(t, list(want.song), listed(body, "tracks", "title"), "songs for %q", query)
		require.Equal(t, list(want.artist), listed(body, "artists", "name"), "artists for %q", query)
		require.Equal(t, list(want.release), listed(body, "releases", "title"), "releases for %q", query)
		// The library filter finds the same songs. Without a text it lists all.
		if strings.TrimSpace(query) != "" {
			require.Equal(t, list(want.song), listed(f.filterBy(user, query, ""), "tracks", "title"), "filter for %q", query)
		}
	}
	require.Equal(t, []string{"Enter Sandman"},
		listed(f.searchFor(user, strings.Repeat("metallica sandman ", 20_000)), "tracks", "title"), "a very long text")
	require.Len(t, listed(f.filterBy(user, " ", ""), "tracks", "id"), 8)
}

func TestSearchRanking(t *testing.T) {
	f := newStationsFixture(t)
	user, other := f.user("listener", false), f.user("other", false)
	ids := map[string]string{}
	for i, title := range []string{"A Real Storm", "Stormy", "Storm", "A Storm", "Storms", "Strom", "Calm"} {
		ids[title] = f.song(fmt.Sprint(i), title, "Band "+title, "Release "+title, 1)
	}
	f.song("a1", "x", "Storm", "Big Storm", 1)
	f.song("a2", "y", "Storm Front", "Storm", 1)
	f.song("a3", "z", "Storm Front", "Storm Warning", 1)
	f.runPipeline()

	songs := func(query string) []string { return listed(f.searchFor(user, query), "tracks", "title") }
	require.Equal(t, []string{"Storm", "Storms", "Stormy", "A Real Storm", "A Storm", "x", "y", "z"}, songs("storm"),
		"the name, names that start with it, words that do")
	like := func(who auth.User, title string) {
		f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) VALUES ($1::uuid, $2::uuid, 'like')`, who.ID, ids[title])
	}
	like(other, "Storms")
	like(user, "Stormy")
	like(user, "A Storm")
	require.Equal(t, []string{"Storm", "Stormy", "Storms", "A Storm", "A Real Storm", "x", "y", "z"}, songs("storm"),
		"what the user likes goes first among equals only")

	body := f.searchFor(user, "storm")
	require.Equal(t, []string{"0", "1", "1", "2", "2", "2", "2", "2"}, listed(body, "tracks", "match_rank"))
	artists := listed(body, "artists", "name")
	require.Equal(t, []string{"Storm", "Storm Front"}, artists[:2])
	require.ElementsMatch(t, []string{"Band Storm", "Band A Storm", "Band A Real Storm", "Band Storms", "Band Stormy"}, artists[2:])
	require.Equal(t, []string{"0", "1", "2"}, listed(body, "artists", "match_rank")[:3])
	releases := listed(body, "releases", "title")
	require.Equal(t, []string{"Storm", "Storm Warning"}, releases[:2])
	require.Contains(t, releases[2:], "Big Storm")

	// A typo never stands above a real match, liked or not.
	like(user, "Calm")
	f.exec(`DELETE FROM tracks WHERE title IN ('A Real Storm', 'Stormy', 'Storms', 'y', 'z')`)
	like(user, "Strom")
	f.runPipeline()
	require.Equal(t, []string{"Storm", "A Storm", "x", "Strom"}, songs("storm"))
	require.Equal(t, []string{"0", "2", "2", "4"}, listed(f.searchFor(user, "storm"), "tracks", "match_rank"))
}

// Typos are for when little else is found.
func TestTyposDoNotFloodASearch(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	for i := range 5 {
		f.song(fmt.Sprint("love", i), fmt.Sprint("Love ", i), "Someone", "", 0)
		f.song(fmt.Sprint("live", i), fmt.Sprint("Live ", i), "Someone", "", 0)
	}
	f.runPipeline()
	require.Equal(t, []string{"Love 0", "Love 1", "Love 2", "Love 3", "Love 4"}, listed(f.searchFor(user, "love"), "tracks", "title"))
	require.Len(t, listed(f.searchFor(user, "lova"), "tracks", "title"), 5, "one letter off from Love, two from Live")
}

func TestSearchListsASongOnce(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	best := f.song("best.flac", "Obsidian", "Virtua", "The Album", 1)
	worse := f.song("worse.mp3", "Obsidian", "Virtua; Guest", "Summer Hits", 1)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, worse)
	other := f.song("other.flac", "Granite", "Virtua", "Summer Hits", 2)
	f.exec(`UPDATE releases SET album_artist = 'Various Artists' WHERE title = 'Summer Hits'`)
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) VALUES ($1::uuid, $2::uuid, 'ban')`, user.ID, worse)
	f.runPipeline()
	require.Equal(t, best, f.one(`SELECT song_id::text FROM songs WHERE track_id = $1::uuid`, worse))

	for _, query := range []string{"obsidian", "obsidian virtua", "obsidain"} {
		body := f.searchFor(user, query)
		require.Equal(t, []string{best}, listed(body, "tracks", "id"), "%s: the best copy, though it is banned", query)
		require.Equal(t, []string{"true"}, listed(body, "tracks", "banned"))
		require.Equal(t, []string{best}, listed(f.filterBy(user, query, ""), "tracks", "id"), query)
	}

	// A release that only the other copy is on finds the song too. What is
	// listed is still the best copy, with its own release.
	body := f.searchFor(user, "summer hits")
	require.ElementsMatch(t, []string{best, other}, listed(body, "tracks", "id"))
	require.ElementsMatch(t, []string{best, other}, listed(f.filterBy(user, "summer hits", ""), "tracks", "id"))
	album := f.one(`SELECT id::text FROM releases WHERE title = 'The Album'`)
	require.Equal(t, album, songsIn(body)[best]["release_id"])

	hits := f.one(`SELECT id::text FROM releases WHERE title = 'Summer Hits'`)
	require.Equal(t, []any{map[string]any{
		"id": hits, "title": "Summer Hits", "album_artist": "Various Artists", "song_count": 2.0, "match_rank": 0.0,
	}}, body["releases"])
	require.Equal(t, 2.0, f.getJSON(f.h.GetRelease, user, "/", hits)["song_count"], "as its page counts")
	require.Equal(t, []string{"Summer Hits"}, listed(f.searchFor(user, "various summer"), "releases", "title"))

	// Without a text the library lists every file, as before.
	require.Len(t, listed(f.getJSON(f.h.ListTracks, user, "/api/tracks", ""), "tracks", "id"), 3)
}

// Installed apps read albums, and songs without a release are on one.
func TestSearchKeepsAlbums(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	song := f.song("a", "Song", "Virtua", "Unknown Album", 1)
	album := f.one(`INSERT INTO albums (artist_id, title) SELECT artist_id, 'Old Tape' FROM tracks RETURNING id::text`)
	f.exec(`UPDATE tracks SET album_id = $1::uuid`, album)
	f.runPipeline()
	body := f.searchFor(user, "tape")
	require.Equal(t, []any{map[string]any{"id": album, "title": "Old Tape"}}, body["albums"])
	require.Equal(t, []string{song}, listed(body, "tracks", "id"))
	require.Empty(t, f.searchFor(user, "unknown")["releases"], "songs without an album tag have no release")
	for _, list := range []string{"tracks", "albums", "artists", "releases"} {
		require.Equal(t, []any{}, f.searchFor(user, "nothing")[list], list)
		require.Equal(t, []any{}, f.searchFor(user, "")[list], list)
	}
}

// Pages of a filter hold every song once, whatever the user likes meanwhile.
func TestFilterPagesAreStable(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	f.exec(`INSERT INTO tracks (path, title) SELECT '/m/' || i, CASE WHEN i % 3 = 0 THEN 'Intro' ELSE 'An Intro' END FROM generate_series(1, 60) i`)
	f.exec(`INSERT INTO tracks (path, title) VALUES ('/m/other', 'Other')`)
	var got []string
	for offset := 0; offset < 70; offset += 7 {
		page := listed(f.filterBy(user, "intro", fmt.Sprintf("&limit=7&offset=%d", offset)), "tracks", "id")
		got = append(got, page...)
		if len(page) > 0 {
			f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) VALUES ($1::uuid, $2::uuid, 'like')`, user.ID, page[len(page)-1])
		}
	}
	require.Len(t, got, 60)
	require.Equal(t, got, listed(f.filterBy(user, "intro", "&limit=200"), "tracks", "id"))
	slices.Sort(got)
	require.Len(t, slices.Compact(got), 60)
	require.Len(t, listed(f.searchFor(user, "intro"), "tracks", "id"), 20, "a search has at most 20")
	require.Empty(t, listed(f.filterBy(user, "intro", fmt.Sprint("&offset=", math.MaxInt)), "tracks", "id"))
}

// Search needs no second look at a name it has seen, and still follows the
// library.
func TestSearchFollowsTheLibrary(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	id := f.song("a", "Obsidian", "Virtua", "Album", 1)
	require.Equal(t, []string{id}, listed(f.searchFor(user, "obsidian"), "tracks", "id"), "found before the pipeline ran")
	f.exec(`UPDATE tracks SET title = 'Granite'`)
	require.Empty(t, listed(f.searchFor(user, "obsidian"), "tracks", "id"))
	require.Equal(t, []string{id}, listed(f.searchFor(user, "granite"), "tracks", "id"))
	f.exec(`DELETE FROM tracks`)
	require.Empty(t, listed(f.searchFor(user, "granite"), "tracks", "id"))
	require.Equal(t, http.StatusOK, f.call(f.h.Search, user, http.MethodGet, "/api/search", "", "").Code)
}
