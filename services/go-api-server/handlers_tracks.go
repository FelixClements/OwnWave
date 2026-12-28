package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/listening"
	"ownwave/api/internal/streaming"
)

// maxPage caps a page of songs.
const maxPage = 200

// pageParams reads ?limit= and ?offset=; a value that cannot be one counts
// as left out.
func pageParams(r *http.Request, defaultLimit int) (limit, offset int) {
	limit, _ = strconv.Atoi(r.URL.Query().Get("limit"))
	offset, _ = strconv.Atoi(r.URL.Query().Get("offset"))
	if limit <= 0 {
		limit = defaultLimit
	}
	return min(limit, maxPage), max(offset, 0)
}

func (h *Handler) ListTracks(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	limit, offset := pageParams(r, 100)
	tracks, err := h.library.ListTracks(r.Context(), user.ID, limit, offset, r.URL.Query().Get("q"))
	if err != nil {
		writeInternalError(w, r, "list tracks", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"tracks": tracks})
}
func (h *Handler) Search(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	q := r.URL.Query().Get("q")
	results, err := h.library.Search(r.Context(), user.ID, q)
	if err != nil {
		writeInternalError(w, r, "search", err)
		return
	}
	writeJSON(w, http.StatusOK, results)
}
func (h *Handler) ListAlbums(w http.ResponseWriter, r *http.Request) {
	albums, err := h.library.ListAlbums(r.Context())
	if err != nil {
		writeInternalError(w, r, "list albums", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"albums": albums})
}
func (h *Handler) RecordPlay(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	trackID, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	// ID and PlayedAt take any JSON value: one that is no text is a mistake of
	// a client that reports late, and must not count as a play now.
	var req struct {
		StationID string `json:"station_id"`
		ID        any    `json:"id"`
		PlayedAt  any    `json:"played_at"`
	}
	_ = json.NewDecoder(r.Body).Decode(&req)
	if req.ID != nil || req.PlayedAt != nil {
		h.recordLatePlay(w, r, user.ID, trackID, req.StationID, req.ID, req.PlayedAt)
		return
	}
	if err := h.listening.Record(r.Context(), user.ID, trackID, req.StationID); err != nil {
		writeInternalError(w, r, "record play", err)
		return
	}
	w.WriteHeader(204)
}

// recordLatePlay stores a play that has an id or a time. Clients never send a
// refused report again and keep on sending one that failed, so a play that
// cannot be stored is left out, and that is no error.
func (h *Handler) recordLatePlay(w http.ResponseWriter, r *http.Request, userID, trackID, stationID string, id, playedAt any) {
	play := listening.LatePlay{TrackID: trackID, StationID: stationID}
	ok := true
	for _, v := range []struct {
		given any
		text  *string
	}{{id, &play.ID}, {playedAt, &play.PlayedAt}} {
		if v.given != nil {
			*v.text, _ = v.given.(string)
			ok = ok && *v.text != ""
		}
	}
	if ok {
		var err error
		if ok, err = h.listening.RecordLate(r.Context(), userID, play); err != nil {
			writeInternalError(w, r, "record late play", err)
			return
		}
	}
	if !ok {
		slog.Warn("a play with a bad id or time left out")
	}
	w.WriteHeader(204)
}

// maxListens caps one report of listens. A phone that was offline sends more
// in several.
const maxListens = 100

// RecordListens stores a report of listens. Clients never send a refused
// report again, so only a body that is not such a report gets a 400; a
// listen that cannot be stored is left out.
func (h *Handler) RecordListens(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	var req struct {
		Listens []listening.Listen `json:"listens"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || len(req.Listens) == 0 || len(req.Listens) > maxListens {
		http.Error(w, "listens must be a list of 1 to 100 listens", http.StatusBadRequest)
		return
	}
	invalid, err := h.listening.RecordListens(r.Context(), user.ID, req.Listens)
	if err != nil {
		writeInternalError(w, r, "record listens", err)
		return
	}
	if invalid > 0 {
		slog.Warn("listens with a bad value left out", "count", invalid, "of", len(req.Listens))
	}
	w.WriteHeader(204)
}

// validFeedback lists the feedback kinds the app records. Skips are not
// stored: skipping only moves playback on.
func validFeedback(kind string) bool {
	return kind == "like" || kind == "ban"
}

func (h *Handler) RecordFeedback(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	trackID, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	var req struct {
		Feedback string `json:"feedback"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || !validFeedback(req.Feedback) {
		http.Error(w, "feedback must be like or ban", http.StatusBadRequest)
		return
	}
	if err := h.listening.RecordFeedback(r.Context(), user.ID, trackID, req.Feedback); err != nil {
		writeInternalError(w, r, "record feedback", err)
		return
	}
	w.WriteHeader(204)
}
func (h *Handler) DeleteFeedback(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	trackID, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	var req struct {
		Feedback string `json:"feedback"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || !validFeedback(req.Feedback) {
		http.Error(w, "feedback must be like or ban", http.StatusBadRequest)
		return
	}
	if err := h.listening.DeleteFeedback(r.Context(), user.ID, trackID, req.Feedback); err != nil {
		writeInternalError(w, r, "delete feedback", err)
		return
	}
	w.WriteHeader(204)
}
func (h *Handler) ListHistory(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	limit, offset := pageParams(r, 50)
	entries, total, err := h.listening.ListHistory(r.Context(), user.ID, limit, offset)
	if err != nil {
		writeInternalError(w, r, "list history", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"history": entries, "total": total})
}
func (h *Handler) ListFeedback(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	feedback := r.URL.Query().Get("feedback")
	if !validFeedback(feedback) {
		http.Error(w, "feedback must be like or ban", http.StatusBadRequest)
		return
	}
	limit, offset := pageParams(r, 100)
	tracks, total, err := h.listening.ListFeedback(r.Context(), user.ID, feedback, limit, offset)
	if err != nil {
		writeInternalError(w, r, "list feedback", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"tracks": tracks, "total": total})
}
func (h *Handler) GetTrack(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	track, err := h.library.GetTrack(r.Context(), user.ID, id)
	if errors.Is(err, pgx.ErrNoRows) {
		http.Error(w, "track not found", http.StatusNotFound)
		return
	}
	if err != nil {
		writeInternalError(w, r, "get track", err)
		return
	}
	writeJSON(w, http.StatusOK, track)
}

// coverCacheControl is sent with a cover and with "no cover" (204), so a list
// of coverless tracks costs one request per track per day, not one per render.
const coverCacheControl = "private, max-age=86400"

// coverCacheFor is a Cache-Control that lets a client keep a cover this long.
func coverCacheFor(d time.Duration) string {
	return fmt.Sprintf("private, max-age=%d", int(d.Seconds()))
}

// GetTrackCover returns a track's embedded cover art. A track without one gets
// 204, not 404: the UI requests a cover for every row, and bursts of 404s get
// users banned by the edge proxy's probing detection (CrowdSec http-probing).
func (h *Handler) GetTrackCover(w http.ResponseWriter, r *http.Request) {
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	cover, err := h.trackCover(r.Context(), id)
	switch {
	case errors.Is(err, pgx.ErrNoRows):
		http.Error(w, "track not found", http.StatusNotFound)
	case errors.Is(err, streaming.ErrNoCover):
		writeNoCover(w, coverCacheControl)
	case err != nil:
		writeCoverError(w, r, "track cover", err)
	default:
		writeCover(w, cover, coverCacheControl)
	}
}

// trackCover returns a track's embedded cover art. Errors: pgx.ErrNoRows for
// an unknown track, streaming.ErrNoCover when it has no art, else a failure.
func (h *Handler) trackCover(ctx context.Context, trackID string) ([]byte, error) {
	track, err := h.library.GetTrackByID(ctx, trackID)
	if err != nil {
		return nil, err
	}
	fullPath, err := h.stream.ResolvePath(track.Path)
	if err != nil {
		return nil, fmt.Errorf("resolve %q: %w", track.Path, err)
	}
	return h.coverCache.GetOrExtract(ctx, h.ffmpegPath, fullPath)
}

// writeCoverError answers a failed cover lookup with 500, unless the client
// has gone (e.g. a lazy <img> scrolled away), which is not worth logging.
func writeCoverError(w http.ResponseWriter, r *http.Request, op string, err error) {
	if r.Context().Err() != nil {
		return
	}
	writeInternalError(w, r, op, err)
}

func writeCover(w http.ResponseWriter, cover []byte, cacheControl string) {
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", cacheControl)
	_, _ = w.Write(cover)
}

// writeNoCover answers "no cover art" with a cacheable, empty 204. <img>
// fires onError on it, so the UI falls back to initials.
func writeNoCover(w http.ResponseWriter, cacheControl string) {
	w.Header().Set("Cache-Control", cacheControl)
	w.WriteHeader(http.StatusNoContent)
}
