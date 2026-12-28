package streaming

import (
	"context"
	"math"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// version says what a download was made from, so that Check can tell from the
// library's database whether the same request would give another sound today.
// To clients it is only a text.
//
// The size and the time of the file are there to see quickly that nothing
// changed. If they did, the print decides: it is of the sound alone, so other
// tags or another place in the music folder do not count.
type version struct {
	quality   string
	setting   string // of the transcoder
	normalize bool
	gain      float64
	size      int64
	modTime   int64 // in microseconds, as the database has it
	print     string
}

// versionFormat is the first part of a version. A server that finds another
// format cannot tell what the client has, and says that it changed: keep on
// reading old ones, or every phone downloads everything again.
const versionFormat = "1"

func (v version) String() string {
	return strings.Join([]string{
		versionFormat, v.quality, v.setting, strconv.FormatBool(v.normalize),
		strconv.Itoa(int(math.Round(v.gain * 100))), strconv.FormatInt(v.size, 10), strconv.FormatInt(v.modTime, 10), v.print,
	}, ".")
}

func parseVersion(text string) (version, bool) {
	parts := strings.Split(text, ".")
	if len(parts) != 8 || parts[0] != versionFormat {
		return version{}, false
	}
	normalize, err1 := strconv.ParseBool(parts[3])
	gain, err2 := strconv.Atoi(parts[4])
	size, err3 := strconv.ParseInt(parts[5], 10, 64)
	modTime, err4 := strconv.ParseInt(parts[6], 10, 64)
	return version{
		quality: parts[1], setting: parts[2], normalize: normalize, gain: float64(gain) / 100,
		size: size, modTime: modTime, print: parts[7],
	}, err1 == nil && err2 == nil && err3 == nil && err4 == nil
}

// setting names what the transcoder does. A change makes every download in
// this quality out of date.
func (p Profile) setting() string { return p.Encoder + "-" + p.Bitrate }

// Have is a download a client has, and its file as the library knows it.
type Have struct {
	Version  string
	Path     string
	Size     *int64
	ModTime  *time.Time
	Loudness *float64
}

// Checked is what became of a download. Version is what the client keeps from
// now on instead of the one it has.
type Checked struct {
	Changed bool
	Version string
}

// sameGain is how many dB a song may become louder or softer before it is
// worth another download. One dB is about what one can hear.
const sameGain = 0.5

// Check tells which downloads are out of date. Only for a file that the
// library saw changing it reads the sound; what it does not know when ctx ends
// it calls unchanged, and it knows by the next time.
func (d *Downloads) Check(ctx context.Context, have []Have) []Checked {
	out := make([]Checked, len(have))
	var wg sync.WaitGroup
	for i, h := range have {
		if h.Version == "" {
			continue
		}
		v, ok := parseVersion(h.Version)
		if !ok || !v.asMadeNow(h.Loudness) {
			out[i] = Checked{Changed: true}
			continue
		}
		out[i] = Checked{Version: h.Version}
		if h.Size != nil && h.ModTime != nil && v.isOf(*h.Size, *h.ModTime) {
			continue
		}
		wg.Go(func() { out[i] = d.compare(ctx, h, v) })
	}
	wg.Wait()
	return out
}

// asMadeNow reports whether a song this loud is still made the same way.
func (v version) asMadeNow(loudness *float64) bool {
	if v.quality == "original" {
		return true
	}
	p, ok := Profiles[v.quality]
	return ok && v.setting == p.setting() && math.Abs(VolumeGainDb(loudness, v.normalize)-v.gain) < sameGain
}

// isOf reports whether the version is of a file with this size and time. The
// time went through a floating point number on its way to the database.
func (v version) isOf(size int64, modTime time.Time) bool {
	const rounding = 2 // microseconds
	diff := v.modTime - modTime.UnixMicro()
	return v.size == size && -rounding <= diff && diff <= rounding
}

// compare compares the version with the file on disk. A file that is not
// there now is not one that changed: the music folder may be away.
func (d *Downloads) compare(ctx context.Context, h Have, v version) Checked {
	same := Checked{Version: h.Version}
	info, err := os.Stat(h.Path)
	if err != nil || v.isOf(info.Size(), info.ModTime()) {
		return same
	}
	print, err := d.prints.of(ctx, h.Path, info, d.prints.checking)
	if err != nil {
		return same
	}
	if print != v.print || print == "" {
		return Checked{Changed: true}
	}
	v.size, v.modTime = info.Size(), info.ModTime().UnixMicro()
	return Checked{Version: v.String()}
}
