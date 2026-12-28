//go:build integration

package main

import (
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/streaming"
)

// phones is a server with real songs and a real ffmpeg.
type phones struct {
	*stationsFixture
	music, ffmpeg string
}

func newPhones(t *testing.T) *phones {
	ffmpeg, err := exec.LookPath("ffmpeg")
	if err != nil {
		t.Skip("ffmpeg not installed")
	}
	p := &phones{stationsFixture: newStationsFixture(t), music: t.TempDir(), ffmpeg: ffmpeg}
	p.restart(t.TempDir())
	return p
}

// restart is a new server process on the same database, music and cache.
func (p *phones) restart(cache string) {
	h := NewHandler(p.pool, Config{MusicDir: p.music, FFmpegPath: p.ffmpeg, TranscodeCacheDir: cache, TranscodeCacheMB: 500})
	p.t.Cleanup(h.Close)
	p.h = h
}

// run runs ffmpeg.
func (p *phones) run(args ...string) {
	p.t.Helper()
	out, err := exec.Command(p.ffmpeg, append([]string{"-hide_banner", "-loglevel", "error", "-y"}, args...)...).CombinedOutput()
	require.NoError(p.t, err, string(out))
}

// song puts a tone in the library, as a scan would.
func (p *phones) song(name string, hertz, seconds int) (id, path string) {
	p.t.Helper()
	path = filepath.Join(p.music, name+".flac")
	p.tone(path, hertz, seconds)
	id = p.one(`INSERT INTO tracks (path, title, duration_seconds) VALUES ($1, $2, $3) RETURNING id::text`, path, name, seconds)
	p.scanned(id, path)
	return id, path
}

func (p *phones) tone(path string, hertz, seconds int) {
	p.t.Helper()
	p.run("-f", "lavfi", "-i", fmt.Sprintf("sine=f=%d:d=%d", hertz, seconds), "-ac", "2", path)
}

// scanned stores what a scan notes about the file. Python makes the time from
// a floating point number of seconds.
func (p *phones) scanned(id, path string) {
	p.t.Helper()
	info, err := os.Stat(path)
	require.NoError(p.t, err)
	seconds := float64(info.ModTime().UnixNano()) / 1e9
	p.exec(`UPDATE tracks SET path = $2, file_size = $3, file_mtime = to_timestamp($4) WHERE id = $1::uuid`, id, path, info.Size(), seconds)
}

func downloadPath(id, query string) string { return "/api/tracks/" + id + "/download" + query }

func (s *session) get(path string, header ...string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodGet, path, nil)
	req.Header.Set("Authorization", "Bearer "+s.token)
	for i := 0; i+1 < len(header); i += 2 {
		req.Header.Set(header[i], header[i+1])
	}
	rec := httptest.NewRecorder()
	s.router.ServeHTTP(rec, req)
	return rec
}

// download asks until the file is there, as an app does.
func (s *session) download(path string, header ...string) *httptest.ResponseRecorder {
	s.f.t.Helper()
	for range 20 {
		rec := s.get(path, header...)
		if rec.Code != http.StatusServiceUnavailable {
			return rec
		}
		require.NotEmpty(s.f.t, rec.Header().Get("Retry-After"))
	}
	s.f.t.Fatal("never ready")
	return nil
}

// check asks about downloads and returns the state of each, in order, and the
// versions to keep.
func (s *session) check(have ...fields) (states, versions []string) {
	s.f.t.Helper()
	answer := s.do(http.StatusOK, http.MethodPost, "/api/downloads/check", fields{"tracks": append([]fields{}, have...)})
	for i, a := range answer["tracks"].([]any) {
		a := a.(map[string]any)
		require.Equal(s.f.t, have[i]["id"], a["id"])
		states = append(states, a["state"].(string))
		v, _ := a["version"].(string)
		versions = append(versions, v)
	}
	require.Len(s.f.t, states, len(have))
	return states, versions
}

func TestDownloadIsCompleteAndGoesOn(t *testing.T) {
	p := newPhones(t)
	alice := p.signIn("alice", false)
	id, _ := p.song("tone", 440, 20)
	cache := p.t.TempDir()
	p.restart(cache)
	alice.router = newRouter(p.h, "")

	for quality, contentType := range map[string]string{"": "audio/ogg", "original": "audio/flac", "high": "audio/ogg", "normal": "audio/ogg", "low": "audio/ogg", "aac": "audio/aac"} {
		path := downloadPath(id, "?quality="+quality)
		if quality == "" {
			path = downloadPath(id, "")
		}
		whole := alice.download(path)
		require.Equal(t, http.StatusOK, whole.Code, whole.Body.String())
		require.Equal(t, contentType, whole.Header().Get("Content-Type"), quality)
		require.Equal(t, strconv.Itoa(whole.Body.Len()), whole.Header().Get("Content-Length"), quality)
		require.Equal(t, "bytes", whole.Header().Get("Accept-Ranges"))
		for name, values := range whole.Header() {
			require.NotContains(t, strings.Join(values, " "), "tone", "no file path in %s", name)
		}

		// The connection broke, the server was restarted, and the cache was
		// emptied meanwhile: the file is made again and is the same.
		require.NoError(t, os.RemoveAll(cache))
		p.h.Close()
		p.restart(cache)
		alice.router = newRouter(p.h, "")
		etag, half := whole.Header().Get("ETag"), whole.Body.Len()/2
		rest := alice.download(path, "Range", fmt.Sprintf("bytes=%d-", half), "If-Range", etag)
		require.Equal(t, http.StatusPartialContent, rest.Code, quality)
		require.Equal(t, etag, rest.Header().Get("ETag"), quality)
		require.Equal(t, whole.Body.Bytes()[half:], rest.Body.Bytes(), quality)
		require.Equal(t, whole.Header().Get(streaming.VersionHeader), rest.Header().Get(streaming.VersionHeader))
	}
}

func TestDownloadOfASongThatChanged(t *testing.T) {
	p := newPhones(t)
	alice := p.signIn("alice", false)
	id, path := p.song("tone", 440, 10)
	for _, query := range []string{"?quality=high", "?quality=original"} {
		first := alice.download(downloadPath(id, query))
		etag := first.Header().Get("ETag")
		p.tone(path, 880, 10)
		p.scanned(id, path)
		whole := alice.download(downloadPath(id, query), "Range", "bytes=1000-", "If-Range", etag)
		require.Equal(t, http.StatusOK, whole.Code, "from the start, and never the rest of another file")
		require.NotEqual(t, etag, whole.Header().Get("ETag"))
		require.NotEqual(t, sha256.Sum256(first.Body.Bytes()), sha256.Sum256(whole.Body.Bytes()))
		refused := alice.download(downloadPath(id, query), "Range", "bytes=1000-", "If-Match", etag)
		require.Equal(t, http.StatusPreconditionFailed, refused.Code)
		// A part without a word about which file would hide the change.
		require.Equal(t, http.StatusPreconditionRequired, alice.get(downloadPath(id, query), "Range", "bytes=1000-").Code)
		require.Equal(t, http.StatusPartialContent, alice.get(downloadPath(id, query), "Range", "bytes=0-").Code)
		p.tone(path, 440, 10)
		p.scanned(id, path)
	}
}

func TestDownloadAnswers(t *testing.T) {
	p := newPhones(t)
	alice := p.signIn("alice", false)
	id, path := p.song("tone", 440, 5)

	require.Equal(t, http.StatusUnauthorized, (&session{f: p.stationsFixture, router: alice.router}).get(downloadPath(id, "")).Code)
	require.Equal(t, http.StatusBadRequest, alice.get(downloadPath("tone", "")).Code)
	require.Equal(t, http.StatusBadRequest, alice.get(downloadPath(id, "?quality=best")).Code)

	gone := alice.get(downloadPath(uuid.NewString(), ""))
	require.Equal(t, http.StatusNoContent, gone.Code, "hundreds of 404s would get the phone banned")
	require.Empty(t, gone.Header().Get("ETag"))

	// The music folder is away, which is not the same as gone.
	require.NoError(t, os.Rename(path, path+".away"))
	away := alice.get(downloadPath(id, ""))
	require.Equal(t, http.StatusServiceUnavailable, away.Code)
	require.Equal(t, "300", away.Header().Get("Retry-After"))
	require.NotContains(t, away.Body.String(), p.music)
	states, _ := alice.check(fields{"id": id})
	require.Equal(t, []string{"there"}, states)

	outside := p.one(`INSERT INTO tracks (path, title) VALUES ('/etc/passwd', 'x') RETURNING id::text`)
	require.Equal(t, http.StatusServiceUnavailable, alice.get(downloadPath(outside, "?quality=original")).Code, "only files in the music folder")

	broken := filepath.Join(p.music, "broken.flac")
	require.NoError(t, os.WriteFile(broken, []byte("no sound"), 0o644))
	brokenID := p.one(`INSERT INTO tracks (path, title) VALUES ($1, 'broken') RETURNING id::text`, broken)
	rec := alice.download(downloadPath(brokenID, ""))
	require.Equal(t, http.StatusInternalServerError, rec.Code)
	require.NotContains(t, rec.Body.String(), p.music)

	p.pool.Close()
	require.NotEqual(t, http.StatusNoContent, alice.get(downloadPath(id, "")).Code, "a database that is down says nothing about the song")
}

// Not ready is told in time: apps give up on a silent connection after ten
// seconds.
func TestDownloadThatIsNotReady(t *testing.T) {
	p := newPhones(t)
	alice := p.signIn("alice", false)
	id, _ := p.song("tone", 440, 5)
	slow := filepath.Join(t.TempDir(), "ffmpeg")
	require.NoError(t, os.WriteFile(slow, []byte("#!/bin/sh\nexec sleep 60\n"), 0o755))
	p.ffmpeg = slow
	p.restart(t.TempDir())
	alice.router = newRouter(p.h, "")
	start := time.Now()
	rec := alice.get(downloadPath(id, ""))
	require.Equal(t, http.StatusServiceUnavailable, rec.Code)
	require.NotEmpty(t, rec.Header().Get("Retry-After"))
	require.Less(t, time.Since(start), 8*time.Second)
}

// Two phones and a browser at one address: downloads and plays do not use up
// each other's budget, and each user has their own.
func TestDownloadsHaveTheirOwnBudget(t *testing.T) {
	p := newPhones(t)
	alice, bob := p.signIn("alice", false), p.signIn("bob", false)
	bob.router = alice.router // one server
	id, _ := p.song("tone", 440, 2)
	require.Equal(t, http.StatusOK, alice.download(downloadPath(id, "")).Code)

	allowed := 0
	var refused *httptest.ResponseRecorder
	for refused == nil {
		rec := alice.get(downloadPath(id, ""), "Range", "bytes=0-9")
		if rec.Code == http.StatusTooManyRequests {
			refused = rec
			break
		}
		require.Equal(t, http.StatusPartialContent, rec.Code)
		allowed++
		require.Less(t, allowed, 1000)
	}
	require.GreaterOrEqual(t, allowed, 290, "a playlist of some hundred songs")
	wait, err := strconv.Atoi(refused.Header().Get("Retry-After"))
	require.NoError(t, err)
	require.Positive(t, wait)

	require.Equal(t, http.StatusOK, bob.get(downloadPath(id, "")).Code, "another user")
	for i := range 60 {
		require.Equal(t, http.StatusOK, alice.get("/api/stream/"+id+"?quality=high").Code, "play %d", i)
	}
	require.Equal(t, http.StatusTooManyRequests, alice.get("/api/stream/"+id+"?quality=high").Code, "the limit for playing is as it was")
	time.Sleep(time.Duration(wait) * time.Second)
	require.Equal(t, http.StatusOK, alice.get(downloadPath(id, "")).Code, "Retry-After was true")
}

func TestCheckDownloads(t *testing.T) {
	p := newPhones(t)
	alice := p.signIn("alice", false)
	version := func(id, query string) string {
		rec := alice.download(downloadPath(id, query))
		require.Equal(t, http.StatusOK, rec.Code)
		return rec.Header().Get(streaming.VersionHeader)
	}
	type made struct{ id, path, high, original string }
	songs := map[string]*made{}
	names := []string{"same", "retagged", "replaced", "moved", "copy", "gone", "louder", "away"}
	for i, name := range names {
		id, path := p.song(name, 300+100*i, 5)
		p.exec(`INSERT INTO audio_features (track_id, loudness) VALUES ($1::uuid, -20)`, id)
		songs[name] = &made{id, path, version(id, ""), version(id, "?quality=original")}
	}

	s := songs["retagged"]
	p.run("-i", s.path, "-c", "copy", "-metadata", "title=Quite another title", s.path+".new.flac")
	require.NoError(t, os.Rename(s.path+".new.flac", s.path))
	p.scanned(s.id, s.path)
	s = songs["replaced"]
	p.tone(s.path, 1500, 5)
	p.scanned(s.id, s.path)
	s = songs["moved"]
	require.NoError(t, os.Rename(s.path, filepath.Join(p.music, "elsewhere.flac")))
	p.scanned(s.id, filepath.Join(p.music, "elsewhere.flac"))
	p.exec(`INSERT INTO track_copies (track_id, copy_of) VALUES ($1::uuid, $2::uuid)`, songs["copy"].id, songs["same"].id)
	p.exec(`DELETE FROM tracks WHERE id = $1::uuid`, songs["gone"].id)
	p.exec(`UPDATE audio_features SET loudness = -12 WHERE track_id = $1::uuid`, songs["louder"].id)
	require.NoError(t, os.Remove(songs["away"].path))

	var high, original []fields
	for _, name := range names {
		high = append(high, fields{"id": songs[name].id, "version": songs[name].high})
		original = append(original, fields{"id": songs[name].id, "version": songs[name].original})
	}
	states, versions := alice.check(high...)
	require.Equal(t, []string{"there", "there", "changed", "there", "there", "gone", "changed", "there"}, states)
	require.NotEqual(t, songs["retagged"].high, versions[1], "a new version to keep")
	require.Equal(t, songs["same"].high, versions[0])
	require.Empty(t, versions[2])
	states, _ = alice.check(original...)
	require.Equal(t, []string{"there", "there", "changed", "there", "there", "gone", "there", "there"}, states)

	states, versions = alice.check(fields{"id": songs["same"].id}, fields{"id": uuid.NewString()}, fields{"id": "no id"},
		fields{"id": songs["same"].id, "version": nil}, fields{"id": songs["same"].id, "version": "of another server"})
	require.Equal(t, []string{"there", "gone", "gone", "there", "changed"}, states)
	require.Equal(t, []string{"", "", "", "", ""}, versions)
}

func TestCheckDownloadsTakes500(t *testing.T) {
	f := newStationsFixture(t)
	alice := f.signIn("alice", false)
	have := make([]fields, 501)
	for i := range have {
		have[i] = fields{"id": uuid.NewString()}
	}
	states, _ := alice.check(have[:500]...)
	require.Len(t, states, 500)
	alice.do(http.StatusBadRequest, http.MethodPost, "/api/downloads/check", fields{"tracks": have})
	require.Equal(t, http.StatusBadRequest, alice.send(http.MethodPost, "/api/downloads/check", "songs").Code)
	alice.do(http.StatusBadRequest, http.MethodPost, "/api/downloads/check", fields{})
	states, _ = alice.check()
	require.Empty(t, states, "a phone without downloads")
	require.Equal(t, http.StatusUnauthorized, (&session{f: f, router: alice.router}).send(http.MethodPost, "/api/downloads/check", `{"tracks":[]}`).Code)
}

// Playing goes on as before while a phone downloads as fast as it can.
func TestPlaysDuringDownloadsWithFFmpeg(t *testing.T) {
	p := newPhones(t)
	alice, bob := p.signIn("alice", false), p.signIn("bob", false)
	bob.router = alice.router
	var ids []string
	for i := range 8 {
		id, _ := p.song(fmt.Sprintf("song %d", i), 200+50*i, 60)
		ids = append(ids, id)
	}
	played, _ := p.song("played", 1000, 60)
	server := httptest.NewServer(alice.router)
	defer server.Close()

	downloaded := make(chan int, 4)
	for worker := range 4 {
		go func() {
			done := 0
			for i := worker; i < len(ids); i += 4 {
				if alice.download(downloadPath(ids[i], "")).Code == http.StatusOK {
					done++
				}
			}
			downloaded <- done
		}()
	}
	time.Sleep(200 * time.Millisecond)
	start := time.Now()
	req, err := http.NewRequest(http.MethodGet, server.URL+"/api/stream/"+played+"?quality=high", nil)
	require.NoError(t, err)
	req.Header.Set("Authorization", "Bearer "+bob.token)
	res, err := http.DefaultClient.Do(req)
	require.NoError(t, err)
	defer res.Body.Close()
	require.Equal(t, http.StatusOK, res.StatusCode)
	_, err = res.Body.Read(make([]byte, 1))
	require.NoError(t, err)
	require.Less(t, time.Since(start), 5*time.Second)
	total := 0
	for range 4 {
		total += <-downloaded
	}
	require.Equal(t, len(ids), total)
}

// What the real scan does to files (see saved_scan_integration_test.go for how
// these run) says what a phone must do with its downloads.
func TestRealScanAndDownloads(t *testing.T) {
	whenever(t, func(t *testing.T, s *scans) {
		ffmpeg, err := exec.LookPath("ffmpeg")
		if err != nil {
			t.Skip("ffmpeg not installed")
		}
		s.album("Album", "Album", 4, nil)
		s.scan()
		p := &phones{stationsFixture: s.f, ffmpeg: ffmpeg}
		p.music = filepath.Dir(filepath.Dir(p.one(`SELECT path FROM tracks LIMIT 1`)))
		p.restart(t.TempDir())
		phone := s.session
		phone.router = newRouter(p.h, "")
		var have []fields
		for i := range 4 {
			id := s.trackIn(track("Album", i))
			rec := phone.download(downloadPath(id, ""))
			require.Equal(t, http.StatusOK, rec.Code, rec.Body.String())
			have = append(have, fields{"id": id, "version": rec.Header().Get(streaming.VersionHeader)})
		}
		states, versions := phone.check(have...)
		require.Equal(t, []string{"there", "there", "there", "there"}, states)
		for i, v := range versions {
			require.Equal(t, have[i]["version"], v, "the size and the time are those the scan stored")
		}

		// Other tags, another place, and a file that is really gone.
		s.tag("Album", 0, 1, fields{"comment": strings.Repeat("long ", 5000)})
		s.send(fields{"do": "move", "path": track("Album", 1), "to": track("Elsewhere", 1)})
		s.send(fields{"do": "delete", "path": track("Album", 2)})
		s.scan()
		states, _ = phone.check(have...)
		require.Equal(t, []string{"there", "there", "gone", "there"}, states)

		// The music folder is there but empty, as when a disk is not mounted.
		s.send(fields{"do": "delete", "path": track("Album", 0)})
		s.send(fields{"do": "delete", "path": track("Elsewhere", 1)})
		s.send(fields{"do": "delete", "path": track("Album", 3)})
		s.scan()
		states, _ = phone.check(have...)
		require.Equal(t, []string{"there", "there", "gone", "there"}, states)
		require.Equal(t, http.StatusServiceUnavailable, phone.get(downloadPath(have[0]["id"].(string), "")).Code)
	})
}
