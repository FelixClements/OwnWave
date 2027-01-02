package main

import (
	"errors"
	"net/http"

	"ownwave/api/internal/auth"
	"ownwave/api/internal/streaming"
)

// CreateCastToken gives an app a token for the TV or speaker it plays on.
func (h *Handler) CreateCastToken(w http.ResponseWriter, r *http.Request) {
	token, err := h.auth.CreateCastToken(r.Context(), auth.TokenFromRequest(r))
	if errors.Is(err, auth.ErrUnauthorized) { // signed out since the request came in
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	if err != nil {
		writeInternalError(w, r, "create cast token", err)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusCreated, token)
}

// CastTrack is StreamTrack for a TV or speaker. It goes on where the phone was,
// which needs a file that can be sought in, also at the first play.
func (h *Handler) CastTrack(w http.ResponseWriter, r *http.Request) {
	h.streamTrack(w, r, (*streaming.Cache).ServeWhole)
}
