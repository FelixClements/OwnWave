//go:build integration

package main

import (
	"net/http"
	"strings"
	"sync"
	"testing"

	"github.com/stretchr/testify/require"
)

// Song stations through what the real scan does to files (see
// saved_scan_integration_test.go for how these run).

// trackIn is the track id of the file there now.
func (s *scans) trackIn(path string) string {
	s.f.t.Helper()
	return s.f.one(`SELECT id::text FROM tracks WHERE path LIKE '%/' || $1`, path)
}

// sound gives the songs of a folder embeddings, each two degrees further on.
func (s *scans) sound(folder string, n int, from float64) {
	s.f.t.Helper()
	for i := range n {
		s.f.sounds(s.trackIn(track(folder, i)), from+2*float64(i))
	}
}

// stationOfTheFirst makes a library of two albums that sound alike, and a
// station of the first song. It plays that song, one more by its artist and
// two others.
func stationOfTheFirst(t *testing.T, s *scans) (station, song string) {
	t.Helper()
	s.album("Album", "Album", 1, nil)
	for i, artist := range []string{"Akraa", "Someone", "Another"} {
		s.send(fields{"do": "write", "path": track("Other", i), "title": artist + "'s song", "artist": artist, "album": "Other", "tags": fields{}})
	}
	s.scan()
	s.sound("Album", 1, 0)
	s.sound("Other", 3, 2)
	s.f.runPipeline()
	song = s.trackIn(track("Album", 0))
	station = s.songStation(song)["id"].(string)
	require.Len(t, s.queue(station), 4)
	return station, song
}

// watchStation checks the station at every pause of the scan: it always has
// its name and at least the similar songs.
func (s *scans) watchStation(id string) {
	before := s.each
	check := func(at string) {
		s.f.t.Helper()
		st := s.station(id)
		require.Equal(s.f.t, "Album 0", st["name"], at)
		require.GreaterOrEqual(s.f.t, st["track_count"], 3.0, at)
	}
	s.each = func(at string) {
		s.f.t.Helper()
		check(at)
		before(at)
		check(at)
	}
}

func TestRealScanTakesASongFromItsStation(t *testing.T) {
	whenever(t, func(t *testing.T, s *scans) {
		id, song := stationOfTheFirst(t, s)
		s.watchStation(id)
		first := idsOf(s.queue(id))
		s.send(fields{"do": "delete", "path": track("Album", 0)})
		s.scan()
		s.f.runPipeline()
		require.Equal(t, first[1:], idsOf(s.queue(id)), "it plays the songs like it")
		require.Equal(t, fields{"id": song, "title": "Album 0", "artist": "Virtua", "in_library": false}, s.station(id)["song"])

		// The song returns, as a new file.
		s.album("Album", "Album", 1, nil)
		s.scan()
		s.f.runPipeline()
		back := s.trackIn(track("Album", 0))
		require.NotEqual(t, song, back)
		require.Equal(t, append([]string{back}, first[1:]...), idsOf(s.queue(id)), "before it is analysed")
		s.sound("Album", 1, 0)
		s.f.runPipeline()
		require.Equal(t, append([]string{back}, first[1:]...), idsOf(s.queue(id)))
		require.Equal(t, fields{"id": back, "title": "Album 0", "artist": "Virtua", "in_library": true}, s.station(id)["song"])
		require.Equal(t, id, s.songStation(back)["id"])
	})
}

func TestRealScanMovesTheSongOfAStation(t *testing.T) {
	const to = "Virtua/2024 Album"
	for name, c := range map[string]struct {
		change  func(s *scans)
		sameRow bool
	}{
		"moved": {func(s *scans) { s.send(fields{"do": "move", "path": track("Album", 0), "to": track(to, 0)}) }, true},
		"replaced": {func(s *scans) {
			// A bigger file somewhere else: another track to the scan.
			s.tag("Album", 0, 1, fields{"comment": strings.Repeat("long ", 5000)})
			s.send(fields{"do": "move", "path": track("Album", 0), "to": track(to, 0)})
		}, false},
	} {
		t.Run(name, func(t *testing.T) {
			whenever(t, func(t *testing.T, s *scans) {
				id, song := stationOfTheFirst(t, s)
				s.watchStation(id)
				rest := idsOf(s.queue(id))[1:]
				c.change(s)
				s.scan()
				s.f.runPipeline()
				now := s.trackIn(track(to, 0))
				require.Equal(t, c.sameRow, now == song)
				require.Equal(t, append([]string{now}, rest...), idsOf(s.queue(id)))
				require.Equal(t, id, s.songStation(now)["id"])
				require.Equal(t, 1, s.stationCount())
			})
		})
	}
}

// The best copy of the song goes, and the station plays the one that is left.
func TestRealScanTakesACopyOfTheSongOfAStation(t *testing.T) {
	whenever(t, func(t *testing.T, s *scans) {
		s.album("Album", "Album", 1, nil)
		s.send(fields{"do": "write", "path": track("Best Of", 0), "title": "Album 0", "artist": "Virtua", "album": "Best Of", "tags": fields{"comment": strings.Repeat("long ", 5000)}})
		s.send(fields{"do": "write", "path": track("Other", 0), "title": "Else", "artist": "Akraa", "album": "Other", "tags": fields{}})
		s.scan()
		s.sound("Album", 1, 0)
		s.sound("Best Of", 1, 0)
		s.sound("Other", 1, 2)
		s.f.runPipeline()
		copies := []string{s.trackIn(track("Album", 0)), s.trackIn(track("Best Of", 0))}
		folders := []string{"Album", "Best Of"}
		best := 0
		if s.f.one(`SELECT song_id::text FROM songs WHERE track_id = $1::uuid`, copies[0]) != copies[0] {
			best = 1
		}
		id := s.songStation(copies[best])["id"].(string)
		require.Equal(t, copies[best], s.queue(id)[0]["id"])
		s.send(fields{"do": "delete", "path": track(folders[best], 0)})
		s.scan()
		s.f.runPipeline()
		require.Equal(t, []string{copies[1-best], s.trackIn(track("Other", 0))}, idsOf(s.queue(id)))
		require.Equal(t, id, s.songStation(copies[1-best])["id"])
	})
}

// A scan and the users go on at the same time: nobody waits for the other.
func TestRealScanWhileSongStationsAreMade(t *testing.T) {
	s := newScans(t)
	id, song := stationOfTheFirst(t, s)
	others := []string{s.trackIn(track("Other", 0)), s.trackIn(track("Other", 1))}
	stop := make(chan struct{})
	var wg sync.WaitGroup
	for _, song := range append(others, song) {
		wg.Go(func() {
			for {
				select {
				case <-stop:
					return
				default:
				}
				rec := s.session.send(http.MethodPost, "/api/stations", `{"song_id":"`+song+`"}`)
				if rec.Code == http.StatusCreated {
					made := decode[fields](t, rec)["id"].(string)
					s.session.send(http.MethodPost, "/api/tracks/"+song+"/played", `{"station_id":"`+made+`"}`)
					s.session.send(http.MethodGet, "/api/stations/"+made+"/queue", "")
					if made != id {
						s.session.send(http.MethodDelete, "/api/stations/"+made, "")
					}
				} else if rec.Code != http.StatusBadRequest { // gone from the library
					t.Errorf("%d %s", rec.Code, rec.Body)
				}
			}
		})
	}
	s.each = func(string) { s.f.runPipeline() }
	for range 3 {
		s.send(fields{"do": "delete", "path": track("Album", 0)})
		s.tag("Other", 0, 3, fields{"comment": "again"})
		s.scan()
		s.album("Album", "Album", 1, nil)
		s.scan()
	}
	close(stop)
	wg.Wait()
	s.f.runPipeline()
	require.Equal(t, s.trackIn(track("Album", 0)), s.queue(id)[0]["id"])
}
