//go:build integration

package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"
)

// These tests run the real scan of the analytics service on real files,
// because saved releases have to live through what it does to releases. They
// need a Python with that service's requirements in OWNWAVE_TEST_PYTHON; CI
// runs them in a step of their own, after it has installed those.

const (
	mbReleaseA = "11111111-1111-1111-1111-111111111111"
	mbReleaseB = "22222222-2222-2222-2222-222222222222"
)

// scans drives services/python-analytics/tests/scan_driver.py.
type scans struct {
	*session
	in  io.Writer
	out *bufio.Scanner
	// each runs at every pause of a scan and after it.
	each func(at string)
}

func newScans(t *testing.T) *scans {
	t.Helper()
	python := os.Getenv("OWNWAVE_TEST_PYTHON")
	if python == "" {
		t.Skip("OWNWAVE_TEST_PYTHON is not set")
	}
	f := newStationsFixture(t)
	cfg := f.pool.Config().ConnConfig
	db := url.URL{Scheme: "postgres", User: url.UserPassword(cfg.User, cfg.Password),
		Host: fmt.Sprintf("%s:%d", cfg.Host, cfg.Port), Path: cfg.Database}
	cmd := exec.Command(python, "tests/scan_driver.py", t.TempDir())
	cmd.Dir = filepath.Join("..", "python-analytics")
	cmd.Env = append(os.Environ(), "PYTHONPATH=src:tests", "DATABASE_URL="+db.String(), "ENABLE_GENRE_ANALYSIS=false")
	var log strings.Builder
	cmd.Stderr = &log
	in, err := cmd.StdinPipe()
	require.NoError(t, err)
	out, err := cmd.StdoutPipe()
	require.NoError(t, err)
	require.NoError(t, cmd.Start())
	t.Cleanup(func() {
		_ = in.Close()
		_ = cmd.Wait()
		if t.Failed() {
			t.Log(log.String())
		}
	})
	return &scans{session: f.signIn("listener", false), in: in, out: bufio.NewScanner(out), each: func(string) {}}
}

func (s *scans) send(cmd fields) map[string]any {
	s.f.t.Helper()
	line, err := json.Marshal(cmd)
	require.NoError(s.f.t, err)
	_, err = s.in.Write(append(line, '\n'))
	require.NoError(s.f.t, err)
	require.True(s.f.t, s.out.Scan(), "the scan driver has ended")
	answer := map[string]any{}
	require.NoError(s.f.t, json.Unmarshal(s.out.Bytes(), &answer), s.out.Text())
	require.NotContains(s.f.t, answer, "error")
	return answer
}

// album writes n songs into a folder.
func (s *scans) album(folder, title string, n int, tags fields) {
	s.f.t.Helper()
	if tags == nil {
		tags = fields{}
	}
	tags["albumartist"] = "Virtua"
	for i := range n {
		s.send(fields{"do": "write", "path": track(folder, i), "title": fmt.Sprintf("%s %d", title, i), "artist": "Virtua", "album": title, "tags": tags})
	}
}

func track(folder string, i int) string { return fmt.Sprintf("%s/%d.flac", folder, i) }

// tag changes the tags of the songs from and up to these numbers.
func (s *scans) tag(folder string, from, to int, tags fields) {
	s.f.t.Helper()
	for i := from; i < to; i++ {
		s.send(fields{"do": "tag", "path": track(folder, i), "tags": tags})
	}
}

// scan runs a whole scan and returns how often it paused.
func (s *scans) scan() (pauses int) {
	s.f.t.Helper()
	for answer := s.send(fields{"do": "scan"}); ; answer = s.send(fields{"do": "go"}) {
		at, paused := answer["at"].(string)
		if !paused {
			s.each("the end")
			return pauses
		}
		pauses++
		s.each(at)
	}
}

func (s *session) saved() []map[string]any {
	s.f.t.Helper()
	out := []map[string]any{}
	for _, r := range s.do(http.StatusOK, http.MethodGet, "/api/saved-releases", nil)["releases"].([]any) {
		out = append(out, r.(map[string]any))
	}
	return out
}

// theSaved is the one release the user has saved. Its page must agree.
func (s *session) theSaved(when string) map[string]any {
	s.f.t.Helper()
	list := s.saved()
	require.Len(s.f.t, list, 1, when)
	page := s.do(http.StatusOK, http.MethodGet, "/api/releases/"+list[0]["id"].(string), nil)
	require.Equal(s.f.t, true, page["saved"], when)
	require.Equal(s.f.t, page["song_count"], list[0]["song_count"], when)
	require.Equal(s.f.t, page["title"], list[0]["title"], when)
	return list[0]
}

func (s *session) save(id string) {
	s.f.t.Helper()
	s.do(http.StatusNoContent, http.MethodPut, "/api/releases/"+id+"/saved", nil)
}

func (s *session) unsave(id string) {
	s.f.t.Helper()
	s.do(http.StatusNoContent, http.MethodDelete, "/api/releases/"+id+"/saved", nil)
}

// releaseIn is the release that has the song now.
func (s *scans) releaseIn(path string) string {
	s.f.t.Helper()
	return s.f.one(`SELECT release_id::text FROM tracks WHERE path LIKE '%/' || $1`, path)
}

// whenever runs a test with the pipeline after the scan only, and with it at
// every pause of the scan too: when it runs must not change the outcome.
func whenever(t *testing.T, test func(t *testing.T, s *scans)) {
	t.Run("pipeline after the scan", func(t *testing.T) { test(t, newScans(t)) })
	t.Run("pipeline all the time", func(t *testing.T) {
		s := newScans(t)
		s.each = func(string) { s.f.runPipeline() }
		test(t, s)
	})
}

// watch checks at every pause that the save is there, with its date.
func (s *scans) watch(savedAt any) {
	before := s.each
	s.each = func(at string) {
		s.f.t.Helper()
		require.Equal(s.f.t, savedAt, s.theSaved(at)["saved_at"], at)
		before(at)
		require.Equal(s.f.t, savedAt, s.theSaved(at)["saved_at"], at)
	}
}

func TestRealScanMakesASavedReleaseAgain(t *testing.T) {
	// Each returns the folder that the files are in then.
	const moved = "Virtua/2024 Album"
	move := func(s *scans) string {
		for i := range 4 {
			s.send(fields{"do": "move", "path": track("Album", i), "to": track(moved, i)})
		}
		return moved
	}
	for name, change := range map[string]func(s *scans) string{
		"its files gain a MusicBrainz id": func(s *scans) string {
			s.tag("Album", 0, 4, fields{"musicbrainz_albumid": mbReleaseA})
			return "Album"
		},
		"its title changes": func(s *scans) string {
			s.tag("Album", 0, 4, fields{"album": "Album (Remastered)"})
			return "Album"
		},
		"its folder changes": move,
		// As a tagger does it. The size changes too, so these are new files to
		// the scan, and the tracks get new ids.
		"its files gain an id and move at once": func(s *scans) string {
			s.tag("Album", 0, 4, fields{"musicbrainz_albumid": mbReleaseA, "comment": strings.Repeat("long ", 5000)})
			return move(s)
		},
	} {
		t.Run(name, func(t *testing.T) {
			whenever(t, func(t *testing.T, s *scans) {
				s.album("Album", "Album", 4, nil)
				s.album("Other", "Other", 2, nil)
				require.Equal(t, 7, s.scan())
				old := s.releaseIn(track("Album", 0))
				s.save(old)
				savedAt := s.theSaved("before")["saved_at"]
				s.f.runPipeline()

				folder := change(s)
				s.watch(savedAt)
				require.GreaterOrEqual(t, s.scan(), 5, "a pause before each file and the prune")
				now := s.theSaved("after the scan")
				require.NotEqual(t, old, now["id"], "the scan made it again")
				require.EqualValues(t, 4, now["song_count"])
				s.do(http.StatusNotFound, http.MethodGet, "/api/releases/"+old, nil)

				s.f.runPipeline()
				require.Equal(t, now, s.theSaved("after the pipeline"))
				require.Equal(t, now["id"], s.f.one(`SELECT release_id::text FROM saved_releases`))

				// Another scan may do the same to the new release.
				s.tag(folder, 0, 4, fields{"musicbrainz_albumid": mbReleaseB})
				s.scan()
				require.Equal(t, s.releaseIn(track(folder, 0)), s.theSaved("after another scan")["id"])
				s.f.runPipeline()

				// A device that still shows the first of them can take it off.
				s.unsave(old)
				require.Empty(t, s.saved())
			})
		})
	}
}

// A release whose files end up on several ones goes to where most of them are.
func TestRealScanSplitsASavedRelease(t *testing.T) {
	// The scan goes by path, so the smaller part is always moved first.
	whenever(t, func(t *testing.T, s *scans) {
		s.album("Album", "Album", 5, nil)
		s.scan()
		s.save(s.releaseIn(track("Album", 0)))
		savedAt := s.theSaved("before")["saved_at"]
		s.tag("Album", 0, 2, fields{"musicbrainz_albumid": mbReleaseA})
		s.tag("Album", 2, 5, fields{"musicbrainz_albumid": mbReleaseB})
		s.watch(savedAt)
		s.scan()
		s.f.runPipeline()
		now := s.theSaved("after")
		require.Equal(t, s.releaseIn(track("Album", 4)), now["id"])
		require.EqualValues(t, 3, now["song_count"])
	})
}

// When only some files go, the save goes with them if they are more than half.
func TestRealScanTakesAPartOfASavedRelease(t *testing.T) {
	for retagged, moves := range map[int]bool{1: false, 2: false, 3: true} {
		t.Run(fmt.Sprintf("%d of 4", retagged), func(t *testing.T) {
			whenever(t, func(t *testing.T, s *scans) {
				s.album("Album", "Album", 4, nil)
				s.scan()
				s.save(s.releaseIn(track("Album", 0)))
				savedAt := s.theSaved("before")["saved_at"]
				s.tag("Album", 0, retagged, fields{"musicbrainz_albumid": mbReleaseA})
				s.watch(savedAt)
				s.scan()
				s.f.runPipeline()
				want, songs := track("Album", 3), 4-retagged
				if moves {
					want, songs = track("Album", 0), retagged
				}
				now := s.theSaved("after")
				require.Equal(t, s.releaseIn(want), now["id"])
				require.EqualValues(t, songs, now["song_count"])

				// The rest follows later: then it is one release again.
				s.tag("Album", retagged, 4, fields{"musicbrainz_albumid": mbReleaseA})
				s.scan()
				s.f.runPipeline()
				require.EqualValues(t, 4, s.theSaved("all of it")["song_count"])
			})
		})
	}
}

// Two folders become one release. Of two saves the older one counts.
func TestRealScanMergesTwoSavedReleases(t *testing.T) {
	whenever(t, func(t *testing.T, s *scans) {
		s.album("Album/CD1", "Album", 2, nil)
		s.album("Album/CD2", "Album", 3, nil)
		for i := range 3 { // other songs than those of the first
			s.tag("Album/CD2", i, i+1, fields{"title": fmt.Sprintf("Second %d", i)})
		}
		s.scan()
		s.save(s.releaseIn("CD2/0.flac"))
		first := s.theSaved("CD2")["saved_at"]
		s.save(s.releaseIn("CD1/0.flac"))
		require.Len(t, s.saved(), 2)
		for _, cd := range []struct {
			folder string
			songs  int
		}{{"Album/CD1", 2}, {"Album/CD2", 3}} {
			s.tag(cd.folder, 0, cd.songs, fields{"musicbrainz_albumid": mbReleaseA})
		}
		s.scan()
		now := s.theSaved("after the scan")
		require.EqualValues(t, 5, now["song_count"])
		require.Equal(t, first, now["saved_at"])
		s.f.runPipeline()
		require.Equal(t, now, s.theSaved("after the pipeline"))
		require.Equal(t, "1", s.f.one(`SELECT COUNT(*)::text FROM saved_releases`))
		s.unsave(now["id"].(string))
		require.Empty(t, s.saved())
	})
}

// Songs that leave the library take the save out of sight, and bring it back.
func TestRealScanBringsASavedReleaseBack(t *testing.T) {
	for name, tags := range map[string]fields{"with an id": {"musicbrainz_albumid": mbReleaseA}, "by its folder": {}} {
		t.Run(name, func(t *testing.T) {
			whenever(t, func(t *testing.T, s *scans) {
				s.album("Album", "Album", 2, tags)
				s.album("Other", "Other", 1, nil) // an empty library is not pruned
				s.scan()
				old := s.releaseIn(track("Album", 0))
				s.save(old)
				savedAt := s.theSaved("before")["saved_at"]
				remove := func() {
					for i := range 2 {
						s.send(fields{"do": "delete", "path": track("Album", i)})
					}
					s.scan()
					s.f.runPipeline()
					require.Empty(t, s.saved(), "there is nothing to open or play")
				}
				remove()
				s.album("Album", "Album", 3, tags)
				s.scan()
				now := s.theSaved("back")
				require.NotEqual(t, old, now["id"])
				require.Equal(t, savedAt, now["saved_at"])
				require.EqualValues(t, 3, now["song_count"])
				s.f.runPipeline()
				require.Equal(t, now, s.theSaved("after the pipeline"))

				// Taken off while it was away, it does not come back.
				s.f.exec(`UPDATE saved_releases SET former_ids = '{}'`)
				s.send(fields{"do": "delete", "path": track("Album", 2)})
				remove()
				s.unsave(now["id"].(string))
				s.album("Album", "Album", 2, tags)
				s.scan()
				s.f.runPipeline()
				require.Empty(t, s.saved())
			})
		})
	}
}
