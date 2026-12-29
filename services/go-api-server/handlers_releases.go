package main

import (
	"errors"
	"net/http"

	"ownwave/api/internal/library"
)

// ReleasePage is what a release's page shows.
type ReleasePage struct {
	library.ReleasePage
	// Saved says whether the user saved the release.
	Saved bool `json:"saved"`
}

// GetRelease returns a release with its songs in order, and whether the user
// saved it.
func (h *Handler) GetRelease(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	var page ReleasePage
	var err error
	if page.ReleasePage, err = h.library.GetRelease(r.Context(), user.ID, id); err != nil {
		writeReleaseError(w, r, "get release", err)
		return
	}
	if page.Saved, err = h.personal.Saved(r.Context(), user.ID, id); err != nil {
		writeInternalError(w, r, "release saved", err)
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
	h.writeFirstCover(w, r, "release cover", ids, wholeDay)
}

func writeReleaseError(w http.ResponseWriter, r *http.Request, op string, err error) {
	if errors.Is(err, library.ErrNotFound) {
		http.Error(w, "release not found", http.StatusNotFound)
		return
	}
	writeInternalError(w, r, op, err)
}
