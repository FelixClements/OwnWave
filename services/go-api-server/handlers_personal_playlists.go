package main

import (
	"errors"
	"net/http"
	"strings"

	"ownwave/api/internal/personal"
)

// personalCoverCandidates is how many songs of a personal playlist are tried
// for its cover. It is more than coverCandidates, because the cover is that of
// the first song that has one. A song without is only read once.
const personalCoverCandidates = 50

// writePersonalError maps errors of the personal package to HTTP statuses. A
// playlist of another user gets the same answer as one that does not exist.
func writePersonalError(w http.ResponseWriter, r *http.Request, op string, err error) {
	switch {
	case errors.Is(err, personal.ErrNotFound), errors.Is(err, personal.ErrEntryNotFound),
		errors.Is(err, personal.ErrReleaseNotFound), errors.Is(err, personal.ErrArtistNotFound):
		http.Error(w, err.Error(), http.StatusNotFound)
	case errors.Is(err, personal.ErrStale), errors.Is(err, personal.ErrFull):
		http.Error(w, err.Error(), http.StatusConflict)
	case errors.Is(err, personal.ErrBusy):
		http.Error(w, err.Error(), http.StatusServiceUnavailable)
	case errors.Is(err, personal.ErrInvalid):
		http.Error(w, strings.TrimPrefix(err.Error(), personal.ErrInvalid.Error()+": "), http.StatusBadRequest)
	default:
		writeInternalError(w, r, op, err)
	}
}

// ListPersonalPlaylists lists the user's own playlists, the last used first.
func (h *Handler) ListPersonalPlaylists(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	list, err := h.personal.List(r.Context(), user.ID)
	if err != nil {
		writeInternalError(w, r, "list personal playlists", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"playlists": list})
}

// CreatePersonalPlaylist makes an empty playlist: POST {"name": name}.
func (h *Handler) CreatePersonalPlaylist(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	var req struct {
		Name string `json:"name"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	p, err := h.personal.Create(r.Context(), user.ID, req.Name)
	if err != nil {
		writePersonalError(w, r, "create personal playlist", err)
		return
	}
	writeJSON(w, http.StatusCreated, p)
}

// GetPersonalPlaylist returns a playlist with a page of its songs.
func (h *Handler) GetPersonalPlaylist(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	limit, offset := pageParams(r, 100)
	p, entries, err := h.personal.Get(r.Context(), user.ID, id, limit, offset)
	if err != nil {
		writePersonalError(w, r, "get personal playlist", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"playlist": p, "entries": entries})
}

// RenamePersonalPlaylist gives a playlist another name: PUT {"name": name}.
func (h *Handler) RenamePersonalPlaylist(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	var req struct {
		Name string `json:"name"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	p, err := h.personal.Rename(r.Context(), user.ID, id, req.Name)
	if err != nil {
		writePersonalError(w, r, "rename personal playlist", err)
		return
	}
	writeJSON(w, http.StatusOK, p)
}

func (h *Handler) DeletePersonalPlaylist(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	if err := h.personal.Delete(r.Context(), user.ID, id); err != nil {
		writePersonalError(w, r, "delete personal playlist", err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// GetPersonalPlaylistCover returns the cover art of the first song that has
// any, 204 without one.
func (h *Handler) GetPersonalPlaylistCover(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	h.writePersonalPlaylistCover(w, r, user.ID, id)
}

// writePersonalPlaylistCover answers with the cover of a playlist, for itself
// or for its station.
func (h *Handler) writePersonalPlaylistCover(w http.ResponseWriter, r *http.Request, userID, id string) {
	ids, err := h.personal.CoverCandidates(r.Context(), userID, id, personalCoverCandidates)
	if err != nil {
		writePersonalError(w, r, "personal playlist cover", err)
		return
	}
	h.writeFirstCover(w, r, "personal playlist cover", ids, wholeDay)
}

// AddToPersonalPlaylist adds songs and says what became of each.
func (h *Handler) AddToPersonalPlaylist(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	var req personal.AddRequest
	if !decodeJSON(w, r, &req) {
		return
	}
	result, err := h.personal.Add(r.Context(), user.ID, id, req)
	if err != nil {
		writePersonalError(w, r, "add to personal playlist", err)
		return
	}
	writeJSON(w, http.StatusOK, result)
}

// RemoveFromPersonalPlaylist removes entries: POST {"entry_ids": [id, …]}. It
// is no DELETE, because the generated Android client cannot send one with a
// body.
func (h *Handler) RemoveFromPersonalPlaylist(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	var req struct {
		EntryIDs []string `json:"entry_ids"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	result, err := h.personal.Remove(r.Context(), user.ID, id, req.EntryIDs)
	if err != nil {
		writePersonalError(w, r, "remove from personal playlist", err)
		return
	}
	writeJSON(w, http.StatusOK, result)
}

// MovePersonalPlaylistEntry moves an entry behind another one or to the
// front: PUT {"after": id} or {"first": true}.
func (h *Handler) MovePersonalPlaylistEntry(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	entryID, ok := parseUUIDParam(w, r, "entryId")
	if !ok {
		return
	}
	var to personal.Place
	if !decodeJSON(w, r, &to) {
		return
	}
	p, err := h.personal.Move(r.Context(), user.ID, id, entryID, to)
	if err != nil {
		writePersonalError(w, r, "move personal playlist entry", err)
		return
	}
	writeJSON(w, http.StatusOK, p)
}
