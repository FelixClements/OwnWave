package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/auth"
	"ownwave/api/internal/listening"
	"ownwave/api/internal/playlists"
	"ownwave/api/internal/stations"
	"ownwave/api/internal/streaming"
)

// writeStationError maps stations errors to HTTP statuses.
func writeStationError(w http.ResponseWriter, r *http.Request, op string, err error) {
	switch {
	case errors.Is(err, stations.ErrNotFound):
		http.Error(w, "station not found", http.StatusNotFound)
	case errors.Is(err, stations.ErrNoPlaylist):
		http.Error(w, err.Error(), http.StatusNotFound)
	case errors.Is(err, stations.ErrForbidden):
		http.Error(w, err.Error(), http.StatusForbidden)
	case errors.Is(err, stations.ErrConflict):
		http.Error(w, strings.TrimPrefix(err.Error(), stations.ErrConflict.Error()+": "), http.StatusConflict)
	case errors.Is(err, stations.ErrInvalid):
		http.Error(w, strings.TrimPrefix(err.Error(), stations.ErrInvalid.Error()+": "), http.StatusBadRequest)
	default:
		writeInternalError(w, r, op, err)
	}
}

func (h *Handler) ListStations(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	list, err := h.stations.List(r.Context(), user.ID)
	if err != nil {
		writeInternalError(w, r, "list stations", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"stations": list})
}

func (h *Handler) GetStation(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	st, err := h.stations.Get(r.Context(), user.ID, id)
	if err != nil {
		writeStationError(w, r, "get station", err)
		return
	}
	writeJSON(w, http.StatusOK, st)
}

// decodeJSON reads a small JSON body into v, writing 400/413 on failure.
func decodeJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
	if err := json.NewDecoder(r.Body).Decode(v); err != nil {
		var maxBytesErr *http.MaxBytesError
		if errors.As(err, &maxBytesErr) {
			http.Error(w, "request entity too large", http.StatusRequestEntityTooLarge)
		} else {
			http.Error(w, "invalid request", http.StatusBadRequest)
		}
		return false
	}
	return true
}

// CreateStation creates a station from playlists and optional genres.
// Admins create shared stations, other users personal ones. With an artist_id
// or a song_id it creates the user's station of that artist or song, or
// answers with the one they have.
func (h *Handler) CreateStation(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	var req stations.Request
	if !decodeJSON(w, r, &req) {
		return
	}
	st, err := h.stations.Create(r.Context(), user, req)
	if err != nil {
		writeStationError(w, r, "create station", err)
		return
	}
	writeJSON(w, http.StatusCreated, st)
}

func (h *Handler) UpdateStation(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	var req stations.Request
	if !decodeJSON(w, r, &req) {
		return
	}
	st, err := h.stations.Update(r.Context(), user, id, req)
	if err != nil {
		writeStationError(w, r, "update station", err)
		return
	}
	writeJSON(w, http.StatusOK, st)
}

func (h *Handler) DeleteStation(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	if err := h.stations.Delete(r.Context(), user, id); err != nil {
		writeStationError(w, r, "delete station", err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (h *Handler) GetQueue(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	queue, err := h.stations.Queue(r.Context(), user.ID, id)
	if err != nil {
		writeStationError(w, r, "build queue", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"queue": queue})
}

// SimilarSongs returns songs that fit the last ones that played, for a player
// whose list has ended. Having none is a normal answer, with the reason.
func (h *Handler) SimilarSongs(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	var req stations.SimilarRequest
	if !decodeJSON(w, r, &req) {
		return
	}
	songs, err := h.stations.Similar(r.Context(), user.ID, req)
	if err != nil {
		writeStationError(w, r, "similar songs", err)
		return
	}
	writeJSON(w, http.StatusOK, songs)
}

// ListHiddenTracks lists the songs the user hid on a station.
func (h *Handler) ListHiddenTracks(w http.ResponseWriter, r *http.Request) {
	user, st, ok := h.visibleStation(w, r)
	if !ok {
		return
	}
	tracks, err := h.listening.HiddenTracks(r.Context(), user.ID, st.ID)
	if err != nil {
		writeInternalError(w, r, "list hidden tracks", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"tracks": tracks})
}

// HideTrack keeps a song off the station for this user: POST {"track_id": id}.
func (h *Handler) HideTrack(w http.ResponseWriter, r *http.Request) {
	user, st, ok := h.visibleStation(w, r)
	if !ok {
		return
	}
	var req struct {
		TrackID string `json:"track_id"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	if _, err := uuid.Parse(req.TrackID); err != nil {
		http.Error(w, "invalid track_id", http.StatusBadRequest)
		return
	}
	if err := h.listening.HideTrack(r.Context(), user.ID, st.ID, req.TrackID); err != nil {
		if errors.Is(err, listening.ErrNotFound) {
			// The same answer as before the move to listening (#114).
			http.Error(w, "station not found", http.StatusNotFound)
			return
		}
		writeInternalError(w, r, "hide track", err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// UnhideTrack brings a hidden song back to the station.
func (h *Handler) UnhideTrack(w http.ResponseWriter, r *http.Request) {
	user, st, ok := h.visibleStation(w, r)
	if !ok {
		return
	}
	trackID, ok := parseUUIDParam(w, r, "trackId")
	if !ok {
		return
	}
	if err := h.listening.UnhideTrack(r.Context(), user.ID, st.ID, trackID); err != nil {
		writeInternalError(w, r, "unhide track", err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// visibleStation reads the {id} station the user may play, answering the
// request itself when there is none.
func (h *Handler) visibleStation(w http.ResponseWriter, r *http.Request) (auth.User, stations.Station, bool) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return user, stations.Station{}, false
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return user, stations.Station{}, false
	}
	st, err := h.stations.Get(r.Context(), user.ID, id)
	if err != nil {
		writeStationError(w, r, "get station", err)
		return user, st, false
	}
	return user, st, true
}

// ListStationGenres breaks a playlist pool down by station genre:
// GET /stations/genres?playlist_ids=a,b or ?all_playlists=true.
func (h *Handler) ListStationGenres(w http.ResponseWriter, r *http.Request) {
	all := r.URL.Query().Get("all_playlists") == "true"
	var ids []string
	for _, id := range strings.Split(r.URL.Query().Get("playlist_ids"), ",") {
		if id = strings.TrimSpace(id); id != "" {
			ids = append(ids, id)
		}
	}
	counts, err := h.stations.GenreCounts(r.Context(), ids, all)
	if err != nil {
		writeStationError(w, r, "station genres", err)
		return
	}
	writeJSON(w, http.StatusOK, counts)
}

// ListStationSuggestions proposes stations from the synced playlists.
func (h *Handler) ListStationSuggestions(w http.ResponseWriter, r *http.Request) {
	list, err := h.stations.Suggestions(r.Context())
	if err != nil {
		writeInternalError(w, r, "station suggestions", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"suggestions": list, "min_tracks": stations.MinSuggestionTracks})
}

// DismissStationSuggestion hides a suggestion for good.
func (h *Handler) DismissStationSuggestion(w http.ResponseWriter, r *http.Request) {
	var req struct {
		PlaylistIDs []string `json:"playlist_ids"`
		Genre       string   `json:"genre"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	if err := h.stations.Dismiss(r.Context(), req.PlaylistIDs, req.Genre); err != nil {
		writeStationError(w, r, "dismiss suggestion", err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// Browse returns a node of the media tree apps show (Android Auto):
// GET /browse?node=root|stations|recent|genres|playlists|genre:<id>|playlist:<id>.
func (h *Handler) Browse(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	node, err := h.stations.Browse(r.Context(), user.ID, r.URL.Query().Get("node"))
	if errors.Is(err, stations.ErrUnknownNode) {
		http.Error(w, err.Error(), http.StatusNotFound)
		return
	}
	if err != nil {
		writeInternalError(w, r, "browse", err)
		return
	}
	writeJSON(w, http.StatusOK, node)
}

// SearchStations finds stations to play for a (voice) query such as
// "play techno radio": GET /search/stations?q=.
func (h *Handler) SearchStations(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	q := r.URL.Query().Get("q")
	if len(q) > 200 {
		http.Error(w, "query too long", http.StatusBadRequest)
		return
	}
	hits, err := h.stations.Search(r.Context(), user.ID, q)
	if err != nil {
		writeInternalError(w, r, "search stations", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"query": stations.CleanQuery(q), "results": hits})
}

// coverCandidates bounds how many tracks are tried for a station, artist or release
// cover.
const coverCandidates = 8

// GetStationCover returns the station's cover: the playlist's cover for a
// station made from one playlist, the user's own ones included, else the cover
// art of one of its tracks (the same one every time while the station's pool is
// unchanged).
func (h *Handler) GetStationCover(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	st, err := h.stations.Get(r.Context(), user.ID, id)
	if err != nil {
		writeStationError(w, r, "get station", err)
		return
	}
	if st.PersonalPlaylist != nil {
		h.writePersonalPlaylistCover(w, r, user.ID, st.PersonalPlaylist.ID)
		return
	}
	if st.Kind == stations.KindCustom && !st.AllPlaylists && len(st.PlaylistIDs) == 1 {
		img, mediaType, err := h.playlists.Cover(r.Context(), st.PlaylistIDs[0])
		switch {
		case err == nil && img != nil:
			w.Header().Set("Content-Type", mediaType)
			w.Header().Set("Cache-Control", "private, max-age=3600")
			_, _ = w.Write(img)
			return
		case err != nil && !errors.Is(err, playlists.ErrNotFound):
			writeCoverError(w, r, "station playlist cover", err)
			return
		}
		// no playlist cover: fall back to track art
	}
	ids, err := h.stations.CoverCandidates(r.Context(), user.ID, st, coverCandidates)
	if err != nil {
		writeInternalError(w, r, "station cover", err)
		return
	}
	h.writeFirstCover(w, r, "station cover", ids, h.stations.CoverMaxAge(st, time.Now()))
}

// wholeDay is how long a client may keep a cover that stays the same.
const wholeDay = 24 * time.Hour

// writeFirstCover answers with the cover art of the first of the tracks that
// has any. A client may keep the answer for as long as is usual, but no longer
// than maxAge.
func (h *Handler) writeFirstCover(w http.ResponseWriter, r *http.Request, op string, trackIDs []string, maxAge time.Duration) {
	var firstErr error
	for _, trackID := range trackIDs {
		cover, err := h.trackCover(r.Context(), trackID)
		switch {
		case err == nil:
			writeCover(w, cover, coverCacheFor(min(time.Hour, maxAge)))
			return
		case errors.Is(err, streaming.ErrNoCover), errors.Is(err, pgx.ErrNoRows):
			// try the next candidate
		case firstErr == nil:
			firstErr = err
		}
	}
	if firstErr != nil {
		writeCoverError(w, r, op, firstErr)
		return
	}
	// Having no cover art at all is normal; see GetTrackCover.
	writeNoCover(w, coverCacheFor(min(wholeDay, maxAge)))
}
