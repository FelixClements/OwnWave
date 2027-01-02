package streaming

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// Profile is a transcoding quality clients pick with ?quality=.
type Profile struct {
	Name        string
	Encoder     string
	Bitrate     string
	Format      string // ffmpeg muxer
	Ext         string
	ContentType string
}

// Profiles are the transcoded qualities. "original" (the file as stored)
// is not a profile: it is served directly.
var Profiles = map[string]Profile{
	"high":   {"high", "libopus", "160k", "opus", ".opus", "audio/ogg"},
	"normal": {"normal", "libopus", "96k", "opus", ".opus", "audio/ogg"},
	"low":    {"low", "libopus", "64k", "opus", ".opus", "audio/ogg"},
	// For clients without Opus support.
	"aac": {"aac", "aac", "128k", "adts", ".aac", "audio/aac"},
}

// Quality names accepted by ?quality=, best first.
var Qualities = []string{"original", "high", "normal", "low", "aac"}

// ErrBusy is returned when every transcoding slot is taken.
var ErrBusy = errors.New("transcoding server busy")

// errStopped ends a transcode for a download that gave up its slot to a play,
// and every transcode when the cache closes.
var errStopped = errors.New("transcode stopped")

// Cache transcodes a file once per profile and keeps the result on disk,
// so replays and seeks cost nothing. The first request streams the file
// while ffmpeg is still writing it; later requests get the finished file
// with Range support. Least recently used files are evicted past maxBytes.
//
// Downloads (File) share the files and the slots with plays (Serve), and plays
// go first: downloads use at most half of the slots, and one that runs gives
// its slot up when a play finds none.
type Cache struct {
	dir      string
	maxBytes int64
	ffmpeg   string
	sem      chan struct{}
	timeout  time.Duration
	poll     time.Duration

	mu   sync.Mutex
	jobs map[string]*job
	// downloading counts the jobs that are only for downloads.
	downloading int
	// unplayed are the finished files that were made for a download and that
	// nobody has played.
	unplayed map[string]bool
	// broken are the keys that could not be transcoded, and when.
	broken map[string]time.Time
	closed bool
	wg     sync.WaitGroup

	evictMu sync.Mutex
}

// brokenFor is how long a download of a song that could not be transcoded is
// refused before it is tried again.
const brokenFor = 10 * time.Minute

type job struct {
	tmp   string
	final string
	done  chan struct{}
	err   error

	// Below here Cache.mu guards the fields.
	download bool // no play has asked for it
	stopped  bool // the slot is no longer its own, or the cache closed
	started  time.Time
	cancel   context.CancelFunc
}

// NewCache creates the cache directory. maxTranscodes bounds concurrent ffmpeg runs.
func NewCache(dir string, maxBytes int64, ffmpegPath string, maxTranscodes int) (*Cache, error) {
	if maxTranscodes <= 0 {
		maxTranscodes = 4
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return nil, err
	}
	return &Cache{
		dir: dir, maxBytes: maxBytes, ffmpeg: ffmpegPath,
		sem: make(chan struct{}, maxTranscodes), timeout: 15 * time.Minute, poll: 50 * time.Millisecond,
		jobs: map[string]*job{}, unplayed: map[string]bool{}, broken: map[string]time.Time{},
	}, nil
}

// Source is the audio file to transcode. Size and ModTime are part of the
// cache key, so an edited file is transcoded again.
type Source struct {
	Path    string
	Size    int64
	ModTime time.Time
	GainDB  float64
}

func (c *Cache) key(src Source, p Profile) string {
	h := sha256.Sum256([]byte(fmt.Sprintf("%s|%d|%d|%s|%s|%.2f", src.Path, src.Size, src.ModTime.UnixNano(), p.Name, p.Bitrate, src.GainDB)))
	return hex.EncodeToString(h[:])
}

func (c *Cache) finalPath(key string, p Profile) string {
	return filepath.Join(c.dir, key[:2], key+p.Ext)
}

// Serve writes src transcoded to p. The first play gets it while it is made.
func (c *Cache) Serve(w http.ResponseWriter, r *http.Request, src Source, p Profile) {
	c.serve(w, r, src, p, false)
}

// ServeWhole is Serve for players that must know the length and be able to
// seek from the start: the first play waits until the file is finished.
func (c *Cache) ServeWhole(w http.ResponseWriter, r *http.Request, src Source, p Profile) {
	c.serve(w, r, src, p, true)
}

func (c *Cache) serve(w http.ResponseWriter, r *http.Request, src Source, p Profile, whole bool) {
	key := c.key(src, p)
	final := c.finalPath(key, p)
	if f, err := os.Open(final); err == nil {
		defer f.Close()
		now := time.Now()
		_ = os.Chtimes(final, now, now) // LRU: a hit refreshes the file
		c.mu.Lock()
		delete(c.unplayed, final)
		c.mu.Unlock()
		c.serveFile(w, r, f, p)
		return
	}

	j, err := c.start(key, final, src, p, false)
	if errors.Is(err, ErrBusy) {
		http.Error(w, err.Error(), http.StatusServiceUnavailable)
		return
	}
	if err != nil {
		slog.Error("transcode start", "error", err, "path", src.Path)
		http.Error(w, "transcoding error", http.StatusInternalServerError)
		return
	}

	// A seek needs the whole file: wait for it.
	if rng := r.Header.Get("Range"); whole || (rng != "" && rng != "bytes=0-") {
		select {
		case <-j.done:
		case <-r.Context().Done():
			return
		}
		if j.err != nil {
			http.Error(w, "transcoding error", http.StatusInternalServerError)
			return
		}
		f, err := os.Open(final)
		if err != nil {
			http.Error(w, "transcoding error", http.StatusInternalServerError)
			return
		}
		defer f.Close()
		c.serveFile(w, r, f, p)
		return
	}
	c.streamGrowing(w, r, j, p)
}

func (c *Cache) serveFile(w http.ResponseWriter, r *http.Request, f *os.File, p Profile) {
	stat, err := f.Stat()
	if err != nil {
		http.Error(w, "transcoding error", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", p.ContentType)
	w.Header().Set("Cache-Control", "private, max-age=86400")
	http.ServeContent(w, r, "", stat.ModTime(), f)
}

// streamGrowing copies the file ffmpeg is writing until the job ends.
func (c *Cache) streamGrowing(w http.ResponseWriter, r *http.Request, j *job, p Profile) {
	f, err := os.Open(j.tmp)
	if err != nil {
		// The job finished (and renamed tmp) between start and open.
		<-j.done
		if f, err = os.Open(j.final); err != nil || j.err != nil {
			http.Error(w, "transcoding error", http.StatusInternalServerError)
			return
		}
	}
	defer f.Close()

	w.Header().Set("Content-Type", p.ContentType)
	w.Header().Set("Cache-Control", "private, no-store")
	flusher, _ := w.(http.Flusher)
	buf := make([]byte, 64<<10)
	for {
		n, readErr := f.Read(buf)
		if n > 0 {
			if _, err := w.Write(buf[:n]); err != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
			continue
		}
		if readErr != nil && readErr != io.EOF {
			return
		}
		select {
		case <-j.done:
			if j.err != nil {
				return // the client sees a truncated stream
			}
			// Drain what was written after our last read.
			if _, err := io.Copy(w, f); err != nil {
				return
			}
			return
		case <-r.Context().Done():
			return
		case <-time.After(c.poll):
		}
	}
}

// start returns the running job for key, or starts one. The tmp file
// exists when start returns, unless the job is already done.
func (c *Cache) start(key, final string, src Source, p Profile, download bool) (*job, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if j, ok := c.jobs[key]; ok {
		if !download {
			c.playsNow(j)
		}
		return j, nil
	}
	if _, err := os.Stat(final); err == nil { // it finished after the caller looked
		j := &job{final: final, done: make(chan struct{})}
		close(j.done)
		return j, nil
	}
	if !c.takeSlot(download) {
		return nil, ErrBusy
	}
	if err := os.MkdirAll(filepath.Dir(final), 0o755); err != nil {
		<-c.sem
		return nil, err
	}
	tmp, err := os.CreateTemp(filepath.Dir(final), key+".*.part")
	if err != nil {
		<-c.sem
		return nil, err
	}
	tmp.Close()
	ctx, cancel := context.WithTimeout(context.Background(), c.timeout)
	j := &job{tmp: tmp.Name(), final: final, done: make(chan struct{}), download: download, started: time.Now(), cancel: cancel}
	c.jobs[key] = j
	if download {
		c.downloading++
	}
	c.wg.Add(1)

	go func() {
		defer c.wg.Done()
		defer cancel()
		c.run(ctx, key, j, src, p)
		close(j.done)
	}()
	return j, nil
}

// takeSlot takes a slot, if there is one for this. A play that finds none gets
// that of the download that began last. The caller holds mu.
func (c *Cache) takeSlot(download bool) bool {
	if c.closed || download && c.downloading >= max(1, cap(c.sem)/2) {
		return false
	}
	select {
	case c.sem <- struct{}{}:
		return true
	default:
	}
	if download {
		return false
	}
	var last string
	for key, j := range c.jobs {
		if j.download && (last == "" || j.started.After(c.jobs[last].started)) {
			last = key
		}
	}
	if last == "" {
		return false
	}
	j := c.jobs[last]
	delete(c.jobs, last)
	c.playsNow(j) // no longer one of the downloads
	j.stopped = true
	j.cancel()
	return true
}

// playsNow takes a job from the downloads: it keeps its slot from now on, and
// leaves theirs to another. The caller holds mu.
func (c *Cache) playsNow(j *job) {
	if j.download {
		j.download = false
		c.downloading--
	}
}

// run transcodes and gives the slot back, unless a play has it by now.
func (c *Cache) run(ctx context.Context, key string, j *job, src Source, p Profile) {
	err := c.transcode(ctx, src, p, j.tmp)
	c.mu.Lock()
	if j.stopped {
		err = errStopped
	}
	if err == nil {
		err = os.Rename(j.tmp, j.final)
	}
	switch {
	case err == nil && j.download:
		c.unplayed[j.final] = true
	case err == nil:
		delete(c.unplayed, j.final)
	case !errors.Is(err, errStopped):
		slog.Error("transcode", "error", err, "path", src.Path, "quality", p.Name)
		if !errors.As(err, new(*fs.PathError)) { // the song may be fine
			c.markBroken(key)
		}
	}
	c.mu.Unlock()
	if err != nil {
		_ = os.Remove(j.tmp)
	} else {
		c.evict(j.final)
	}
	j.err = err

	c.mu.Lock()
	defer c.mu.Unlock()
	if c.jobs[key] == j {
		delete(c.jobs, key)
		c.playsNow(j)
		<-c.sem
	}
}

// markBroken remembers that key could not be transcoded. The caller holds mu.
func (c *Cache) markBroken(key string) {
	for k, at := range c.broken {
		if time.Since(at) > brokenFor {
			delete(c.broken, k)
		}
	}
	c.broken[key] = time.Now()
}

func (c *Cache) isBroken(key string) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	at, ok := c.broken[key]
	return ok && time.Since(at) <= brokenFor
}

// Close stops every transcode, removes what it had written and starts no more.
// Files that are done stay.
func (c *Cache) Close() {
	c.mu.Lock()
	c.closed = true
	for _, j := range c.jobs {
		j.stopped = true
		j.cancel()
	}
	c.mu.Unlock()
	c.wg.Wait()
}

func (c *Cache) transcode(ctx context.Context, src Source, p Profile, out string) error {
	// Without bitexact ffmpeg writes a random number into every Ogg page. With
	// it, a file that is made again is the same, so a download can go on with it.
	args := []string{"-hide_banner", "-loglevel", "error", "-y", "-i", src.Path, "-map", "0:a:0", "-vn", "-map_metadata", "-1",
		"-fflags", "+bitexact", "-flags:a", "+bitexact"}
	if src.GainDB != 0 {
		args = append(args, "-af", fmt.Sprintf("volume=%.2fdB", src.GainDB))
	}
	args = append(args, "-c:a", p.Encoder, "-b:a", p.Bitrate, "-f", p.Format, out)
	cmd := exec.CommandContext(ctx, c.ffmpeg, args...)
	var stderr strings.Builder
	cmd.Stderr = &stderr
	cmd.WaitDelay = time.Second // for what a killed process may leave running
	if err := cmd.Run(); err != nil {
		return fmt.Errorf("%w: %s", err, strings.TrimSpace(stderr.String()))
	}
	return readError(src.Path, stderr.String())
}

// readError is the error of a file that ffmpeg could not read to its end, for
// example because the disk went away. ffmpeg only prints that: it makes a shorter
// file and ends as if all was well. A file with damaged sound is no error.
func readError(path, stderr string) error {
	for line := range strings.Lines(stderr) {
		_, reason, found := strings.Cut(line, "Error during demuxing: ")
		if reason = strings.TrimSpace(reason); found && !strings.HasPrefix(reason, "Invalid data") {
			return &fs.PathError{Op: "read", Path: path, Err: errors.New(reason)}
		}
	}
	return nil
}

// evict deletes least recently used files until the cache is below 90% of
// maxBytes, but not the one that was just made: somebody waits for it. Running
// transcodes (.part files) are never deleted, only those that a killed server
// left. A file that is being sent stays readable until that is done.
func (c *Cache) evict(made string) {
	c.evictMu.Lock()
	defer c.evictMu.Unlock()
	type entry struct {
		path  string
		size  int64
		mtime time.Time
	}
	var files []entry
	var total int64
	_ = filepath.WalkDir(c.dir, func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() {
			return nil
		}
		info, err := d.Info()
		if err != nil {
			return nil
		}
		if strings.HasSuffix(path, ".part") {
			if time.Since(info.ModTime()) > c.timeout {
				_ = os.Remove(path)
			}
			return nil
		}
		files = append(files, entry{path, info.Size(), info.ModTime()})
		total += info.Size()
		return nil
	})
	if c.maxBytes <= 0 || total <= c.maxBytes {
		return
	}
	sort.Slice(files, func(i, j int) bool { return files[i].mtime.Before(files[j].mtime) })
	target := c.maxBytes * 9 / 10
	for _, f := range files {
		if total <= target {
			break
		}
		if f.path != made && os.Remove(f.path) == nil {
			total -= f.size
			c.mu.Lock()
			delete(c.unplayed, f.path)
			c.mu.Unlock()
		}
	}
}

// File returns src transcoded to p, once all of it is there. It waits for a
// slot and for the transcode until ctx ends. That is ErrBusy when there was no
// slot and ErrNotReady when it is being made: that goes on, so that asking again
// gets further. The caller closes the file, and says with sent when a client
// has it.
func (c *Cache) File(ctx context.Context, src Source, p Profile) (*os.File, error) {
	key := c.key(src, p)
	final := c.finalPath(key, p)
	late := ErrNotReady
	for {
		if f, err := os.Open(final); err == nil {
			return f, nil
		} else if !errors.Is(err, fs.ErrNotExist) {
			return nil, err
		}
		if c.isBroken(key) {
			return nil, ErrBroken
		}
		if ctx.Err() != nil {
			return nil, late
		}
		j, err := c.start(key, final, src, p, true)
		if errors.Is(err, ErrBusy) {
			late = ErrBusy
			select {
			case <-time.After(c.poll):
			case <-ctx.Done():
			}
			continue
		}
		if err != nil {
			return nil, err
		}
		late = ErrNotReady
		select {
		case <-j.done:
			if errors.As(j.err, new(*fs.PathError)) {
				return nil, j.err
			}
		case <-ctx.Done():
		}
	}
}

// sent tells that a client has downloaded a file of File. If nobody has played
// it, the cache needs it no longer: it is the first to go when there is no room.
func (c *Cache) sent(final string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.unplayed[final] {
		long := time.Unix(0, 0)
		_ = os.Chtimes(final, long, long)
	}
}
