package streaming

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"time"
)

// VersionHeader names the version of a download in its answer.
const VersionHeader = "X-Download-Version"

var (
	// ErrNotReady means that the file of a download is not there yet.
	ErrNotReady = errors.New("the file is not ready yet")
	// ErrBroken means that the song cannot be transcoded.
	ErrBroken = errors.New("the song cannot be transcoded")
)

// Downloads gives clients whole files to keep, and tells them later whether
// what they have is out of date (docs/adr/0014).
type Downloads struct {
	cache  *Cache // nil: only originals
	prints *prints
}

func NewDownloads(cache *Cache, ffmpegPath string) *Downloads {
	return &Downloads{cache: cache, prints: newPrints(ffmpegPath)}
}

// Close stops the work that goes on after a request.
func (d *Downloads) Close() { d.prints.close() }

// Download is a file that is all there. Serve sends it and closes it.
type Download struct {
	// Version is for Check. It is another one when the client should download
	// the song again.
	Version string

	file        *os.File
	body        io.ReadSeeker
	size        int64
	etag        string
	contentType string
	sent        func()
}

// Open returns the file at path in a quality, for a song this loud. It waits
// until ctx ends for a file that must be made first and then returns
// ErrNotReady, or ErrBusy when others are made before it. A file that is not
// there or cannot be read is an fs.PathError.
func (d *Downloads) Open(ctx context.Context, path, quality string, loudness *float64, normalize bool) (*Download, error) {
	info, err := os.Stat(path)
	if err != nil {
		return nil, err
	}
	var dl *Download
	setting, gain := "file", 0.0
	if quality == "original" {
		dl, info, err = openOriginal(path)
	} else {
		p := Profiles[quality]
		setting, gain = p.setting(), VolumeGainDb(loudness, normalize)
		dl, err = d.openTranscoded(ctx, Source{Path: path, Size: info.Size(), ModTime: info.ModTime(), GainDB: gain}, p)
	}
	if err != nil {
		return nil, err
	}
	print, err := d.prints.of(ctx, path, info, d.prints.sending)
	if err != nil {
		dl.Close()
		return nil, err
	}
	dl.Version = version{
		quality: quality, setting: setting, normalize: normalize, gain: gain,
		size: info.Size(), modTime: info.ModTime().UnixMicro(), print: print,
	}.String()
	return dl, nil
}

func (d *Downloads) openTranscoded(ctx context.Context, src Source, p Profile) (*Download, error) {
	if d.cache == nil {
		return nil, ErrNotReady
	}
	f, err := d.cache.File(ctx, src, p)
	if err != nil {
		return nil, err
	}
	// The tag names the bytes and not what they were made from: another ffmpeg
	// makes other bytes from the same song.
	h := sha256.New()
	size, err := io.Copy(h, f)
	if err != nil {
		f.Close()
		return nil, err
	}
	return &Download{
		file: f, body: f, size: size, contentType: p.ContentType,
		etag: hex.EncodeToString(h.Sum(nil)[:16]),
		sent: func() { d.cache.sent(f.Name()) },
	}, nil
}

func openOriginal(path string) (*Download, fs.FileInfo, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, nil, err
	}
	info, err := f.Stat()
	if err != nil {
		f.Close()
		return nil, nil, err
	}
	return &Download{
		file: f, body: &unchangedFile{f, fileState(info)}, size: info.Size(),
		contentType: OriginalContentType(path), etag: fileState(info), sent: func() {},
	}, info, nil
}

// fileState names what a file holds now. The change time is part of it because
// tag editors can keep the size and the modification time.
func fileState(info fs.FileInfo) string {
	sum := sha256.Sum256(fmt.Appendf(nil, "%d|%d|%s", info.Size(), info.ModTime().UnixNano(), changeState(info)))
	return hex.EncodeToString(sum[:16])
}

// unchangedFile fails to read once the file is written to. The answer then ends
// before its Content-Length, and the client knows that it has no whole file.
type unchangedFile struct {
	file  *os.File
	state string
}

func (u *unchangedFile) Read(b []byte) (int, error) {
	n, err := u.file.Read(b)
	if info, statErr := u.file.Stat(); statErr != nil || fileState(info) != u.state {
		return 0, errors.New("the file changed while it was sent")
	}
	return n, err
}

func (u *unchangedFile) Seek(offset int64, whence int) (int64, error) {
	return u.file.Seek(offset, whence)
}

func (dl *Download) Close() { dl.file.Close() }

// Serve answers with the file or the part that is asked for, as RFC 9110 has
// it: with If-Range or If-Match, a part only of the same file.
func (dl *Download) Serve(w http.ResponseWriter, r *http.Request) {
	defer dl.Close()
	h := w.Header()
	h.Set("Content-Type", dl.contentType)
	h.Set("Cache-Control", "private, no-store")
	h.Set("ETag", `"`+dl.etag+`"`)
	h.Set(VersionHeader, dl.Version)
	// Without a modification time only the tag counts.
	http.ServeContent(w, r, "", time.Time{}, dl.body)
	if at, err := dl.file.Seek(0, io.SeekCurrent); err == nil && at == dl.size && r.Context().Err() == nil {
		dl.sent()
	}
}
