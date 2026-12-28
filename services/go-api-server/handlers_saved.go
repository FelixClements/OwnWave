package main

import (
	"context"
	"net/http"
)

// ListSavedReleases lists the releases the user saved, newest first.
func (h *Handler) ListSavedReleases(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	list, err := h.personal.SavedReleases(r.Context(), user.ID)
	if err != nil {
		writeInternalError(w, r, "list saved releases", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"releases": list})
}

func (h *Handler) SaveRelease(w http.ResponseWriter, r *http.Request) {
	h.keep(w, r, "save release", h.personal.Save)
}

func (h *Handler) UnsaveRelease(w http.ResponseWriter, r *http.Request) {
	h.keep(w, r, "unsave release", h.personal.Unsave)
}

// ListFollowedArtists lists the artists the user follows, newest first.
func (h *Handler) ListFollowedArtists(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	list, err := h.personal.FollowedArtists(r.Context(), user.ID)
	if err != nil {
		writeInternalError(w, r, "list followed artists", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"artists": list})
}

func (h *Handler) FollowArtist(w http.ResponseWriter, r *http.Request) {
	h.keep(w, r, "follow artist", h.personal.Follow)
}

func (h *Handler) UnfollowArtist(w http.ResponseWriter, r *http.Request) {
	h.keep(w, r, "unfollow artist", h.personal.Unfollow)
}

// keep turns something of the user on or off for the {id} in the address.
func (h *Handler) keep(w http.ResponseWriter, r *http.Request, op string, set func(ctx context.Context, userID, id string) error) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return
	}
	if err := set(r.Context(), user.ID, id); err != nil {
		writePersonalError(w, r, op, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
