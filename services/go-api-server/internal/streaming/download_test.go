package streaming

import (
	"context"
	"io"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

// studio is a music folder with an ffmpeg that tests can hold. A song's file
// is "<tags>|<sound>", and its transcode "start-<sound>-end": the start is
// there at once, the rest when the song is not held. The sound "broken" cannot
// be read. A song that is failing is on a disk that goes away halfway: ffmpeg
// says so and ends as if all was well. Without +bitexact no two transcodes are the same, as with Opus.
type studio struct {
	t      *testing.T
	music  string
	runs   string
	cache  *Cache
	d      *Downloads
	ffmpeg string
}

func newStudio(t *testing.T, maxBytes int64, slots int) *studio {
	t.Helper()
	dir := t.TempDir()
	s := &studio{t: t, music: filepath.Join(dir, "music"), runs: filepath.Join(dir, "runs"), ffmpeg: filepath.Join(dir, "ffmpeg")}
	require.NoError(t, os.Mkdir(s.music, 0o755))
	script := `#!/bin/sh
in= form= exact= prev=
for a; do
  case "$prev" in -i) in=$a ;; -f) form=$a ;; esac
  [ "$a" = +bitexact ] && exact=yes
  prev=$a
done
sound=$(sed 's/^[^|]*|//' "$in") || exit 1
[ "$sound" = broken ] && { [ "$form" = md5 ] || echo "$in" >> '` + s.runs + `'; echo "cannot read it" >&2; exit 1; }
[ -e "$in.failing" ] && { echo "[in#0/flac @ 0x1] Error during demuxing: Input/output error" >&2; sound=half; }
if [ "$form" = md5 ]; then echo "MD5=$(printf %s "$sound" | md5sum | cut -c1-32)"; exit 0; fi
echo "$in" >> '` + s.runs + `'
printf 'start-' > "$prev"
while [ -e "$in.hold" ]; do sleep 0.01; done
[ -n "$exact" ] || sound="$sound$$"
printf '%s-end' "$sound" >> "$prev"
`
	require.NoError(t, os.WriteFile(s.ffmpeg, []byte(script), 0o755))
	var err error
	s.cache, err = NewCache(filepath.Join(dir, "cache"), maxBytes, s.ffmpeg, slots)
	require.NoError(t, err)
	s.cache.poll = 5 * time.Millisecond
	s.d = NewDownloads(s.cache, s.ffmpeg)
	t.Cleanup(func() { s.d.Close(); s.cache.Close() })
	return s
}

func (s *studio) path(name string) string { return filepath.Join(s.music, name+".flac") }

func (s *studio) song(name, content string) string {
	s.t.Helper()
	require.NoError(s.t, os.WriteFile(s.path(name), []byte(content), 0o644))
	return s.path(name)
}

func (s *studio) hold(names ...string) {
	for _, n := range names {
		require.NoError(s.t, os.WriteFile(s.path(n)+".hold", nil, 0o644))
	}
}

func (s *studio) release(names ...string) {
	for _, n := range names {
		require.NoError(s.t, os.Remove(s.path(n)+".hold"))
	}
}

// transcodes is how often the song was transcoded, or all songs ("").
func (s *studio) transcodes(name string) int {
	b, _ := os.ReadFile(s.runs)
	if name == "" {
		return strings.Count(string(b), "\n")
	}
	return strings.Count(string(b), s.path(name)+"\n")
}

func (s *studio) source(name string) Source {
	s.t.Helper()
	info, err := os.Stat(s.path(name))
	require.NoError(s.t, err)
	return Source{Path: s.path(name), Size: info.Size(), ModTime: info.ModTime()}
}

func (s *studio) open(name string, wait time.Duration) (*Download, error) {
	ctx, cancel := context.WithTimeout(context.Background(), wait)
	defer cancel()
	return s.d.Open(ctx, s.path(name), "high", nil, true)
}

// download is a whole download of the song, which must succeed.
func (s *studio) download(name string, header ...string) *httptest.ResponseRecorder {
	s.t.Helper()
	dl, err := s.open(name, 10*time.Second)
	require.NoError(s.t, err)
	return serveDownload(dl, header...)
}

func serveDownload(dl *Download, header ...string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodGet, "/download", nil)
	for i := 0; i+1 < len(header); i += 2 {
		req.Header.Set(header[i], header[i+1])
	}
	rec := httptest.NewRecorder()
	dl.Serve(rec, req)
	return rec
}

// play streams the song in the background; its first bytes come over the channel.
func (s *studio) play(name string) (first <-chan string, done <-chan string) {
	src := s.source(name)
	started, ended := make(chan string, 1), make(chan string, 1)
	r, w := io.Pipe()
	go func() {
		s.cache.Serve(&pipeResponse{w: w, header: http.Header{}}, httptest.NewRequest(http.MethodGet, "/stream", nil), src, Profiles["high"])
		w.Close()
	}()
	go func() {
		buf := make([]byte, 64)
		n, _ := r.Read(buf)
		started <- string(buf[:n])
		rest, _ := io.ReadAll(r)
		ended <- string(buf[:n]) + string(rest)
	}()
	return started, ended
}

type pipeResponse struct {
	w      io.Writer
	header http.Header
}

func (p *pipeResponse) Header() http.Header         { return p.header }
func (p *pipeResponse) WriteHeader(int)             {}
func (p *pipeResponse) Write(b []byte) (int, error) { return p.w.Write(b) }

func soon[T any](t *testing.T, c <-chan T, what string) T {
	t.Helper()
	select {
	case v := <-c:
		return v
	case <-time.After(10 * time.Second):
		t.Fatal("not in time: " + what)
		panic("unreachable")
	}
}

func (s *studio) eventually(what string, ok func() bool) {
	s.t.Helper()
	require.Eventually(s.t, ok, 10*time.Second, 5*time.Millisecond, what)
}

func (s *studio) running() int {
	s.cache.mu.Lock()
	defer s.cache.mu.Unlock()
	return len(s.cache.jobs)
}

// idle waits until nothing is transcoded and checks that no slot stays taken.
func (s *studio) idle() {
	s.t.Helper()
	s.eventually("every slot is free again", func() bool { return s.running() == 0 && len(s.cache.sem) == 0 })
	s.cache.mu.Lock()
	defer s.cache.mu.Unlock()
	require.Zero(s.t, s.cache.downloading, "nor one of the downloads' half")
}

func (s *studio) parts() []string {
	found, err := filepath.Glob(filepath.Join(s.cache.dir, "*", "*.part"))
	require.NoError(s.t, err)
	return found
}

func TestDownloadIsTheWholeFile(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "tags|sound")
	s.hold("a")
	_, err := s.open("a", 30*time.Millisecond)
	require.ErrorIs(t, err, ErrNotReady, "never a part of the file")
	s.release("a")

	rec := s.download("a")
	require.Equal(t, http.StatusOK, rec.Code)
	require.Equal(t, "start-sound-end", rec.Body.String())
	require.Equal(t, "15", rec.Header().Get("Content-Length"))
	require.Equal(t, "audio/ogg", rec.Header().Get("Content-Type"))
	require.Regexp(t, `^"[0-9a-f]{32}"$`, rec.Header().Get("ETag"))
	require.NotEmpty(t, rec.Header().Get(VersionHeader))
	for _, values := range rec.Header() {
		require.NotContains(t, strings.Join(values, " "), s.music, "no file path in a header")
	}
	require.Equal(t, 1, s.transcodes("a"), "asking again did not start another")
}

// Downloads use at most half of the slots, and at least one.
func TestDownloadsUseHalfOfTheSlots(t *testing.T) {
	for slots, half := range map[int]int{1: 1, 2: 1, 3: 1, 4: 2, 5: 2, 8: 4} {
		s := newStudio(t, 1<<20, slots)
		names := []string{"a", "b", "c", "d", "e", "f"}
		done := make(chan error, len(names))
		for _, n := range names {
			s.song(n, "|"+n)
			s.hold(n)
			go func() {
				dl, err := s.open(n, 20*time.Second)
				if err == nil {
					dl.Close()
				}
				done <- err
			}()
		}
		s.eventually("half of the slots are used", func() bool { return s.transcodes("") == half })
		time.Sleep(50 * time.Millisecond)
		require.Equal(t, half, s.transcodes(""), "%d slots", slots)
		s.release(names...)
		for range names {
			require.NoError(t, soon(t, done, "a download that waited for a slot"))
		}
		s.idle()
	}
}

func TestPlayStartsWhileDownloadsFillTheirHalf(t *testing.T) {
	for _, slots := range []int{1, 2, 4} {
		s := newStudio(t, 1<<20, slots)
		downloads := []string{"d1", "d2"}[:max(1, slots/2)]
		done := make(chan string, len(downloads))
		for _, n := range downloads {
			s.song(n, "|"+n)
			s.hold(n)
			go func() {
				dl, err := s.open(n, 20*time.Second)
				if err != nil {
					done <- err.Error()
					return
				}
				done <- serveDownload(dl).Body.String()
			}()
		}
		s.eventually("the downloads run", func() bool { return s.transcodes("") == len(downloads) })

		// As many plays as there are slots: what they had without downloads.
		plays := []string{"p1", "p2", "p3", "p4"}[:slots]
		var ended []<-chan string
		for _, n := range plays {
			s.song(n, "|"+n)
			s.hold(n)
			first, end := s.play(n)
			require.Equal(t, "start-", soon(t, first, "the first sound of a play"), "%d slots", slots)
			ended = append(ended, end)
			require.LessOrEqual(t, s.running(), slots)
		}
		s.song("more", "|more")
		first, _ := s.play("more")
		require.Contains(t, soon(t, first, "an answer"), "busy", "plays do not take slots from plays")

		s.release(plays...)
		s.release(downloads...)
		for i, end := range ended {
			require.Equal(t, "start-"+plays[i]+"-end", soon(t, end, "the end of a play"))
		}
		for range downloads {
			require.Regexp(t, `^start-d[12]-end$`, soon(t, done, "a download that gave up its slot"))
		}
		s.idle()
		require.Empty(t, s.parts())
	}
}

// The play gets the sound as it is made, and its song no longer gives way.
func TestPlayOfTheSongThatIsDownloaded(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "|a")
	s.song("b", "|b")
	s.hold("a")
	got := make(chan string, 1)
	go func() { got <- s.download("a").Body.String() }()
	s.eventually("the download runs", func() bool { return s.transcodes("a") == 1 })

	first, end := s.play("a")
	require.Equal(t, "start-", soon(t, first, "the first sound, before the file is done"))
	other, _ := s.play("b")
	require.Contains(t, soon(t, other, "an answer"), "busy", "a play does not stop another")
	s.release("a")
	require.Equal(t, "start-a-end", soon(t, end, "the end"))
	require.Equal(t, "start-a-end", soon(t, got, "the download"))
	require.Equal(t, 1, s.transcodes("a"))
	s.idle()
}

func TestDownloadOfTheSongThatPlays(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	s.song("b", "|b")
	s.hold("a")
	first, end := s.play("a")
	soon(t, first, "the first sound")
	got := make(chan string, 1)
	go func() { got <- s.download("a").Body.String() }()
	require.Equal(t, "start-b-end", s.download("b").Body.String(), "it uses none of the downloads' slots")
	s.release("a")
	require.Equal(t, "start-a-end", soon(t, got, "the download"))
	require.Equal(t, "start-a-end", soon(t, end, "the play"))
	require.Equal(t, 1, s.transcodes("a"))
}

func TestClientThatGoesAway(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "|a")
	s.song("b", "|b")
	s.hold("a")
	for _, tc := range []struct {
		name string
		want error
	}{{"a", ErrNotReady}, {"b", ErrBusy}} {
		n, want := tc.name, tc.want
		ctx, leave := context.WithCancel(context.Background())
		done := make(chan error, 1)
		go func() {
			_, err := s.d.Open(ctx, s.path(n), "high", nil, true)
			done <- err
		}()
		if n == "a" {
			s.eventually("a is transcoded", func() bool { return s.transcodes("a") == 1 })
		}
		time.Sleep(20 * time.Millisecond)
		leave()
		require.ErrorIs(t, soon(t, done, "the answer to nobody"), want)
	}
	s.release("a")
	s.idle()
	require.Equal(t, 0, s.transcodes("b"), "nothing is made for who left before it began")
	s.download("a")
	require.Equal(t, 1, s.transcodes("a"), "what had begun was finished, and is there")
}

func TestCloseEndsTranscodes(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	s.song("b", "|b")
	s.hold("a", "b")
	first, end := s.play("a")
	soon(t, first, "the play")
	waiting := make(chan error, 1)
	go func() {
		_, err := s.open("b", 300*time.Millisecond)
		waiting <- err
	}()
	s.eventually("both run", func() bool { return s.transcodes("") == 2 })
	s.cache.Close()
	require.Empty(t, s.parts(), "nothing half done stays")
	soon(t, end, "the play ends")
	require.ErrorIs(t, soon(t, waiting, "the download"), ErrBusy, "the app asks again")
	require.Equal(t, 2, s.transcodes(""), "and nothing new begins")
	s.idle()
}

// A server that was killed leaves half files, which nobody would ever remove.
func TestHalfFilesOfAKilledServer(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	old := filepath.Join(s.cache.dir, "ab", "abc.1.part")
	require.NoError(t, os.MkdirAll(filepath.Dir(old), 0o755))
	require.NoError(t, os.WriteFile(old, []byte("half"), 0o644))
	fresh := filepath.Join(s.cache.dir, "ab", "abd.1.part")
	require.NoError(t, os.WriteFile(fresh, []byte("half"), 0o644))
	long := time.Now().Add(-s.cache.timeout - time.Minute)
	require.NoError(t, os.Chtimes(old, long, long))
	s.download("a")
	s.idle()
	require.NoFileExists(t, old)
	require.FileExists(t, fresh, "one that may still be written to stays")
}

func (s *studio) cached(name string) string {
	return s.cache.finalPath(s.cache.key(s.source(name), Profiles["high"]), Profiles["high"])
}

func (s *studio) playAll(name string) {
	s.t.Helper()
	_, end := s.play(name)
	soon(s.t, end, "the play")
}

// What a phone has is the first to leave a full cache, whatever others played
// long ago stays.
func TestDownloadsLeaveTheCacheFirst(t *testing.T) {
	s := newStudio(t, 5*15, 2) // five songs
	for _, n := range []string{"heard", "aa", "bb", "cc", "dd", "ee", "ff"} {
		s.song(n, "|"+(n + "sound")[:5])
	}
	s.playAll("heard")
	hours := time.Now().Add(-9 * time.Hour)
	require.NoError(t, os.Chtimes(s.cached("heard"), hours, hours))
	for _, n := range []string{"aa", "bb", "cc", "dd", "ee"} {
		s.download(n)
	}
	s.idle()
	require.FileExists(t, s.cached("heard"), "played nine hours ago, and kept")
	left := 0
	for _, n := range []string{"aa", "bb", "cc", "dd", "ee"} {
		if _, err := os.Stat(s.cached(n)); err == nil {
			left++
		}
	}
	require.Equal(t, 3, left, "the phone has the others")

	// Downloading a song is not listening to it, and playing one is.
	before, err := os.Stat(s.cached("heard"))
	require.NoError(t, err)
	s.download("heard")
	after, err := os.Stat(s.cached("heard"))
	require.NoError(t, err)
	require.Equal(t, before.ModTime(), after.ModTime())
	s.playAll("ee")
	s.download("ee")
	s.download("ff")
	s.idle()
	require.FileExists(t, s.cached("ee"), "played after it was downloaded")
	require.FileExists(t, s.cached("heard"))
}

func TestFileIsThereAfterItWasMade(t *testing.T) {
	s := newStudio(t, 1, 1) // smaller than any song
	s.song("a", "|a")
	require.Equal(t, "start-a-end", s.download("a").Body.String())
}

func TestFileThatLeavesTheCacheWhileItIsSent(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "|a")
	dl, err := s.open("a", 10*time.Second)
	require.NoError(t, err)
	require.NoError(t, os.Remove(s.cached("a")))
	require.Equal(t, "start-a-end", serveDownload(dl).Body.String())
}

func TestDownloadGoesOnWithAFileThatWasMadeAgain(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "|a")
	first := s.download("a")
	require.NoError(t, os.Remove(s.cached("a")))
	etag := first.Header().Get("ETag")
	rest := s.download("a", "Range", "bytes=6-", "If-Range", etag)
	require.Equal(t, 2, s.transcodes("a"))
	require.Equal(t, http.StatusPartialContent, rest.Code)
	require.Equal(t, first.Body.String()[6:], rest.Body.String())
	require.Equal(t, "bytes 6-10/11", rest.Header().Get("Content-Range"))
	require.Equal(t, etag, rest.Header().Get("ETag"))

	// The other way to ask, and the one who has it all.
	require.Equal(t, http.StatusPartialContent, s.download("a", "Range", "bytes=6-", "If-Match", etag).Code)
	require.Equal(t, http.StatusNotModified, s.download("a", "If-None-Match", etag).Code)
}

func TestDownloadStartsOverWhenTheFileChanged(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "|a")
	etag := s.download("a").Header().Get("ETag")
	s.song("a", "|other")
	whole := s.download("a", "Range", "bytes=6-", "If-Range", etag)
	require.Equal(t, http.StatusOK, whole.Code)
	require.Equal(t, "start-other-end", whole.Body.String())
	require.NotEqual(t, etag, whole.Header().Get("ETag"))
	refused := s.download("a", "Range", "bytes=6-", "If-Match", etag)
	require.Equal(t, http.StatusPreconditionFailed, refused.Code)
	require.Empty(t, refused.Body.String())
}

func TestSongThatCannotBeRead(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "|broken")
	for range 3 {
		_, err := s.open("a", 10*time.Second)
		require.ErrorIs(t, err, ErrBroken)
	}
	require.Equal(t, 1, s.transcodes("a"), "it is not tried on every request")
	s.idle()
	s.song("a", "|mended")
	s.download("a")
}

// What there is of the song by then must not be kept as the whole of it.
func TestMusicThatGoesAwayHalfway(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	failing := s.path("a") + ".failing"
	require.NoError(t, os.WriteFile(failing, nil, 0o644))
	var away *fs.PathError
	_, err := s.open("a", 10*time.Second)
	require.ErrorAs(t, err, &away)
	_, err = s.d.Open(context.Background(), s.path("a"), "original", nil, true)
	require.ErrorAs(t, err, &away, "it has no version")
	s.playAll("a")
	require.NoError(t, os.Remove(failing))
	require.Equal(t, "start-a-end", s.download("a").Body.String())
}

func TestCacheThatCannotBeRead(t *testing.T) {
	if os.Getuid() == 0 {
		t.Skip("root can read everything")
	}
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	s.download("a")
	require.NoError(t, os.Chmod(s.cached("a"), 0))
	began := time.Now()
	_, err := s.open("a", 5*time.Second)
	require.ErrorIs(t, err, fs.ErrPermission)
	require.Less(t, time.Since(began), 2*time.Second, "asking again does not help")
}

func (s *studio) original(name string) *Download {
	s.t.Helper()
	dl, err := s.d.Open(context.Background(), s.path(name), "original", nil, true)
	require.NoError(s.t, err)
	return dl
}

func TestDownloadOfTheOriginal(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "tags|sound")
	rec := serveDownload(s.original("a"))
	require.Equal(t, "tags|sound", rec.Body.String())
	require.Equal(t, "10", rec.Header().Get("Content-Length"))
	require.Equal(t, "audio/flac", rec.Header().Get("Content-Type"))
	etag := rec.Header().Get("ETag")
	rest := serveDownload(s.original("a"), "Range", "bytes=5-", "If-Range", etag)
	require.Equal(t, http.StatusPartialContent, rest.Code)
	require.Equal(t, "sound", rest.Body.String())

	// A tag editor can keep the size and the time of a file.
	info, err := os.Stat(s.path("a"))
	require.NoError(t, err)
	time.Sleep(20 * time.Millisecond)
	s.song("a", "TAGS|sound")
	require.NoError(t, os.Chtimes(s.path("a"), info.ModTime(), info.ModTime()))
	whole := serveDownload(s.original("a"), "Range", "bytes=5-", "If-Range", etag)
	require.Equal(t, http.StatusOK, whole.Code)
	require.Equal(t, "TAGS|sound", whole.Body.String())
	require.Zero(t, s.transcodes(""))
}

// The connection ends before the bytes that were promised, so that the client
// knows it does not have the file.
func TestOriginalThatChangesWhileItIsSent(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	size := 8 << 20
	s.song("a", "|"+strings.Repeat("a", size-1))
	half := make(chan struct{})
	changed := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		dl := s.original("a")
		close(half)
		<-changed
		dl.Serve(w, r)
	}))
	defer srv.Close()
	go func() {
		<-half
		f, err := os.OpenFile(s.path("a"), os.O_WRONLY, 0)
		if err == nil {
			_, _ = f.WriteAt([]byte("b"), int64(size)-1)
			f.Close()
		}
		close(changed)
	}()
	res, err := http.Get(srv.URL)
	require.NoError(t, err)
	defer res.Body.Close()
	body, err := io.ReadAll(res.Body)
	require.ErrorIs(t, err, io.ErrUnexpectedEOF)
	require.Less(t, len(body), size)
}

func TestDownloadOfAMissingFile(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	for _, quality := range []string{"original", "high"} {
		_, err := s.d.Open(context.Background(), s.path("nowhere"), quality, nil, true)
		require.ErrorIs(t, err, os.ErrNotExist, quality)
	}
	s.idle()
}

func TestDownloadWithoutACache(t *testing.T) {
	s := newStudio(t, 1<<20, 1)
	s.song("a", "|a")
	s.d.cache = nil
	_, err := s.d.Open(context.Background(), s.path("a"), "high", nil, true)
	require.ErrorIs(t, err, ErrNotReady)
	require.Equal(t, "|a", serveDownload(s.original("a")).Body.String())
}

// check asks about one download of the song, as the library knows it now.
func (s *studio) check(name, version string, loudness *float64) Checked {
	s.t.Helper()
	have := Have{Version: version, Path: s.path(name), Loudness: loudness}
	if info, err := os.Stat(s.path(name)); err == nil {
		size, at := info.Size(), info.ModTime()
		have.Size, have.ModTime = &size, &at
	}
	return s.d.Check(context.Background(), []Have{have})[0]
}

func lufs(v float64) *float64 { return &v }

func (s *studio) version(name, quality string, loudness *float64, normalize bool) string {
	s.t.Helper()
	dl, err := s.d.Open(context.Background(), s.path(name), quality, loudness, normalize)
	require.NoError(s.t, err)
	defer dl.Close()
	return dl.Version
}

func TestCheckKnowsWhatChanged(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	for _, quality := range []string{"high", "original"} {
		s.song("a", "tags|sound")
		v := s.version("a", quality, nil, true)
		require.Equal(t, Checked{Version: v}, s.check("a", v, nil), "nothing happened")

		s.song("a", "other tags|sound")
		same := s.check("a", v, nil)
		require.False(t, same.Changed, "%s: the sound is the same", quality)
		require.NotEqual(t, v, same.Version, "the version to keep from now on")
		require.Equal(t, Checked{Version: same.Version}, s.check("a", same.Version, nil))

		s.song("a", "other tags|louder sound")
		require.Equal(t, Checked{Changed: true}, s.check("a", v, nil), quality)
		require.Equal(t, Checked{Changed: true}, s.check("a", same.Version, nil), quality)
	}
}

func TestCheckOfLoudness(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	even := s.version("a", "high", lufs(-10), true)
	require.False(t, s.check("a", even, lufs(-10)).Changed)
	require.False(t, s.check("a", even, lufs(-10.3)).Changed, "nobody hears that")
	require.True(t, s.check("a", even, lufs(-12)).Changed)
	small := s.check("a", even, lufs(-10.3)).Version
	require.True(t, s.check("a", small, lufs(-10.6)).Changed, "small steps add up")

	unmeasured := s.version("a", "high", nil, true)
	require.True(t, s.check("a", unmeasured, lufs(-10)).Changed, "measured since")
	asItIs := s.version("a", "high", lufs(-10), false)
	require.False(t, s.check("a", asItIs, lufs(-20)).Changed, "without normalisation it says nothing")
	original := s.version("a", "original", lufs(-10), true)
	require.False(t, s.check("a", original, lufs(-20)).Changed, "nor for the original")
}

func TestCheckOfTranscoderSettings(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	v := s.version("a", "high", nil, true)
	was := Profiles["high"]
	defer func() { Profiles["high"] = was }()
	now := was
	now.Bitrate = "192k"
	Profiles["high"] = now
	require.True(t, s.check("a", v, nil).Changed)
	require.False(t, s.check("a", s.version("a", "low", nil, true), nil).Changed)
	delete(Profiles, "high")
	require.True(t, s.check("a", v, nil).Changed, "a quality there no longer is")
}

// A phone must not lose its songs because the music folder is not there.
func TestCheckWhileTheMusicIsAway(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	v := s.version("a", "high", nil, true)
	require.NoError(t, os.Rename(s.music, s.music+"-away"))
	got := s.check("a", v, nil)
	require.Equal(t, Checked{Version: v}, got)
}

func TestCheckOfUnknownVersions(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	require.Equal(t, Checked{}, s.check("a", "", nil), "the app has none")
	for _, v := range []string{"x", "1", "1.high", strings.Repeat(".", 9), "2" + s.version("a", "high", nil, true)[1:]} {
		require.Equal(t, Checked{Changed: true}, s.check("a", v, nil), v)
	}
}

// Many files with new tags take longer than a request may. What is not known
// yet is not called changed, and the work goes on for the next time.
func TestCheckDoesNotTakeForever(t *testing.T) {
	s := newStudio(t, 1<<20, 2)
	s.song("a", "|a")
	v := s.version("a", "high", nil, true)
	s.song("a", "|other sound")
	s.d.prints.checking <- struct{}{} // busy with other files
	info, err := os.Stat(s.path("a"))
	require.NoError(t, err)
	size, at := info.Size(), info.ModTime()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Millisecond)
	defer cancel()
	got := s.d.Check(ctx, []Have{{Version: v, Path: s.path("a"), Size: &size, ModTime: &at}})
	require.Equal(t, []Checked{{Version: v}}, got)
	<-s.d.prints.checking
	s.eventually("the answer for the next time", func() bool { return s.check("a", v, nil).Changed })
}
