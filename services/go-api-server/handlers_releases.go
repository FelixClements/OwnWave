package main

import (
	"errors"
	"net/http"

	"ownwave/api/internal/library"
)

// GetRelease returns a release with its songs in order.
func (h *Handler) GetRelease(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	page, err := h.library.GetRelease(r.Context(), user.ID, id)
	if err != nil {
		writeReleaseError(w, r, "get release", err)
		return
	}
	writeJSON(w, http.StatusOK, page)
}

// GetReleaseCover returns the cover art of one of the release's songs (the
// same one every time while its files are unchanged), 204 without any.
func (h *Handler) GetReleaseCover(w http.ResponseWriter, r *http.Request) {
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	ids, err := h.library.ReleaseCoverCandidates(r.Context(), id, coverCandidates)
	if err != nil {
		writeReleaseError(w, r, "release cover", err)
		return
	}
	h.writeFirstCover(w, r, "release cover", ids)
}

func writeReleaseError(w http.ResponseWriter, r *http.Request, op string, err error) {
	if errors.Is(err, library.ErrNotFound) {
		http.Error(w, "release not found", http.StatusNotFound)
		return
	}
	writeInternalError(w, r, op, err)
}
