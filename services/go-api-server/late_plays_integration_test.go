//go:build integration

package main

import (
	"fmt"
	"net/http"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"
)

func (s *session) played(track string, body any) {
	s.f.t.Helper()
	s.do(http.StatusNoContent, http.MethodPost, "/api/tracks/"+track+"/played", body)
}

// late is a play that a phone reports afterwards.
func late(ago time.Duration, station string) fields {
	return fields{"id": uuid.NewString(), "played_at": time.Now().Add(-ago).Format(time.RFC3339Nano), "station_id": station}
}

func (f *stationsFixture) playCount() string {
	f.t.Helper()
	return f.one(`SELECT COUNT(*)::text FROM listening_history`)
}

func TestPlayedWithAnIDAndATime(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob := f.signIn("alice", false), f.signIn("bob", false)
	song := f.one(`INSERT INTO tracks (path, title) VALUES ('/m/song.flac', 'Song') RETURNING id::text`)
	report := late(48*time.Hour, "")
	for range 3 {
		alice.played(song, report)
	}
	require.Equal(t, "1", f.playCount(), "a known id counts once")
	require.Equal(t, "48", f.one(`SELECT round(extract(epoch FROM NOW() - played_at) / 3600)::text FROM listening_history`))
	bob.played(song, report)
	require.Equal(t, "2", f.playCount(), "the id of another user says nothing")

	// As apps and the web player report, today and before.
	for _, body := range []string{"", "{}", `{"station_id":""}`, `{"station_id":"","id":null,"played_at":null}`, "not JSON"} {
		require.Equal(t, http.StatusNoContent, alice.send(http.MethodPost, "/api/tracks/"+song+"/played", body).Code, body)
	}
	require.Equal(t, "7", f.playCount(), "each counts, now")
	require.Equal(t, "5", f.one(`SELECT COUNT(*)::text FROM listening_history WHERE played_at > NOW() - interval '1 minute'`))

	// Clients drop a report that is refused, so these are left out quietly.
	for name, body := range map[string]string{
		"id":            `{"id":"1","played_at":"` + time.Now().Format(time.RFC3339) + `"}`,
		"a number":      `{"id":7}`,
		"no id at all":  `{"id":""}`,
		"time":          `{"id":"` + uuid.NewString() + `","played_at":"yesterday"}`,
		"time a number": `{"id":"` + uuid.NewString() + `","played_at":1766900000}`,
		"too old":       `{"id":"` + uuid.NewString() + `","played_at":"` + time.Now().Add(-91*24*time.Hour).Format(time.RFC3339) + `"}`,
	} {
		rec := alice.send(http.MethodPost, "/api/tracks/"+song+"/played", body)
		require.Equal(t, http.StatusNoContent, rec.Code, name)
		require.Equal(t, "7", f.playCount(), name)
	}

	// The song and the station may be gone when the phone is back.
	alice.played(uuid.NewString(), late(time.Hour, ""))
	require.Equal(t, "7", f.playCount())
	alice.played(song, late(time.Hour, uuid.NewString()))
	require.Equal(t, "8", f.playCount())
}

func (s *session) queueIDs(station string) []string {
	s.f.t.Helper()
	return idsOf(s.queue(station))
}

// What goes by the history goes by when a song was really played: a play that
// arrives late, and after a later one, changes nothing else.
func TestLatePlaysAndWhatReadsTheHistory(t *testing.T) {
	const day = 24 * time.Hour
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	list := f.playlist("mix", 5, "techno")
	songs := make([]string, 5)
	for i := range songs {
		songs[i] = f.one(`SELECT id::text FROM tracks WHERE path = $1`, fmt.Sprintf("/m/mix/%d", i))
	}
	station := func(name string) string {
		return alice.do(http.StatusCreated, http.MethodPost, "/api/stations", fields{"name": name, "playlist_ids": []string{list}})["id"].(string)
	}
	first, second := station("First"), station("Second")

	// Heard on the first station: 3 now, 0 an hour ago, 1 ten days and 2 thirty
	// days ago, and 4 never. They arrive in another order.
	alice.played(songs[3], fields{"station_id": first})
	alice.played(songs[2], late(30*day, first))
	alice.played(songs[0], late(time.Hour, first))
	alice.played(songs[1], late(10*day, first))
	alice.played(songs[3], late(20*day, first)) // the older play of a song that was just heard
	require.Equal(t, []string{songs[4], songs[2], songs[1], songs[0], songs[3]}, alice.queueIDs(first))

	alice.played(songs[0], late(2*day, second))
	var recent []string
	for _, item := range alice.do(http.StatusOK, http.MethodGet, "/api/browse?node=recent", nil)["items"].([]any) {
		recent = append(recent, item.(map[string]any)["station_id"].(string))
	}
	require.Equal(t, []string{first, second}, recent, "Recently played: the second was reported last and heard first")

	history := alice.do(http.StatusOK, http.MethodGet, "/api/history", nil)["history"].([]any)
	var order []string
	for _, h := range history {
		order = append(order, h.(map[string]any)["track_id"].(string))
	}
	require.Equal(t, []string{songs[3], songs[0], songs[0], songs[1], songs[3], songs[2]}, order)
}

// A song station begins with its song, unless the user is listening to it now
// (ADR 0013). A play of this morning that arrives now is not listening.
func TestLatePlaysOnASongStation(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	songs := append([]string{f.song("song", "Song", "Virtua", "Album", 1)}, f.songs("near", "", 4)...)
	f.neighbours(songs[0], songs[1:]...)
	f.syncArtists()
	station := alice.songStation(songs[0])["id"].(string)

	// Heard in this order: the station's own song is not the first.
	heard := []string{songs[1], songs[0], songs[2], songs[3], songs[4]}
	for i, song := range heard {
		alice.played(song, late(3*time.Hour-time.Duration(i)*4*time.Minute, station))
	}
	require.Equal(t, songs[0], alice.queueIDs(station)[0], "it is started")

	// The plays of the last minutes arrive with it on, so it goes on. One from
	// yesterday that comes in after them does not change that.
	for i, song := range heard {
		alice.played(song, late(time.Duration(len(heard)-i)*time.Minute, station))
	}
	require.Equal(t, heard, alice.queueIDs(station), "it goes on")
	alice.played(f.one(`INSERT INTO tracks (path, title) VALUES ('/m/other', 'Other') RETURNING id::text`), late(24*time.Hour, ""))
	require.Equal(t, heard, alice.queueIDs(station))
}

// One by one, as #201 sends them: a week offline.
func TestAWeekOfLatePlays(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	song := f.one(`INSERT INTO tracks (path, title) VALUES ('/m/song.flac', 'Song') RETURNING id::text`)
	start := time.Now()
	for i := range 500 {
		alice.played(song, late(time.Duration(i)*20*time.Minute, ""))
	}
	require.Equal(t, "500", f.playCount(), "no limit stops them")
	t.Logf("500 late plays took %s", time.Since(start).Round(time.Millisecond))
}
