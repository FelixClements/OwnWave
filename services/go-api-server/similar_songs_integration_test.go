//go:build integration

package main

import (
	"fmt"
	"net/http"
	"slices"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"
)

// similar asks for songs that fit these, and returns them and the reason why
// there are none.
func (s *session) similar(last []string, exclude ...string) (songs []map[string]any, reason any) {
	s.f.t.Helper()
	answer := s.do(http.StatusOK, http.MethodPost, "/api/similar-songs", fields{"track_ids": last, "exclude_track_ids": exclude})
	songs = []map[string]any{}
	for _, t := range answer["songs"].([]any) {
		songs = append(songs, t.(map[string]any))
	}
	reason, given := answer["reason"]
	require.Equal(s.f.t, len(songs) == 0, given, "a reason when there are no songs, and only then")
	return songs, reason
}

func TestSimilarSongs(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	one, two := f.song("one", "One", "Virtua", "Album", 3), f.song("two", "Two", "Akraa", "", 0)
	nearOne, nearTwo := f.songs("near-one", "", 20), f.songs("near-two", "", 5)
	f.neighbours(one, nearOne...)
	f.neighbours(two, nearTwo...)
	f.syncArtists()

	// The nearest of each in turn, starting with the song that played last.
	songs, _ := s.similar([]string{one, two})
	want := []string{nearTwo[0], nearOne[0], nearTwo[1], nearOne[1], nearTwo[2], nearOne[2], nearTwo[3], nearOne[3], nearTwo[4], nearOne[4]}
	require.Equal(t, append(want, nearOne[5:15]...), idsOf(songs))
	again, _ := s.similar([]string{one, two})
	require.Equal(t, songs, again)

	// They are what the players queue for a station: the same fields.
	f.neighbours(nearTwo[0], one)
	single, _ := s.similar([]string{nearTwo[0]})
	station := s.queue(s.songStation(nearTwo[0])["id"].(string))
	require.Equal(t, one, station[1]["id"])
	delete(station[1], "position")
	delete(single[0], "position")
	require.Equal(t, station[1], single[0])

	// It stores nothing.
	for _, table := range []string{"listens", "listening_history", "track_feedback"} {
		require.Equal(t, "0", f.one(`SELECT COUNT(*)::text FROM `+table), table)
	}
	require.Equal(t, 1, s.stationCount())
}

// What the client names, bans and what was heard lately do not come back, in
// any copy, and nor does another edit of one of them.
func TestSimilarSongsLeavesOut(t *testing.T) {
	f := newStationsFixture(t)
	s, other := f.signIn("listener", false), f.signIn("other", false)
	song := f.song("song", "Song", "Virtua", "", 0)
	near := f.songs("near", "", 12)
	f.neighbours(song, near...)
	worse := make([]string, 4)
	for i := range worse {
		worse[i] = f.song(fmt.Sprintf("near-%d.mp3", i), fmt.Sprintf("near-%d", i), fmt.Sprintf("Artist of near-%d", i), "", 0)
		f.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, worse[i], near[i])
	}
	f.syncArtists()
	all, _ := s.similar([]string{song})
	require.Equal(t, near, idsOf(all))

	s.ban(worse[0])
	s.playOn("", worse[1], 60)
	s.do(http.StatusNoContent, http.MethodPost, "/api/listens", fields{"listens": []fields{{
		"id": uuid.NewString(), "track_id": near[4], "started_at": f.one(`SELECT to_char(NOW() AT TIME ZONE 'UTC' - INTERVAL '1 hour', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')`),
		"seconds_heard": 2, "end_reason": "next", "from_type": "library",
	}}})
	s.playOn("", near[5], 25*60) // long ago: it is there, but later
	f.exec(`UPDATE tracks SET title = 'near-6 (Extended Mix)', artist_id = (SELECT artist_id FROM tracks WHERE id = $2::uuid) WHERE id = $1::uuid`, near[7], near[6])
	f.syncArtists()
	songs, _ := s.similar([]string{song}, worse[2], near[3], near[6], noSuchID)
	require.Equal(t, append(slices.Clone(near[8:]), near[5]), idsOf(songs))

	// That is this user's alone.
	songs, _ = other.similar([]string{song})
	require.Len(t, songs, 11, "one of the two edits")

	// From a worse copy it is the same song, and the last songs never return.
	f.neighbours(near[0], song, near[1])
	songs, _ = other.similar([]string{near[8], song, worse[0]})
	require.NotContains(t, idsOf(songs), song)
	require.NotContains(t, idsOf(songs), near[0])
	require.NotContains(t, idsOf(songs), near[8])
	require.Equal(t, near[1], songs[0]["id"])
}

func TestSimilarSongsWhenThereAreNone(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	song, near := f.song("song", "Song", "Virtua", "", 0), f.song("near", "Near", "Akraa", "", 0)
	f.neighbours(song, near)
	fresh, alone := f.song("fresh", "Fresh", "A", "", 0), f.song("alone", "Alone", "B", "", 0)
	f.neighbours(alone)

	for _, c := range []struct {
		last, exclude []string
		reason        any
	}{
		{[]string{noSuchID}, nil, "not_in_library"},
		{[]string{fresh}, nil, "not_analysed"},
		{[]string{alone}, nil, "nothing_similar"},
		{[]string{fresh, alone}, nil, "nothing_similar"},
		{[]string{song}, []string{near}, "nothing_similar"},
		{[]string{noSuchID, fresh, song}, nil, nil},
	} {
		_, reason := s.similar(c.last, c.exclude...)
		require.Equal(t, c.reason, reason, c)
	}

	const max = 11_000
	many := func(n int) string {
		ids := make([]string, n)
		for i := range ids {
			ids[i] = `"` + uuid.NewString() + `"`
		}
		return strings.Join(ids, ",")
	}
	last := "track_ids must be the last 1 to 10 songs that played"
	for name, c := range map[string]struct {
		body, text string
		want       int
	}{
		"no songs":             {`{}`, last, 400},
		"too many songs":       {`{"track_ids":[` + many(11) + `]}`, last, 400},
		"not an id":            {`{"track_ids":["nope"]}`, "track_ids must be valid ids", 400},
		"nor what is left out": {`{"track_ids":["` + song + `"],"exclude_track_ids":["nope"]}`, "exclude_track_ids must be valid ids", 400},
		"too much left out":    {`{"track_ids":["` + song + `"],"exclude_track_ids":[` + many(max+1) + `]}`, "exclude_track_ids is longer than 11000 ids", 400},
		"no request":           {`nope`, "invalid request", 400},
		"far too large":        {`{"track_ids":["` + strings.Repeat("x", 1<<20) + `"]}`, "request entity too large", 413},
	} {
		require.Equal(t, c.text, s.refused(c.want, http.MethodPost, "/api/similar-songs", c.body), name)
	}
	rec := s.send(http.MethodPost, "/api/similar-songs", `{"track_ids":["`+song+`"],"exclude_track_ids":[`+many(max)+`]}`)
	require.Equal(t, http.StatusOK, rec.Code)
	require.Contains(t, rec.Body.String(), near)
	require.Equal(t, http.StatusUnauthorized, (&session{f: f, router: s.router}).send(http.MethodPost, "/api/similar-songs", `{}`).Code)
}

// The songs go on from the ones that played: their artists do not return at
// once, and it moves on to other songs instead of around in a circle.
func TestSimilarSongsCalledInARow(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("listener", false)
	// 120 songs in a row, each near the ten on either side; 30 artists.
	songs := make([]string, 120)
	for i := range songs {
		songs[i] = f.song(fmt.Sprint("s", i), fmt.Sprint("Song ", i), fmt.Sprint("Artist ", i%30), "", 0)
	}
	for i, id := range songs {
		var near []string
		for d := 1; d <= 10; d++ {
			for _, j := range []int{i - d, i + d} {
				if j >= 0 && j < len(songs) {
					near = append(near, songs[j])
				}
			}
		}
		f.neighbours(id, near...)
	}
	f.syncArtists()

	line, _ := s.similar(songs[:1])
	for len(line) < 100 {
		for i, song := range line[max(0, len(line)-20):] {
			s.playOn("", song["id"].(string), 20-i)
		}
		next, _ := s.similar(idsOf(line[len(line)-5:]))
		require.NotEmpty(t, next, len(line))
		line = append(line, next...)
	}
	requireGap(t, line, 3)
	ids := idsOf(line)
	slices.Sort(ids)
	require.Len(t, slices.Compact(ids), len(line), "none comes twice")
}
