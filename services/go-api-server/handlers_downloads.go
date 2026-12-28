package main

import (
	"context"
	"encoding/json"
	"errors"
	"io/fs"
	"log/slog"
	"math"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/streaming"
)

const (
	// A user may ask for a playlist of some hundred songs at once, from two
	// phones, and again for what was not ready.
	downloadBurst      = 300
	downloadsPerSecond = 5

	// downloadWait is how long a download waits for its file. Apps give up on
	// a connection that is silent for ten seconds.
	downloadWait = 5 * time.Second
	// checkWait is the same for a check of downloads.
	checkWait = 5 * time.Second

	// Retry-After, in seconds: for a file that is being made, for one that
	// waits for its turn, and for one that is not in the music folder now.
	retryNotReady = 2
	retryBusy     = 5
	retryAway     = 300

	// maxChecked caps one check of downloads.
	maxChecked = 500
)

// limitDownloads gives every user a budget for downloads. It is not the one
// for playing, which goes by address.
func (h *Handler) limitDownloads(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, ok := h.currentUser(w, r)
		if !ok {
			return
		}
		if wait := h.downloadRate.Take(user.ID); wait > 0 {
			retryAfter(w, int(math.Ceil(wait.Seconds())))
			http.Error(w, "too many downloads", http.StatusTooManyRequests)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func retryAfter(w http.ResponseWriter, seconds int) {
	w.Header().Set("Retry-After", strconv.Itoa(seconds))
}

// DownloadTrack sends a song as a whole file, for a client to keep. What it
// answers when there is none is chosen for clients that ask for hundreds: a
// burst of 404s gets them banned by the edge proxy, so a song that is gone is a
// 204, as a missing cover is.
func (h *Handler) DownloadTrack(w http.ResponseWriter, r *http.Request) {
	trackID, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	q := r.URL.Query()
	quality := strings.ToLower(q.Get("quality"))
	if quality == "" {
		quality = "high"
	}
	if _, transcoded := streaming.Profiles[quality]; !transcoded && quality != "original" {
		http.Error(w, "quality must be one of "+strings.Join(streaming.Qualities, ", "), http.StatusBadRequest)
		return
	}
	if part := r.Header.Get("Range"); part != "" && !strings.HasPrefix(part, "bytes=0-") &&
		r.Header.Get("If-Range") == "" && r.Header.Get("If-Match") == "" {
		http.Error(w, "a part of a file needs If-Range or If-Match with its ETag", http.StatusPreconditionRequired)
		return
	}

	track, err := h.library.GetTrackByID(r.Context(), trackID)
	if errors.Is(err, pgx.ErrNoRows) {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if err != nil {
		writeInternalError(w, r, "download", err)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), downloadWait)
	defer cancel()
	fullPath, err := h.stream.ResolvePath(track.Path)
	var download *streaming.Download
	if err == nil {
		download, err = h.downloads.Open(ctx, fullPath, quality, track.Loudness, q.Get("normalize") != "false")
	}
	var noFile *fs.PathError // also a disk that does not answer
	switch {
	case err == nil:
		download.Serve(w, r)
	case errors.Is(err, streaming.ErrNotReady):
		retryAfter(w, retryNotReady)
		http.Error(w, "the file is not ready yet", http.StatusServiceUnavailable)
	case errors.Is(err, streaming.ErrBusy):
		retryAfter(w, retryBusy)
		http.Error(w, "other files are made first", http.StatusServiceUnavailable)
	case errors.As(err, &noFile), errors.Is(err, streaming.ErrPathOutsideMusicDir):
		slog.Warn("download: no file", "track", trackID, "error", err)
		retryAfter(w, retryAway)
		http.Error(w, "the file is not there now", http.StatusServiceUnavailable)
	case errors.Is(err, streaming.ErrBroken): // logged when it was tried
		http.Error(w, "the song cannot be converted", http.StatusInternalServerError)
	default:
		writeInternalError(w, r, "download", err)
	}
}

// checkedTrack is the answer for one download.
type checkedTrack struct {
	ID string `json:"id"`
	// State is "there", "changed" or "gone".
	State string `json:"state"`
	// Version is the one to keep, for a song that is there and had one.
	Version string `json:"version,omitempty"`
}

// CheckDownloads tells a client which of its downloads are out of date or gone.
func (h *Handler) CheckDownloads(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Tracks []struct {
			ID      string `json:"id"`
			Version string `json:"version"`
		} `json:"tracks"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Tracks == nil || len(req.Tracks) > maxChecked {
		http.Error(w, "tracks must be a list of up to 500 downloads", http.StatusBadRequest)
		return
	}
	ids := make([]string, 0, len(req.Tracks))
	keys := make([]string, len(req.Tracks))
	for i, t := range req.Tracks {
		if id, err := uuid.Parse(t.ID); err == nil { // else there is no such song
			keys[i] = id.String()
			ids = append(ids, keys[i])
		}
	}
	files, err := h.library.StoredFiles(r.Context(), ids)
	if err != nil {
		writeInternalError(w, r, "check downloads", err)
		return
	}
	have := make([]streaming.Have, len(req.Tracks))
	for i, t := range req.Tracks {
		f, there := files[keys[i]]
		if !there {
			continue
		}
		have[i] = streaming.Have{Version: t.Version, Size: f.Size, ModTime: f.ModTime, Loudness: f.Loudness}
		have[i].Path, _ = h.stream.ResolvePath(f.Path) // "" is a file that is not there now
	}
	ctx, cancel := context.WithTimeout(r.Context(), checkWait)
	defer cancel()
	answers := make([]checkedTrack, len(req.Tracks))
	for i, c := range h.downloads.Check(ctx, have) {
		answers[i] = checkedTrack{ID: req.Tracks[i].ID, State: "there", Version: c.Version}
		if _, there := files[keys[i]]; !there {
			answers[i] = checkedTrack{ID: req.Tracks[i].ID, State: "gone"}
		} else if c.Changed {
			answers[i].State = "changed"
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"tracks": answers})
}
