package streaming

import (
	"bytes"
	"context"
	"fmt"
	"io/fs"
	"log/slog"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"
)

// maxPrints bounds the prints that are remembered, at about 200 bytes each.
const maxPrints = 20000

// printTimeout is for a large file on slow storage.
const printTimeout = 5 * time.Minute

// prints works out the prints of files: a hash of their sound as it is stored,
// without the tags and pictures around it. That takes reading the whole file,
// so the results are remembered, and a request that cannot wait finds them the
// next time.
type prints struct {
	ffmpeg string
	// How many files are read at once, for downloads that are asked for and
	// for checks. A check of many files does not hold up a download.
	sending, checking chan struct{}
	ctx               context.Context
	close             context.CancelFunc

	mu      sync.Mutex
	known   map[printKey]string
	running map[printKey]*printing
}

type printKey struct {
	path  string
	state string
}

type printing struct {
	done   chan struct{}
	result string
	err    error
}

func newPrints(ffmpeg string) *prints {
	p := &prints{
		ffmpeg: ffmpeg, sending: make(chan struct{}, 2), checking: make(chan struct{}, 1),
		known: map[printKey]string{}, running: map[printKey]*printing{},
	}
	p.ctx, p.close = context.WithCancel(context.Background())
	return p
}

// of returns the print of the file that info is of, and "" when it has none
// because ffmpeg cannot read it. A disk that fails is an fs.PathError. When ctx ends first it is ErrNotReady, also
// when the file is another by now.
func (p *prints) of(ctx context.Context, path string, info fs.FileInfo, slots chan struct{}) (string, error) {
	key := printKey{path, fileState(info)}
	p.mu.Lock()
	if known, ok := p.known[key]; ok {
		p.mu.Unlock()
		return known, nil
	}
	job, ok := p.running[key]
	if !ok {
		job = &printing{done: make(chan struct{})}
		p.running[key] = job
		go p.run(key, job, slots)
	}
	p.mu.Unlock()
	select {
	case <-job.done:
		return job.result, job.err
	case <-ctx.Done():
		return "", ErrNotReady
	}
}

func (p *prints) run(key printKey, job *printing, slots chan struct{}) {
	defer close(job.done)
	job.err = ErrNotReady
	select {
	case slots <- struct{}{}:
		job.result, job.err = p.read(key)
		<-slots
	case <-p.ctx.Done():
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	delete(p.running, key)
	if job.err != nil {
		return
	}
	for old := range p.known {
		if len(p.known) < maxPrints {
			break
		}
		delete(p.known, old)
	}
	p.known[key] = job.result
}

func (p *prints) read(key printKey) (string, error) {
	ctx, cancel := context.WithTimeout(p.ctx, printTimeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, p.ffmpeg, "-hide_banner", "-loglevel", "error", "-i", key.path,
		"-map", "0:a:0", "-c", "copy", "-f", "md5", "-")
	var out, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &stderr
	cmd.WaitDelay = time.Second
	runErr := cmd.Run()
	info, err := os.Stat(key.path)
	if ctx.Err() != nil || err != nil || fileState(info) != key.state {
		return "", ErrNotReady
	}
	if err := readError(key.path, stderr.String()); err != nil {
		return "", err
	}
	print, ok := strings.CutPrefix(strings.TrimSpace(out.String()), "MD5=")
	if runErr != nil || !ok {
		slog.Warn("no print of a song", "path", key.path, "error", fmt.Sprint(runErr), "stderr", strings.TrimSpace(stderr.String()))
		return "", nil
	}
	return print, nil
}
